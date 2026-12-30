#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <unistd.h>

#include <chrono>
#include <thread>
#include <vector>

#include "ocl/test.h"
#include "ocl/transport.h"

using namespace ocl;
using namespace std::chrono_literals;
using Status = Transport::Status;

namespace {

/** The phone's end. */
struct Server {
    int listener = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    int peer = -1;
    uint16_t port = 0;

    explicit Server(int receive_queue = 0) {
        if (receive_queue) setsockopt(listener, SOL_SOCKET, SO_RCVBUF, &receive_queue, sizeof receive_queue);
        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
        socklen_t size = sizeof address;
        CHECK(bind(listener, reinterpret_cast<sockaddr*>(&address), size) == 0);
        CHECK(getsockname(listener, reinterpret_cast<sockaddr*>(&address), &size) == 0);
        port = ntohs(address.sin_port);
    }
    ~Server() {
        ::close(listener);
        hang_up();
    }
    void hang_up() {
        if (peer >= 0) ::close(peer);
        peer = -1;
    }
    std::unique_ptr<Transport> connect() {
        CHECK(listen(listener, 1) == 0);
        std::string problem = "old text";
        auto link = make_loopback_connector(port)->try_connect(problem);
        CHECK(link != nullptr);
        CHECK(problem.empty());
        if (link) peer = accept(listener, nullptr, nullptr);
        return link;
    }
};

std::vector<uint8_t> pattern(size_t size) {
    std::vector<uint8_t> result(size);
    for (size_t i = 0; i < size; ++i) result[i] = static_cast<uint8_t>(i * 7 + i / 251);
    return result;
}

}  // namespace

TEST(nobody_listens) {
    const Server server;  // bound, so nobody else takes the port
    std::string problem;
    CHECK(make_loopback_connector(server.port)->try_connect(problem) == nullptr);
    CHECK(problem.find("Nothing is listening") != std::string::npos);
}

TEST(sends_and_receives) {
    Server server;
    const auto link = server.connect();
    if (!link) return;
    std::vector<uint8_t> buffer(16384);
    CHECK(link->write(pattern(33), 1s) == Status::Ok);
    CHECK(recv(server.peer, buffer.data(), buffer.size(), 0) == 33);
    CHECK(send(server.peer, buffer.data(), 33, 0) == 33);
    buffer.assign(buffer.size(), 0);
    const auto r = link->read(buffer, 1s);
    buffer.resize(r.size);
    CHECK(r.status == Status::Ok && buffer == pattern(33));
}

TEST(partial_writes_arrive_whole) {
    Server server(4096);
    const auto link = server.connect();
    if (!link) return;
    const auto data = pattern(3'000'001);  // far more than both queues hold
    std::thread writer([&] { CHECK(link->write(data, 20s) == Status::Ok); });
    std::vector<uint8_t> received, buffer(30'000);
    while (received.size() < data.size()) {
        const ssize_t n = recv(server.peer, buffer.data(), buffer.size(), 0);
        if (n <= 0) break;
        received.insert(received.end(), buffer.begin(), buffer.begin() + n);
    }
    writer.join();
    CHECK(received == data);
}

TEST(timeouts) {
    Server server(4096);
    const auto link = server.connect();
    if (!link) return;
    std::vector<uint8_t> buffer(16384);
    const auto start = std::chrono::steady_clock::now();
    CHECK(link->read(buffer, 0ms).status == Status::Timeout);
    CHECK(link->read(buffer, 30ms).status == Status::Timeout);
    CHECK(link->write(pattern(8'000'000), 30ms) == Status::Timeout);
    const auto took = std::chrono::steady_clock::now() - start;
    CHECK(took >= 60ms && took < 2s);
}

TEST(close_wakes_reader_and_writer) {
    Server server(4096);
    const auto link = server.connect();
    if (!link) return;
    std::thread reader([&] {
        std::vector<uint8_t> buffer(16384);
        CHECK(link->read(buffer, 1h).status == Status::Closed);
    });
    std::thread writer([&] { CHECK(link->write(pattern(8'000'000), 1h) == Status::Closed); });
    std::this_thread::sleep_for(30ms);
    link->close();
    reader.join();
    writer.join();
    link->close();
    CHECK(link->write(pattern(3), 1s) == Status::Closed);
}

TEST(other_side_hangs_up) {
    Server server;
    const auto link = server.connect();
    if (!link) return;
    CHECK(send(server.peer, "abc", 3, 0) == 3);
    server.hang_up();
    std::vector<uint8_t> buffer(16384);
    CHECK(link->read(buffer, 1s).size == 3);
    CHECK(link->read(buffer, 1s).status == Status::Closed);
    Status status = Status::Ok;  // the first write may still succeed
    for (int i = 0; i < 100 && status == Status::Ok; ++i) status = link->write(pattern(100), 100ms);
    CHECK(status == Status::Closed);
}

TEST_MAIN()
