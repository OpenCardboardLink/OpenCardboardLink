#include "ocl/wifi.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <openssl/crypto.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/rand.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <ctime>
#include <filesystem>
#include <fstream>
#include <mutex>
#include <optional>
#include <sstream>
#include <thread>
#include <utility>
#include <vector>

#include "ocl/clock.h"
#include "ocl/log.h"
#include "socket.h"

namespace ocl {
namespace {

using namespace std::chrono_literals;
using protocol::Sha256;
using protocol::WifiKey;

constexpr auto kLoginTimeout = 5s;
constexpr int kUnsent = 16 * 1024;
constexpr size_t kMostPhones = 16;
constexpr size_t kIdSize = 16;
constexpr size_t kLoginSize = protocol::kHeaderSize + sizeof(WifiKey);

template <auto Free>
struct Deleter {
    template <class T>
    void operator()(T* p) const { Free(p); }
};
using Ssl = std::unique_ptr<SSL, Deleter<SSL_free>>;
using Context = std::unique_ptr<SSL_CTX, Deleter<SSL_CTX_free>>;
using Key = std::unique_ptr<EVP_PKEY, Deleter<EVP_PKEY_free>>;
using Certificate = std::unique_ptr<X509, Deleter<X509_free>>;
using File = std::unique_ptr<std::FILE, Deleter<std::fclose>>;

class Fd {
public:
    explicit Fd(int fd = -1) : fd_(fd) {}
    Fd(Fd&& other) noexcept : fd_(std::exchange(other.fd_, -1)) {}
    Fd& operator=(Fd&& other) noexcept {
        std::swap(fd_, other.fd_);
        return *this;
    }
    ~Fd() {
        if (fd_ >= 0) ::close(fd_);
    }
    int get() const { return fd_; }
    explicit operator bool() const { return fd_ >= 0; }

private:
    int fd_;
};

std::string openssl_problem() {
    char text[160] = "unknown problem";
    if (const auto code = ERR_get_error()) ERR_error_string_n(code, text, sizeof text);
    ERR_clear_error();
    return text;
}

Sha256 sha256(const void* data, size_t size) {
    Sha256 out{};
    unsigned length = 0;
    EVP_Digest(data, size, out.data(), &length, EVP_sha256(), nullptr);
    return out;
}

std::string hex(const Sha256& bytes) {
    std::string out;
    char two[3];
    for (const uint8_t b : bytes) {
        std::snprintf(two, sizeof two, "%02x", b);
        out += two;
    }
    return out;
}

/** Replaces the file as a whole. Only this user may read it. */
bool write_private(const std::string& path, const std::string& content) {
    const std::string temporary = path + ".new";
    unlink(temporary.c_str());
    const Fd fd(open(temporary.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600));
    if (!fd) return false;
    size_t written = 0;
    while (written < content.size()) {
        const ssize_t n = ::write(fd.get(), content.data() + written, content.size() - written);
        if (n <= 0) return false;
        written += static_cast<size_t>(n);
    }
    return fsync(fd.get()) == 0 && rename(temporary.c_str(), path.c_str()) == 0;
}

// The phones that may come in, one line each: SHA-256 of its key, date, model.

std::string phones_file(const std::string& directory) { return directory + "/phones"; }

std::vector<std::string> read_phones(const std::string& directory) {
    std::vector<std::string> lines;
    std::ifstream file(phones_file(directory));
    for (std::string line; std::getline(file, line);) {
        const size_t end = std::min(line.find(' '), line.size());
        if (end == 64 && line.find_first_not_of("0123456789abcdef") >= end) lines.push_back(line);
    }
    return lines;
}

bool add_phone(const std::string& directory, const WifiKey& key, const std::string& model) {
    auto lines = read_phones(directory);
    char date[16] = "";
    const std::time_t now = std::time(nullptr);
    std::tm day{};
    if (localtime_r(&now, &day)) std::strftime(date, sizeof date, "%F", &day);
    lines.push_back(hex(sha256(key.data(), key.size())) + " " + date + " " + model);
    if (lines.size() > kMostPhones) lines.erase(lines.begin(), lines.end() - kMostPhones);
    std::string content;
    for (const auto& line : lines) content += line + "\n";
    return write_private(phones_file(directory), content);
}

bool is_paired(const std::string& directory, const WifiKey& key) {
    const std::string wanted = hex(sha256(key.data(), key.size()));
    bool found = false;
    for (const auto& line : read_phones(directory)) found |= CRYPTO_memcmp(line.data(), wanted.data(), wanted.size()) == 0;
    return found;
}

/** Key and certificate of this PC. */
struct Identity {
    Key key;
    Certificate certificate;
    Sha256 fingerprint{};
};

bool set_fingerprint(Identity& identity) {
    unsigned length = 0;
    return X509_digest(identity.certificate.get(), EVP_sha256(), identity.fingerprint.data(), &length) == 1;
}

std::optional<Identity> read_identity(const std::string& path) {
    const File file(std::fopen(path.c_str(), "re"));
    if (!file) return std::nullopt;
    Identity identity;
    identity.key.reset(PEM_read_PrivateKey(file.get(), nullptr, nullptr, nullptr));
    identity.certificate.reset(PEM_read_X509(file.get(), nullptr, nullptr, nullptr));
    if (!identity.key || !identity.certificate || X509_check_private_key(identity.certificate.get(), identity.key.get()) != 1 ||
        !set_fingerprint(identity))
        return std::nullopt;
    return identity;
}

/** Nobody looks at the names and dates in it; the phone compares the whole certificate. */
std::optional<Identity> make_identity(const std::string& path) {
    Identity identity;
    identity.key.reset(EVP_EC_gen("P-256"));
    identity.certificate.reset(X509_new());
    X509* x = identity.certificate.get();
    if (!identity.key || !x) return std::nullopt;
    uint64_t serial = 0;
    // A name of our own, because from OpenSSL 4 on the certificate's may not be changed.
    const std::unique_ptr<X509_NAME, Deleter<X509_NAME_free>> owned(X509_NAME_new());
    X509_NAME* name = owned.get();
    const bool good =
        name && RAND_bytes(reinterpret_cast<unsigned char*>(&serial), sizeof serial) == 1 && X509_set_version(x, 2) == 1 &&
        ASN1_INTEGER_set_uint64(X509_get_serialNumber(x), serial >> 1) == 1 &&
        ASN1_TIME_set_string(X509_getm_notBefore(x), "20200101000000Z") == 1 &&
        ASN1_TIME_set_string(X509_getm_notAfter(x), "20491231235959Z") == 1 &&
        X509_NAME_add_entry_by_txt(name, "CN", MBSTRING_ASC, reinterpret_cast<const unsigned char*>("OpenCardboardLink"),
                                   -1, -1, 0) == 1 &&
        X509_set_subject_name(x, name) == 1 && X509_set_issuer_name(x, name) == 1 && X509_set_pubkey(x, identity.key.get()) == 1 &&
        X509_sign(x, identity.key.get(), EVP_sha256()) != 0 && set_fingerprint(identity);
    if (!good) return std::nullopt;

    const std::unique_ptr<BIO, Deleter<BIO_free>> memory(BIO_new(BIO_s_mem()));
    if (!memory || PEM_write_bio_PrivateKey(memory.get(), identity.key.get(), nullptr, nullptr, 0, nullptr, nullptr) != 1 ||
        PEM_write_bio_X509(memory.get(), x) != 1)
        return std::nullopt;
    char* text = nullptr;
    const long size = BIO_get_mem_data(memory.get(), &text);
    std::string pem(text, static_cast<size_t>(size));
    const bool saved = write_private(path, pem);
    OPENSSL_cleanse(pem.data(), pem.size());
    if (!saved) return std::nullopt;
    return identity;
}

bool is_private(uint32_t address) {  // network order
    const uint32_t a = ntohl(address);
    return a >> 24 == 10 || a >> 20 == 0xAC1 || a >> 16 == 0xC0A8 || a >> 16 == 0xA9FE || a >> 24 == 127;
}

/** Real network cards before virtual ones, such as those of containers. */
std::vector<std::array<uint8_t, 4>> own_addresses() {
    std::vector<std::array<uint8_t, 4>> real, others;
    ifaddrs* list = nullptr;
    if (getifaddrs(&list) != 0) return {};
    for (const ifaddrs* i = list; i; i = i->ifa_next) {
        if (!i->ifa_addr || i->ifa_addr->sa_family != AF_INET || !(i->ifa_flags & IFF_UP) || (i->ifa_flags & IFF_LOOPBACK))
            continue;
        const uint32_t address = reinterpret_cast<const sockaddr_in*>(i->ifa_addr)->sin_addr.s_addr;
        if (!is_private(address)) continue;
        std::array<uint8_t, 4> bytes;
        std::memcpy(bytes.data(), &address, 4);
        const std::string device = std::string("/sys/class/net/") + i->ifa_name + "/device";
        (access(device.c_str(), F_OK) == 0 ? real : others).push_back(bytes);
    }
    freeifaddrs(list);
    real.insert(real.end(), others.begin(), others.end());
    return real;
}

class TlsSocket : public Transport {
public:
    TlsSocket(Fd fd, Ssl ssl) : fd_(std::move(fd)), ssl_(std::move(ssl)) {}

    ReadResult read(std::span<uint8_t> buffer, std::chrono::milliseconds timeout) override {
        size_t size = 0;
        const Status status = repeat(deadline_after(timeout), [&] {
            return SSL_read_ex(ssl_.get(), buffer.data(), buffer.size(), &size);
        });
        return {status, status == Status::Ok ? size : 0};
    }

    Status write(std::span<const uint8_t> transfer, std::chrono::milliseconds timeout) override {
        const uint64_t deadline = deadline_after(timeout);
        while (!transfer.empty()) {
            size_t size = 0;
            const Status status =
                repeat(deadline, [&] { return SSL_write_ex(ssl_.get(), transfer.data(), transfer.size(), &size); });
            if (status != Status::Ok) return status;
            transfer = transfer.subspan(size);
        }
        return Status::Ok;
    }

    Status accept(uint64_t deadline) {
        return repeat(deadline, [&] { return SSL_accept(ssl_.get()); });
    }

    /** Only shuts the socket down, which wakes both sides. */
    void close() override {
        closed_ = true;
        shutdown(fd_.get(), SHUT_RDWR);
    }

private:
    /** OpenSSL allows one thread at a time for each connection, so the lock is only held while it does not wait. */
    template <class Call>
    Status repeat(uint64_t deadline, const Call& call) {
        for (;;) {
            if (closed_) return Status::Closed;
            int problem;
            {
                const std::lock_guard lock(mutex_);
                ERR_clear_error();
                const int result = call();
                if (result == 1) return Status::Ok;
                problem = SSL_get_error(ssl_.get(), result);
            }
            if (problem != SSL_ERROR_WANT_READ && problem != SSL_ERROR_WANT_WRITE) return Status::Closed;
            const int ready = wait_for(fd_.get(), problem == SSL_ERROR_WANT_READ ? POLLIN : POLLOUT, deadline);
            if (ready <= 0) return ready == 0 && !closed_ ? Status::Timeout : Status::Closed;
        }
    }

    const Fd fd_;
    std::mutex mutex_;
    const Ssl ssl_;
    std::atomic<bool> closed_{false};
};

class WifiHost : public WirelessHost {
public:
    explicit WifiHost(WifiSettings settings) : settings_(std::move(settings)), wake_(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)) {
        thread_ = std::thread([this] { run(); });
    }

    ~WifiHost() override {
        {
            const std::lock_guard lock(mutex_);
            stopping_ = true;
            if (arriving_) arriving_->close();
        }
        wake();
        thread_.join();
    }

    bool waiting() const override {
        const std::lock_guard lock(mutex_);
        return ready_ != nullptr;
    }

    std::unique_ptr<Transport> take() override {
        const std::lock_guard lock(mutex_);
        return std::move(ready_);
    }

    protocol::WifiOffer pair(const std::string& phone) override {
        protocol::WifiOffer offer;
        offer.state = protocol::WifiState::NoNetwork;
        offer.text = "The PC cannot use Wi-Fi. See its messages.";
        offer.addresses = own_addresses();
        if (settings_.loopback) offer.addresses.insert(offer.addresses.begin(), {127, 0, 0, 1});
        if (offer.addresses.size() > protocol::kMaxAddresses) offer.addresses.resize(protocol::kMaxAddresses);
        if (offer.addresses.empty()) {
            offer.text = "The PC is not in a home network.";
            return offer;
        }
        {
            std::unique_lock lock(mutex_);
            wanted_ = true;
            wake();
            changed_.wait_for(lock, 2s, [&] { return stopping_ || !wanted_ || listening_; });
            if (!listening_) return offer;
            offer.certificate = fingerprint_;
        }
        const bool added = RAND_bytes(offer.key.data(), static_cast<int>(offer.key.size())) == 1 &&
                           add_phone(settings_.directory, offer.key, phone);
        {
            const std::lock_guard lock(mutex_);
            wanted_ = false;  // from now on the list keeps the port open
        }
        if (!added) {
            log("Cannot write %s: %s", phones_file(settings_.directory).c_str(), std::strerror(errno));
            offer.key = {};
            return offer;
        }
        char name[256] = "";
        gethostname(name, sizeof name - 1);
        offer.state = protocol::WifiState::Paired;
        offer.port = settings_.port;
        offer.text = name;
        log("%s may connect over Wi-Fi from now on. \"opencardboardlink forget-phones\" takes that back",
            phone.empty() ? "This phone" : phone.c_str());
        return offer;
    }

private:
    void wake() {
        const uint64_t one = 1;
        (void)!::write(wake_.get(), &one, sizeof one);
    }

    void run() {
        Fd listener, finder;
        std::unique_lock lock(mutex_);
        while (!stopping_) {
            const bool wanted = wanted_ || paired_phones(settings_.directory) > 0;
            if (wanted && !listener) {
                lock.unlock();
                const bool opened = open_all(listener, finder);
                lock.lock();
                listening_ = opened;
                if (opened) fingerprint_ = identity_->fingerprint;
                wanted_ = wanted_ && opened;
                changed_.notify_all();
            } else if (!wanted && listener) {
                listener = Fd();
                finder = Fd();
                listening_ = false;
                log("Wi-Fi: closed, because no phone is paired");
            }
            lock.unlock();
            pollfd p[] = {{wake_.get(), POLLIN, 0}, {listener.get(), POLLIN, 0}, {finder.get(), POLLIN, 0}};
            poll(p, listener ? 3 : 1, 1000);
            uint64_t count;
            (void)!::read(wake_.get(), &count, sizeof count);
            if (listener && p[2].revents) answer_query(finder.get());
            if (listener && p[1].revents) let_in(listener.get());
            lock.lock();
        }
    }

    bool open_all(Fd& listener, Fd& finder) {
        const auto failed = [&](const std::string& what) {
            if (what != told_) log("Wi-Fi: %s", what.c_str());
            told_ = what;
            listener = Fd();
            finder = Fd();
            return false;
        };
        std::error_code error;
        std::filesystem::create_directories(settings_.directory, error);
        chmod(settings_.directory.c_str(), 0700);
        if (!identity_) {
            const std::string path = settings_.directory + "/identity.pem";
            identity_ = read_identity(path);
            // A damaged one is not replaced silently: every phone would have to be paired again.
            if (!identity_ && access(path.c_str(), F_OK) == 0) return failed("cannot read " + path + ". Delete it and pair the phones again");
            if (!identity_) identity_ = make_identity(path);
            if (!identity_) return failed("cannot make " + path);
        }
        if (!context_ && !make_context()) return failed("cannot set up TLS: " + openssl_problem());

        sockaddr_in address{};
        address.sin_family = AF_INET;
        address.sin_port = htons(settings_.port);
        address.sin_addr.s_addr = htonl(INADDR_ANY);
        const auto* any = reinterpret_cast<const sockaddr*>(&address);
        const int on = 1;
        listener = Fd(socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0));
        finder = Fd(socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0));
        setsockopt(listener.get(), SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
        if (!listener || !finder || bind(listener.get(), any, sizeof address) != 0 ||
            bind(finder.get(), any, sizeof address) != 0 || listen(listener.get(), 4) != 0) {
            return failed("cannot use port " + std::to_string(settings_.port) + ": " + std::strerror(errno));
        }
        told_.clear();
        log("Wi-Fi: waiting for paired phones on port %u", settings_.port);
        return true;
    }

    bool make_context() {
        Context context(SSL_CTX_new(TLS_server_method()));
        if (!context) return false;
        SSL_CTX* c = context.get();
        SSL_CTX_set_mode(c, SSL_MODE_ENABLE_PARTIAL_WRITE | SSL_MODE_ACCEPT_MOVING_WRITE_BUFFER);
        SSL_CTX_set_options(c, SSL_OP_NO_COMPRESSION | SSL_OP_NO_TICKET | SSL_OP_NO_RENEGOTIATION);
        SSL_CTX_set_session_cache_mode(c, SSL_SESS_CACHE_OFF);
        const bool good =
            SSL_CTX_set_min_proto_version(c, TLS1_2_VERSION) == 1 && SSL_CTX_set_num_tickets(c, 0) == 1 &&
            SSL_CTX_set_cipher_list(c, "ECDHE-ECDSA-AES128-GCM-SHA256:ECDHE-ECDSA-AES256-GCM-SHA384:"
                                       "ECDHE-ECDSA-CHACHA20-POLY1305") == 1 &&
            SSL_CTX_use_certificate(c, identity_->certificate.get()) == 1 &&
            SSL_CTX_use_PrivateKey(c, identity_->key.get()) == 1;
        if (good) context_ = std::move(context);
        return good;
    }

    void answer_query(int finder) {
        std::array<uint8_t, 64> query;
        sockaddr_in from{};
        socklen_t size = sizeof from;
        const ssize_t n = recvfrom(finder, query.data(), query.size(), 0, reinterpret_cast<sockaddr*>(&from), &size);
        const auto id = std::span(identity_->fingerprint).first<kIdSize>();
        if (n != 5 + static_cast<ssize_t>(kIdSize) || !is_private(from.sin_addr.s_addr) ||
            std::memcmp(query.data(), "OCLQ\1", 5) != 0 || !std::equal(id.begin(), id.end(), query.begin() + 5))
            return;
        std::array<uint8_t, 5 + kIdSize + 2> answer{'O', 'C', 'L', 'A', 1};
        std::copy(id.begin(), id.end(), answer.begin() + 5);
        answer[5 + kIdSize] = static_cast<uint8_t>(settings_.port);
        answer[6 + kIdSize] = static_cast<uint8_t>(settings_.port >> 8);
        sendto(finder, answer.data(), answer.size(), 0, reinterpret_cast<const sockaddr*>(&from), size);
    }

    void let_in(int listener) {
        sockaddr_in from{};
        socklen_t size = sizeof from;
        Fd fd(accept4(listener, reinterpret_cast<sockaddr*>(&from), &size, SOCK_CLOEXEC | SOCK_NONBLOCK));
        if (!fd || !is_private(from.sin_addr.s_addr)) return;
        const int on = 1, unsent = kUnsent;
        setsockopt(fd.get(), IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);
        // What waits in the socket delays everything after it, so the queue stays in the program, where it can be skipped.
        setsockopt(fd.get(), IPPROTO_TCP, TCP_NOTSENT_LOWAT, &unsent, sizeof unsent);
        Ssl ssl(SSL_new(context_.get()));
        if (!ssl || SSL_set_fd(ssl.get(), fd.get()) != 1) return;
        auto phone = std::make_unique<TlsSocket>(std::move(fd), std::move(ssl));
        {
            const std::lock_guard lock(mutex_);
            if (stopping_) return;
            arriving_ = phone.get();
        }
        const bool welcome = log_in(*phone);
        const std::lock_guard lock(mutex_);
        arriving_ = nullptr;
        if (welcome && !stopping_) ready_ = std::move(phone);
    }

    bool log_in(TlsSocket& phone) {
        const uint64_t deadline = deadline_after(kLoginTimeout);
        if (phone.accept(deadline) != Transport::Status::Ok) return false;
        // Reads the login and not a byte more. Whatever is wrong with it, nothing else is looked at.
        std::array<uint8_t, kLoginSize> bytes;
        for (size_t have = 0; have < bytes.size();) {
            const uint64_t now = now_ns();
            if (now >= deadline) return false;
            const auto part = phone.read(std::span(bytes).subspan(have), std::chrono::milliseconds((deadline - now) / 1'000'000));
            if (part.status != Transport::Status::Ok) return false;
            have += part.size;
        }
        protocol::StreamReader reader;
        reader.append(bytes);
        const auto item = reader.next();
        protocol::DecodeError error{};
        const auto message = item ? protocol::decode(item->header, item->payload, error) : std::nullopt;
        const auto* login = message ? std::get_if<protocol::WifiLogin>(&*message) : nullptr;
        if (!login) return false;
        if (is_paired(settings_.directory, login->key)) return true;
        log("Wi-Fi: refused a phone that is not paired. Connect it by cable and pair it");
        protocol::TransferWriter writer;
        writer.add(protocol::Disconnect{protocol::DisconnectReason::NotPaired}, now_ns());
        phone.write(writer.finish(now_ns()), 500ms);
        return false;
    }

    const WifiSettings settings_;
    const Fd wake_;

    mutable std::mutex mutex_;  // guards the seven below
    std::condition_variable changed_;
    bool stopping_ = false;
    bool wanted_ = false;     // pair() needs the port
    bool listening_ = false;
    Sha256 fingerprint_{};
    std::unique_ptr<Transport> ready_;
    Transport* arriving_ = nullptr;  // so that the destructor can interrupt it

    // Only used by the thread.
    std::optional<Identity> identity_;
    Context context_;
    std::string told_;

    std::thread thread_;
};

}  // namespace

std::unique_ptr<WirelessHost> make_wifi_host(WifiSettings settings) { return std::make_unique<WifiHost>(std::move(settings)); }

size_t paired_phones(const std::string& directory) { return read_phones(directory).size(); }

bool forget_phones(const std::string& directory) {
    return unlink(phones_file(directory).c_str()) == 0 || errno == ENOENT;
}

}  // namespace ocl
