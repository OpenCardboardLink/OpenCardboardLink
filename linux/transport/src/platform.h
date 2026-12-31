#pragma once

#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/socket.h>
#endif

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <span>
#include <string>
#include <utility>
#include <vector>

#include "ocl/clock.h"

/** What Linux and Windows do differently with sockets, network cards and private files. */
namespace ocl {

/** Owns a socket or another descriptor that poll() takes. A Windows socket's number fits too. */
class Fd {
public:
    explicit Fd(int fd = -1) : fd_(fd) {}
    Fd(Fd&& other) noexcept : fd_(std::exchange(other.fd_, -1)) {}
    Fd& operator=(Fd&& other) noexcept {
        std::swap(fd_, other.fd_);
        return *this;
    }
    ~Fd();
    int get() const { return fd_; }
    explicit operator bool() const { return fd_ >= 0; }

private:
    int fd_;
};

/** Sockets that never block and are not inherited by other programs. */
namespace net {

/** SOCK_STREAM or SOCK_DGRAM, for IPv4. */
Fd open(int type);
Fd accept(int listener, sockaddr_in& from);
void set_option(int fd, int level, int option, int value);
/** Keeps what waits to be sent in the program, where it can be skipped, and not in a long queue of the system. */
void keep_queue_short(int fd);
/** Wakes everyone who waits for it, at both ends. */
void shut_down(int fd);

enum class Progress { Begun, Failed };
/** What became of the connect() that just returned an error on this thread. */
Progress connecting();

/** Bytes moved, 0 if it would have to wait, -1 if the connection is over. */
int64_t receive(int fd, std::span<uint8_t> buffer);
int64_t send(int fd, std::span<const uint8_t> data);

/** The last socket error on this thread. */
int last_error();
bool is_refused(int error);
std::string describe(int error);

/** 1: ready (or broken, which the next call will tell), 0: timeout, -1: error or closed */
int wait_for(int fd, short events, uint64_t deadline, const std::atomic<bool>& closed);
/** Waits until any is ready. */
void wait_any(std::span<pollfd> which, int timeout_ms);

/** Something to wait for together with sockets. */
class Wake {
public:
    Wake();
    int get() const { return fd_.get(); }
    void set();
    void clear();

private:
    Fd fd_;
};

std::string host_name();
/** Addresses in home networks, real network cards before virtual ones, such as those of containers. */
std::vector<std::array<uint8_t, 4>> own_addresses();
bool is_private(uint32_t address);  // network order

}  // namespace net

inline uint64_t deadline_after(std::chrono::milliseconds timeout) {
    return now_ns() + static_cast<uint64_t>(std::clamp<int64_t>(timeout.count(), 0, 86'400'000)) * 1'000'000;
}

/** Rounded up, for functions that take milliseconds. */
inline int remaining_ms(uint64_t deadline) {
    const uint64_t now = now_ns();
    return now >= deadline ? 0 : static_cast<int>((deadline - now + 999'999) / 1'000'000);
}

/** Replaces the file as a whole. Only this user may read it. */
bool write_private(const std::string& path, const std::string& content);
/** Makes it if needed. Only this user may look into it. */
void make_private_directory(const std::string& path);

}  // namespace ocl
