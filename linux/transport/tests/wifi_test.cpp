/** A phone made of OpenSSL's client against the real host, on this computer only. */
#include "ocl/wifi.h"

#include <openssl/err.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>
#ifndef _WIN32
#include <sys/stat.h>
#endif

#include <atomic>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <thread>
#include <vector>

#include "ocl/posix.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::protocol;
using namespace std::chrono_literals;
using Status = Transport::Status;

namespace {

sockaddr_in local(uint16_t port) {
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    return address;
}

uint16_t free_port() {
    const int fd = static_cast<int>(socket(AF_INET, SOCK_STREAM, 0));
    auto address = local(0);
    socklen_t size = sizeof address;
    CHECK(bind(fd, reinterpret_cast<sockaddr*>(&address), size) == 0);
    CHECK(getsockname(fd, reinterpret_cast<sockaddr*>(&address), &size) == 0);
    posix::close_socket(fd);
    return ntohs(address.sin_port);
}

struct Home {
    const posix::TempDir home;
    const std::string path = (home.path / "wifi").string();
};

struct Client {
    int fd = -1;
    SSL_CTX* context = SSL_CTX_new(TLS_client_method());
    SSL* ssl = nullptr;
    Sha256 fingerprint{};

    explicit Client(uint16_t port, int version = TLS1_2_VERSION, int receive_queue = 0) {
        SSL_CTX_set_min_proto_version(context, version);
        SSL_CTX_set_max_proto_version(context, version);
        SSL_CTX_set_cipher_list(context, "ALL:@SECLEVEL=0");
        fd = static_cast<int>(socket(AF_INET, SOCK_STREAM, 0));
        if (receive_queue) setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &receive_queue, sizeof receive_queue);
        const timeval limit{10, 0};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &limit, sizeof limit);
        const auto address = local(port);
        if (connect(fd, reinterpret_cast<const sockaddr*>(&address), sizeof address) != 0) return;
        ssl = SSL_new(context);
        SSL_set_fd(ssl, fd);
        if (SSL_connect(ssl) != 1) {
            SSL_free(ssl);
            ssl = nullptr;
            return;
        }
        X509* certificate = SSL_get1_peer_certificate(ssl);
        unsigned size = 0;
        X509_digest(certificate, EVP_sha256(), fingerprint.data(), &size);
        X509_free(certificate);
    }
    ~Client() {
        SSL_free(ssl);
        SSL_CTX_free(context);
        posix::close_socket(fd);
    }
    bool send(const Message& message) {
        TransferWriter writer;
        writer.add(message, 0);
        const auto bytes = writer.finish(0);
        return SSL_write(ssl, bytes.data(), static_cast<int>(bytes.size())) == static_cast<int>(bytes.size());
    }
    std::optional<Message> receive() {
        uint8_t buffer[1000];
        const int n = SSL_read(ssl, buffer, sizeof buffer);
        if (n <= 0) return std::nullopt;
        StreamReader reader;
        reader.append(std::span(buffer).first(static_cast<size_t>(n)));
        const auto item = reader.next();
        DecodeError error;
        return item ? decode(item->header, item->payload, error) : std::nullopt;
    }
};

std::unique_ptr<Transport> wait_for_phone(WirelessHost& host) {
    for (int i = 0; i < 3000; ++i) {
        if (auto phone = host.take()) return phone;
        std::this_thread::sleep_for(1ms);
    }
    return nullptr;
}

struct Paired {
    Home home;
    uint16_t port = free_port();
    std::unique_ptr<WirelessHost> host = make_wifi_host({home.path, port, true});
    WifiOffer offer = host->pair("Galaxy Note 4");
    Paired() { CHECK(offer.state == WifiState::Paired && offer.port == port && !offer.addresses.empty()); }
};

bool can_connect(uint16_t port) {
    const int fd = static_cast<int>(socket(AF_INET, SOCK_STREAM, 0));
    const auto address = local(port);
    const bool result = connect(fd, reinterpret_cast<const sockaddr*>(&address), sizeof address) == 0;
    posix::close_socket(fd);
    return result;
}

}  // namespace

TEST(a_paired_phone_gets_in) {
    Paired p;
    for (const int version : {TLS1_2_VERSION, TLS1_3_VERSION}) {
        Client phone(p.port, version);
        CHECK(phone.ssl != nullptr);
        if (!phone.ssl) return;
        CHECK(phone.fingerprint == p.offer.certificate);
        CHECK(phone.send(WifiLogin{p.offer.key}));
        const auto link = wait_for_phone(*p.host);
        CHECK(link != nullptr && !p.host->waiting());
        if (!link) return;
        TransferWriter writer;
        writer.add(Hello{1, 1, 5, "PC"}, 0);
        CHECK(link->write(writer.finish(0), 1s) == Status::Ok);
        const auto hello = phone.receive();
        CHECK(hello && std::holds_alternative<Hello>(*hello));
        CHECK(phone.send(HelloAck{1, HelloStatus::Ok, 5}));
        std::vector<uint8_t> buffer(16384);
        const auto got = link->read(buffer, 2s);
        CHECK(got.status == Status::Ok && got.size == 32 && buffer[5] == 2);
        CHECK(link->read(buffer, 20ms).status == Status::Timeout);
    }
}

TEST(others_do_not) {
    Paired p;
    {
        Client phone(p.port);
        WifiKey wrong = p.offer.key;
        wrong[31] ^= 1;
        CHECK(phone.ssl && phone.send(WifiLogin{wrong}));
        const auto answer = phone.receive();
        const auto* bye = answer ? std::get_if<Disconnect>(&*answer) : nullptr;
        CHECK(bye && bye->reason == DisconnectReason::NotPaired);
        CHECK(!phone.receive());
    }
    {
        Client phone(p.port);  // something else in place of the login, of the same length
        std::vector<uint8_t> junk(56, 'x');
        CHECK(phone.ssl && SSL_write(phone.ssl, junk.data(), 56) == 56);
        CHECK(!phone.receive());
    }
    CHECK(Client(p.port, TLS1_1_VERSION).ssl == nullptr);
    CHECK(!p.host->waiting());
}

TEST(the_port_is_open_only_while_a_phone_is_paired) {
    Home home;
    const uint16_t port = free_port();
    WifiOffer offer;
    {
        const auto host = make_wifi_host({home.path, port, true});
        std::this_thread::sleep_for(100ms);
        CHECK(!can_connect(port));
        offer = host->pair("One");
        CHECK(paired_phones(home.path) == 1);
        std::this_thread::sleep_for(1200ms);
        CHECK(can_connect(port));
    }
    CHECK(!can_connect(port));
    const auto host = make_wifi_host({home.path, port, true});  // after a restart it still knows the phone
    std::this_thread::sleep_for(200ms);
    {
        Client phone(port);
        CHECK(phone.ssl && phone.fingerprint == offer.certificate && phone.send(WifiLogin{offer.key}));
        CHECK(wait_for_phone(*host) != nullptr);
    }
#ifndef _WIN32  // there the access rights are the directory's
    struct stat info{};
    CHECK(stat((home.path + "/identity.pem").c_str(), &info) == 0 && (info.st_mode & 0777) == 0600);
    CHECK(stat((home.path + "/phones").c_str(), &info) == 0 && (info.st_mode & 0777) == 0600);
#endif
    CHECK(forget_phones(home.path) && paired_phones(home.path) == 0);
    std::this_thread::sleep_for(1300ms);
    CHECK(!can_connect(port));
}

TEST(it_is_found_by_broadcast) {
    Paired p;
    const int fd = static_cast<int>(socket(AF_INET, SOCK_DGRAM, 0));
    const timeval limit{0, 300'000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &limit, sizeof limit);
    const auto address = local(p.port);
    const auto ask = [&](std::vector<uint8_t> query) {
        sendto(fd, reinterpret_cast<const char*>(query.data()), static_cast<int>(query.size()), 0, reinterpret_cast<const sockaddr*>(&address), sizeof address);
        std::vector<uint8_t> answer(100);
        const auto n = recv(fd, answer.data(), answer.size(), 0);
        answer.resize(n > 0 ? static_cast<size_t>(n) : 0);
        return answer;
    };
    std::vector<uint8_t> query{'O', 'C', 'L', 'Q', 1};
    query.insert(query.end(), p.offer.certificate.begin(), p.offer.certificate.begin() + 16);
    auto wanted = query;
    wanted[3] = 'A';
    wanted.push_back(static_cast<uint8_t>(p.port)), wanted.push_back(static_cast<uint8_t>(p.port >> 8));
    CHECK(ask(query) == wanted);
    auto other = query;
    other[20] ^= 1;
    CHECK(ask(other).empty());  // looks for another PC
    query.push_back(0);
    CHECK(ask(query).empty());
    posix::close_socket(fd);
}

TEST(both_directions_at_once) {
    Paired p;
    Client phone(p.port, TLS1_2_VERSION, 8192);
    CHECK(phone.ssl && phone.send(WifiLogin{p.offer.key}));
    const auto link = wait_for_phone(*p.host);
    if (!link) return;
    constexpr size_t kTotal = 16'383 * 200;
    // The phone reads and writes in turns, the PC on two threads.
    std::atomic<size_t> up{0};
    std::thread reader([&] {
        std::vector<uint8_t> buffer(16384);
        while (up < 200 * 76) {
            const auto r = link->read(buffer, 5s);
            if (r.status != Status::Ok) break;
            up += r.size;
        }
    });
    std::thread writer([&] {
        std::vector<uint8_t> data(16'383);
        for (int i = 0; i < 200; ++i) {
            for (size_t k = 0; k < data.size(); ++k) data[k] = static_cast<uint8_t>(k * 7 + i);
            CHECK(link->write(data, 5s) == Status::Ok);
        }
    });
    size_t down = 0;
    bool same = true;
    std::vector<uint8_t> buffer(16384);
    for (int poses = 0; down < kTotal;) {
        const int n = SSL_read(phone.ssl, buffer.data(), static_cast<int>(buffer.size()));
        if (n <= 0) break;
        for (int k = 0; k < n; ++k)
            same &= buffer[k] == static_cast<uint8_t>((down + k) % 16'383 * 7 + (down + k) / 16'383);
        down += static_cast<size_t>(n);
        for (; poses < 200 && poses * kTotal / 200 < down; ++poses) phone.send(HeadPose{});
    }
    writer.join();
    reader.join();
    CHECK(down == kTotal && same && up == 200 * 76);
}

TEST(a_slow_phone_is_noticed_and_closing_wakes_both) {
    Paired p;
    Client phone(p.port, TLS1_2_VERSION, 8192);
    CHECK(phone.ssl && phone.send(WifiLogin{p.offer.key}));
    const auto link = wait_for_phone(*p.host);
    if (!link) return;
    const std::vector<uint8_t> data(16'383);
    int fitted = 0;
    while (fitted < 1000 && link->write(data, 50ms) == Status::Ok) ++fitted;
    CHECK(fitted < 20);  // not hidden in a long queue
    std::thread reader([&] {
        std::vector<uint8_t> buffer(16384);
        CHECK(link->read(buffer, 10s).status == Status::Closed);
    });
    std::thread writer([&] { CHECK(link->write(data, 10s) == Status::Closed); });
    std::this_thread::sleep_for(50ms);
    const auto start = std::chrono::steady_clock::now();
    link->close();
    reader.join();
    writer.join();
    CHECK(std::chrono::steady_clock::now() - start < 1s);
}

TEST(ends_at_once_while_somebody_only_connects) {
    auto p = std::make_unique<Paired>();
    const int fd = static_cast<int>(socket(AF_INET, SOCK_STREAM, 0));
    const auto address = local(p->port);
    CHECK(connect(fd, reinterpret_cast<const sockaddr*>(&address), sizeof address) == 0);
    std::this_thread::sleep_for(50ms);
    const auto start = std::chrono::steady_clock::now();
    p.reset();
    CHECK(std::chrono::steady_clock::now() - start < 1s);
    posix::close_socket(fd);
}

int main() {
    signal(SIGPIPE, SIG_IGN);
    return test::run_all();
}
