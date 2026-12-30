#pragma once

/**
 * For tests and tools only: the few POSIX functions they use, also on Windows. The modules have their own platform files.
 */
#ifdef _WIN32
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#else
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <signal.h>
#include <sys/socket.h>
#endif
#include <unistd.h>

#include <csignal>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <random>
#include <string>

#ifdef _WIN32

inline constexpr int SOCK_CLOEXEC = 0, MSG_NOSIGNAL = 0, SHUT_WR = SD_SEND, SHUT_RDWR = SD_BOTH;
#ifndef SIGPIPE
#define SIGPIPE 13  // signal() refuses it, which does no harm
#endif

namespace ocl::posix {
inline const bool started = [] {
    WSADATA data;
    return WSAStartup(MAKEWORD(2, 2), &data) == 0;
}();
}  // namespace ocl::posix

inline int recv(int fd, uint8_t* data, size_t size, int flags) {
    return ::recv(static_cast<SOCKET>(fd), reinterpret_cast<char*>(data), static_cast<int>(size), flags);
}
inline int send(int fd, const uint8_t* data, size_t size, int flags) {
    return ::send(static_cast<SOCKET>(fd), reinterpret_cast<const char*>(data), static_cast<int>(size), flags);
}
inline int setsockopt(int fd, int level, int name, const int* value, int size) {
    return ::setsockopt(static_cast<SOCKET>(fd), level, name, reinterpret_cast<const char*>(value), size);
}
inline int setsockopt(int fd, int level, int name, const timeval* value, int) {
    const DWORD ms = static_cast<DWORD>(value->tv_sec * 1000 + value->tv_usec / 1000);
    return ::setsockopt(static_cast<SOCKET>(fd), level, name, reinterpret_cast<const char*>(&ms), sizeof ms);
}
inline int poll(pollfd* which, unsigned long count, int timeout_ms) { return WSAPoll(which, count, timeout_ms); }

#endif

namespace ocl::posix {

inline void close_socket(int fd) {
#ifdef _WIN32
    closesocket(static_cast<SOCKET>(fd));
#else
    ::close(fd);
#endif
}

inline pollfd readable(int fd) {
    pollfd p{};
    p.fd = static_cast<decltype(p.fd)>(fd);
    p.events = POLLIN;
    return p;
}

/** Two connected stream sockets. */
inline bool socket_pair(int (&pair)[2]) {
#ifdef _WIN32
    const auto listener = static_cast<int>(::socket(AF_INET, SOCK_STREAM, 0));
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    auto* a = reinterpret_cast<sockaddr*>(&address);
    int size = sizeof address;
    pair[0] = static_cast<int>(::socket(AF_INET, SOCK_STREAM, 0));
    const bool good = bind(listener, a, size) == 0 && getsockname(listener, a, &size) == 0 && listen(listener, 1) == 0 &&
                      connect(pair[0], a, size) == 0;
    pair[1] = good ? static_cast<int>(accept(listener, nullptr, nullptr)) : -1;
    close_socket(listener);
    return pair[1] >= 0;
#else
    return socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair) == 0;
#endif
}

/** The settings directory of what this program starts and does from now on. Empty: the usual one. */
inline void set_config_home(const std::string& directory) {
#ifdef _WIN32
    _putenv_s("XDG_CONFIG_HOME", directory.c_str());
#else
    if (directory.empty()) unsetenv("XDG_CONFIG_HOME");
    else setenv("XDG_CONFIG_HOME", directory.c_str(), 1);
#endif
}

/** A new, empty directory that goes away with this. */
struct TempDir {
    std::filesystem::path path;
    TempDir() {
        path = std::filesystem::temp_directory_path() / ("ocl-test-" + std::to_string(std::random_device{}()));
        std::filesystem::create_directory(path);
    }
    ~TempDir() {
        std::error_code error;
        std::filesystem::remove_all(path, error);
    }
    TempDir(const TempDir&) = delete;
    TempDir& operator=(const TempDir&) = delete;
};

}  // namespace ocl::posix
