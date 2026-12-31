#include "platform.h"

#include <iphlpapi.h>
#include <windows.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <io.h>
#include <algorithm>
#include <system_error>

namespace ocl {
namespace {

/** Before the first socket, and never undone. */
void start_winsock() {
    static const bool started = [] {
        WSADATA data;
        return WSAStartup(MAKEWORD(2, 2), &data) == 0;
    }();
    (void)started;
}

Fd prepared(SOCKET socket) {
    if (socket == INVALID_SOCKET) return Fd();
    u_long on = 1;
    ioctlsocket(socket, static_cast<long>(FIONBIO), &on);
    SetHandleInformation(reinterpret_cast<HANDLE>(socket), HANDLE_FLAG_INHERIT, 0);
    return Fd(static_cast<int>(socket));
}

SOCKET number(int fd) { return static_cast<SOCKET>(fd); }

}  // namespace

Fd::~Fd() {
    if (fd_ >= 0) closesocket(number(fd_));
}

namespace net {

Fd open(int type) {
    start_winsock();
    return prepared(socket(AF_INET, type, 0));
}

Fd accept(int listener, sockaddr_in& from) {
    int size = sizeof from;
    return prepared(::accept(number(listener), reinterpret_cast<sockaddr*>(&from), &size));
}

void set_option(int fd, int level, int option, int value) {
    // Elsewhere SO_REUSEADDR only skips the wait after an earlier run. Here that is the default, and the option would let
    // two programs have the same port.
    if (level == SOL_SOCKET && option == SO_REUSEADDR) option = SO_EXCLUSIVEADDRUSE;
    setsockopt(number(fd), level, option, reinterpret_cast<const char*>(&value), sizeof value);
}

void keep_queue_short(int fd) {
    // Counts what the other end has not confirmed yet too, so it must cover one round trip.
    set_option(fd, SOL_SOCKET, SO_SNDBUF, 64 * 1024);
}

void shut_down(int fd) { shutdown(number(fd), SD_BOTH); }

Progress connecting() { return WSAGetLastError() == WSAEWOULDBLOCK ? Progress::Begun : Progress::Failed; }

int64_t receive(int fd, std::span<uint8_t> buffer) {
    const int n = recv(number(fd), reinterpret_cast<char*>(buffer.data()), static_cast<int>(buffer.size()), 0);
    if (n > 0) return n;
    return n < 0 && WSAGetLastError() == WSAEWOULDBLOCK ? 0 : -1;
}

int64_t send(int fd, std::span<const uint8_t> data) {
    // Windows takes any amount in one call as long as its queue is not full yet, and what waits there cannot be dropped.
    data = data.first(std::min<size_t>(data.size(), 16 * 1024));
    const int n = ::send(number(fd), reinterpret_cast<const char*>(data.data()), static_cast<int>(data.size()), 0);
    if (n >= 0) return n;
    return WSAGetLastError() == WSAEWOULDBLOCK ? 0 : -1;
}

int last_error() { return WSAGetLastError(); }
bool is_refused(int error) { return error == WSAECONNREFUSED; }
std::string describe(int error) { return std::system_category().message(error); }

int wait_for(int fd, short events, uint64_t deadline, const std::atomic<bool>& closed) {
    for (;;) {
        if (closed) return -1;
        // In pieces, because it is not documented that a shutdown by another thread ends the wait.
        const int left = remaining_ms(deadline);
        WSAPOLLFD p{number(fd), events, 0};
        const int n = WSAPoll(&p, 1, std::min(left, 50));
        if (n != 0) return n;
        if (left <= 50) return closed ? -1 : 0;
    }
}

void wait_any(std::span<pollfd> which, int timeout_ms) {
    WSAPoll(which.data(), static_cast<ULONG>(which.size()), timeout_ms);
}

/** A socket that sends to itself, since WSAPoll() takes nothing but sockets. */
Wake::Wake() : fd_(open(SOCK_DGRAM)) {
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int size = sizeof address;
    auto* a = reinterpret_cast<sockaddr*>(&address);
    if (bind(number(fd_.get()), a, sizeof address) != 0 || getsockname(number(fd_.get()), a, &size) != 0 ||
        connect(number(fd_.get()), a, sizeof address) != 0) {
        fd_ = Fd();
    }
}

void Wake::set() {
    const char one = 1;
    ::send(number(fd_.get()), &one, 1, 0);
}

void Wake::clear() {
    char buffer[8];
    while (recv(number(fd_.get()), buffer, sizeof buffer, 0) > 0) {
    }
}

std::string host_name() {
    start_winsock();
    char name[256] = "";
    gethostname(name, sizeof name - 1);
    return name;
}

std::vector<std::array<uint8_t, 4>> own_addresses() {
    start_winsock();
    ULONG size = 32 * 1024;
    std::vector<uint8_t> buffer;
    ULONG result = ERROR_BUFFER_OVERFLOW;
    for (int i = 0; i < 3 && result == ERROR_BUFFER_OVERFLOW; ++i) {
        buffer.resize(size);
        result = GetAdaptersAddresses(
            AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER | GAA_FLAG_INCLUDE_GATEWAYS,
            nullptr, reinterpret_cast<IP_ADAPTER_ADDRESSES*>(buffer.data()), &size);
    }
    if (result != NO_ERROR) return {};
    std::vector<std::array<uint8_t, 4>> real, others;
    for (const auto* a = reinterpret_cast<const IP_ADAPTER_ADDRESSES*>(buffer.data()); a; a = a->Next) {
        if (a->OperStatus != IfOperStatusUp || a->IfType == IF_TYPE_SOFTWARE_LOOPBACK) continue;
        // The switches of virtual machines call themselves Ethernet too, but lead nowhere.
        const bool leads_out = a->FirstGatewayAddress != nullptr;
        for (const auto* u = a->FirstUnicastAddress; u; u = u->Next) {
            if (u->Address.lpSockaddr->sa_family != AF_INET) continue;
            const uint32_t address = reinterpret_cast<const sockaddr_in*>(u->Address.lpSockaddr)->sin_addr.s_addr;
            if (!is_private(address)) continue;
            std::array<uint8_t, 4> bytes;
            std::memcpy(bytes.data(), &address, 4);
            (leads_out ? real : others).push_back(bytes);
        }
    }
    real.insert(real.end(), others.begin(), others.end());
    return real;
}

bool is_private(uint32_t address) {
    const uint32_t a = ntohl(address);
    return a >> 24 == 10 || a >> 20 == 0xAC1 || a >> 16 == 0xC0A8 || a >> 16 == 0xA9FE || a >> 24 == 127;
}

}  // namespace net

// The settings lie in the user's own AppData, which Windows lets no other user read. New files inherit that.

bool write_private(const std::string& path, const std::string& content) {
    const std::string temporary = path + ".new";
    std::FILE* file = std::fopen(temporary.c_str(), "wb");
    if (!file) return false;
    bool good = std::fwrite(content.data(), 1, content.size(), file) == content.size();
    good = std::fflush(file) == 0 && _commit(_fileno(file)) == 0 && good;
    good = std::fclose(file) == 0 && good;
    if (good && MoveFileExA(temporary.c_str(), path.c_str(), MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) return true;
    errno = EACCES;
    return false;
}

void make_private_directory(const std::string& path) {
    std::error_code error;
    std::filesystem::create_directories(path, error);
}

}  // namespace ocl
