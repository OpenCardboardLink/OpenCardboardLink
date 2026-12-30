#include "platform.h"

#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <netinet/tcp.h>
#include <sys/eventfd.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <filesystem>

namespace ocl {

Fd::~Fd() {
    if (fd_ >= 0) ::close(fd_);
}

namespace net {

Fd open(int type) { return Fd(socket(AF_INET, type | SOCK_CLOEXEC | SOCK_NONBLOCK, 0)); }

Fd accept(int listener, sockaddr_in& from) {
    socklen_t size = sizeof from;
    return Fd(accept4(listener, reinterpret_cast<sockaddr*>(&from), &size, SOCK_CLOEXEC | SOCK_NONBLOCK));
}

void set_option(int fd, int level, int option, int value) { setsockopt(fd, level, option, &value, sizeof value); }

void keep_queue_short(int fd) { set_option(fd, IPPROTO_TCP, TCP_NOTSENT_LOWAT, 16 * 1024); }

void shut_down(int fd) { shutdown(fd, SHUT_RDWR); }

Progress connecting() { return errno == EINPROGRESS ? Progress::Begun : Progress::Failed; }

int64_t receive(int fd, std::span<uint8_t> buffer) {
    for (;;) {
        const ssize_t n = recv(fd, buffer.data(), buffer.size(), 0);
        if (n > 0) return n;
        if (n < 0 && errno == EINTR) continue;
        return n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK) ? 0 : -1;
    }
}

int64_t send(int fd, std::span<const uint8_t> data) {
    for (;;) {
        const ssize_t n = ::send(fd, data.data(), data.size(), MSG_NOSIGNAL);
        if (n >= 0) return n;
        if (errno == EINTR) continue;
        return errno == EAGAIN || errno == EWOULDBLOCK ? 0 : -1;
    }
}

int last_error() { return errno; }
bool is_refused(int error) { return error == ECONNREFUSED; }
std::string describe(int error) { return std::strerror(error); }

int wait_for(int fd, short events, uint64_t deadline, const std::atomic<bool>& closed) {
    for (;;) {
        if (closed) return -1;
        pollfd p{fd, events, 0};
        const int n = poll(&p, 1, remaining_ms(deadline));
        if (n < 0 && errno == EINTR) continue;
        return n == 0 && closed ? -1 : n;
    }
}

void wait_any(std::span<pollfd> which, int timeout_ms) { poll(which.data(), which.size(), timeout_ms); }

Wake::Wake() : fd_(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)) {}

void Wake::set() {
    const uint64_t one = 1;
    (void)!::write(fd_.get(), &one, sizeof one);
}

void Wake::clear() {
    uint64_t count;
    (void)!::read(fd_.get(), &count, sizeof count);
}

std::string host_name() {
    char name[256] = "";
    gethostname(name, sizeof name - 1);
    return name;
}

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

bool is_private(uint32_t address) {
    const uint32_t a = ntohl(address);
    return a >> 24 == 10 || a >> 20 == 0xAC1 || a >> 16 == 0xC0A8 || a >> 16 == 0xA9FE || a >> 24 == 127;
}

}  // namespace net

bool write_private(const std::string& path, const std::string& content) {
    const std::string temporary = path + ".new";
    unlink(temporary.c_str());
    const Fd fd(::open(temporary.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600));
    if (!fd) return false;
    size_t written = 0;
    while (written < content.size()) {
        const ssize_t n = ::write(fd.get(), content.data() + written, content.size() - written);
        if (n <= 0) return false;
        written += static_cast<size_t>(n);
    }
    return fsync(fd.get()) == 0 && rename(temporary.c_str(), path.c_str()) == 0;
}

void make_private_directory(const std::string& path) {
    std::error_code error;
    std::filesystem::create_directories(path, error);
    chmod(path.c_str(), 0700);
}

}  // namespace ocl
