#include "ocl/ipc.h"

#include <fcntl.h>
#include <poll.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>
#include <type_traits>

#include "ocl/clock.h"

namespace ocl::ipc {
namespace {

constexpr uint32_t kMagic = 0x49434C4F;

/** First datagram in each direction. */
struct Greeting {
    uint32_t magic = kMagic;
    uint32_t version = kVersion;
};

socklen_t make_address(const std::string& name, sockaddr_un& address) {
    address = {};
    address.sun_family = AF_UNIX;
    const size_t size = std::min(name.size(), sizeof address.sun_path - 1);
    std::memcpy(address.sun_path + 1, name.data(), size);  // the leading zero byte makes it abstract
    return static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + 1 + size);
}

bool same_user(int socket) {
    ucred peer{};
    socklen_t size = sizeof peer;
    return getsockopt(socket, SOL_SOCKET, SO_PEERCRED, &peer, &size) == 0 && peer.uid == geteuid();
}

/** Remaining time for poll(), rounded up. */
int remaining_ms(uint64_t deadline) {
    const uint64_t now = now_ns();
    return now >= deadline ? 0 : static_cast<int>((deadline - now + 999'999) / 1'000'000);
}

uint64_t deadline_after(std::chrono::milliseconds timeout) {
    return now_ns() + static_cast<uint64_t>(std::max<int64_t>(timeout.count(), 0)) * 1'000'000;
}

/** 1: readable, 0: timeout, -1: error */
int wait_readable(int fd, uint64_t deadline) {
    for (;;) {
        pollfd p{fd, POLLIN, 0};
        const int n = poll(&p, 1, remaining_ms(deadline));
        if (n < 0 && errno == EINTR) continue;
        return n;
    }
}

bool greet(int socket, std::chrono::milliseconds timeout) {
    const Greeting mine;
    if (send(socket, &mine, sizeof mine, MSG_NOSIGNAL) != sizeof mine) return false;
    if (wait_readable(socket, deadline_after(timeout)) != 1) return false;
    Greeting theirs;
    return recv(socket, &theirs, sizeof theirs, 0) == sizeof theirs && theirs.magic == kMagic &&
           theirs.version == kVersion;
}

uint64_t page_align(uint64_t size) { return (size + 4095) & ~uint64_t{4095}; }

/** Reads the message with that index out of the datagram. */
template <class Variant, size_t I = 0>
bool unpack(uint32_t index, const uint8_t* data, size_t size, Variant& out) {
    if constexpr (I == std::variant_size_v<Variant>) {
        return false;
    } else {
        if (index != I) return unpack<Variant, I + 1>(index, data, size, out);
        using T = std::variant_alternative_t<I, Variant>;
        static_assert(std::is_trivially_copyable_v<T>);
        if (size != sizeof(T)) return false;
        T message;
        std::memcpy(static_cast<void*>(&message), data, sizeof message);
        out = message;
        return true;
    }
}

template <class Variant>
struct LargestOf;
template <class... T>
struct LargestOf<std::variant<T...>> {
    static constexpr size_t value = std::max({sizeof(T)...});
};

}  // namespace

Fd& Fd::operator=(Fd&& other) noexcept {
    if (this != &other) {
        if (fd_ >= 0) ::close(fd_);
        fd_ = other.release();
    }
    return *this;
}

Fd::~Fd() {
    if (fd_ >= 0) ::close(fd_);
}

std::unique_ptr<FrameMemory> FrameMemory::create(uint32_t width, uint32_t height) {
    if (width == 0 || height == 0 || width > kMaxFrameSide || height > kMaxFrameSide) return nullptr;
    FrameBuffers layout{width, height, width * 4, page_align(uint64_t{width} * 4 * height)};
    Fd fd(memfd_create("ocl-frames", MFD_CLOEXEC | MFD_ALLOW_SEALING));
    const uint64_t total = layout.slot_bytes * kFrameSlots;
    if (!fd || ftruncate(fd.get(), static_cast<off_t>(total)) != 0) return nullptr;
    // The other side relies on this: a mapped file that shrinks crashes whoever reads it.
    if (fcntl(fd.get(), F_ADD_SEALS, F_SEAL_SHRINK | F_SEAL_GROW) != 0) return nullptr;
    void* base = mmap(nullptr, total, PROT_READ | PROT_WRITE, MAP_SHARED, fd.get(), 0);
    if (base == MAP_FAILED) return nullptr;
    return std::unique_ptr<FrameMemory>(new FrameMemory(layout, std::move(fd), static_cast<uint8_t*>(base)));
}

std::unique_ptr<FrameMemory> FrameMemory::map(const FrameBuffers& layout, Fd fd) {
    if (!fd || layout.width == 0 || layout.height == 0 || layout.width > kMaxFrameSide ||
        layout.height > kMaxFrameSide || layout.stride < layout.width * 4 || layout.stride > kMaxFrameSide * 8 ||
        layout.slot_bytes < uint64_t{layout.stride} * layout.height || layout.slot_bytes > (uint64_t{1} << 30)) {
        return nullptr;
    }
    const uint64_t total = layout.slot_bytes * kFrameSlots;
    const int seals = fcntl(fd.get(), F_GET_SEALS);
    const off_t size = lseek(fd.get(), 0, SEEK_END);
    if (seals < 0 || (seals & F_SEAL_SHRINK) == 0 || size < 0 || static_cast<uint64_t>(size) < total) return nullptr;
    void* base = mmap(nullptr, total, PROT_READ, MAP_SHARED, fd.get(), 0);
    if (base == MAP_FAILED) return nullptr;
    return std::unique_ptr<FrameMemory>(new FrameMemory(layout, std::move(fd), static_cast<uint8_t*>(base)));
}

FrameMemory::~FrameMemory() { munmap(base_, layout_.slot_bytes * kFrameSlots); }

template <class Out, class In>
bool Channel<Out, In>::send(const Out& message, int fd) {
    if (closed_) return false;
    uint32_t index = static_cast<uint32_t>(message.index());
    return std::visit(
        [&](const auto& m) {
            iovec parts[2] = {{&index, sizeof index}, {const_cast<void*>(static_cast<const void*>(&m)), sizeof m}};
            msghdr header{};
            header.msg_iov = parts;
            header.msg_iovlen = 2;
            alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))] = {};
            if (fd >= 0) {
                header.msg_control = control;
                header.msg_controllen = sizeof control;
                cmsghdr* c = CMSG_FIRSTHDR(&header);
                c->cmsg_level = SOL_SOCKET;
                c->cmsg_type = SCM_RIGHTS;
                c->cmsg_len = CMSG_LEN(sizeof(int));
                std::memcpy(CMSG_DATA(c), &fd, sizeof fd);
            }
            return sendmsg(socket_.get(), &header, MSG_NOSIGNAL | MSG_DONTWAIT) ==
                   static_cast<ssize_t>(sizeof index + sizeof m);
        },
        message);
}

template <class Out, class In>
Status Channel<Out, In>::receive(In& message, Fd& fd, std::chrono::milliseconds timeout) {
    const uint64_t deadline = deadline_after(timeout);
    for (;;) {
        if (closed_) return Status::Closed;
        const int ready = wait_readable(socket_.get(), deadline);
        if (ready < 0) return Status::Closed;
        if (ready == 0) return Status::Timeout;

        uint32_t index = 0;
        uint8_t data[LargestOf<In>::value];
        iovec parts[2] = {{&index, sizeof index}, {data, sizeof data}};
        msghdr header{};
        header.msg_iov = parts;
        header.msg_iovlen = 2;
        alignas(cmsghdr) char control[CMSG_SPACE(sizeof(int))];
        header.msg_control = control;
        header.msg_controllen = sizeof control;
        const ssize_t size = recvmsg(socket_.get(), &header, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
        if (size < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (size <= 0) return Status::Closed;

        Fd received;
        for (cmsghdr* c = CMSG_FIRSTHDR(&header); c; c = CMSG_NXTHDR(&header, c)) {
            if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS && c->cmsg_len == CMSG_LEN(sizeof(int))) {
                int n;
                std::memcpy(&n, CMSG_DATA(c), sizeof n);
                received = Fd(n);
            }
        }
        if ((header.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) || static_cast<size_t>(size) < sizeof index ||
            !unpack(index, data, static_cast<size_t>(size) - sizeof index, message)) {
            return Status::Closed;  // same version on both sides, so this cannot be repaired by reading on
        }
        fd = std::move(received);
        return Status::Ok;
    }
}

template <class Out, class In>
void Channel<Out, In>::close() {
    closed_ = true;
    shutdown(socket_.get(), SHUT_RDWR);
}

template class Channel<ToServer, ToDriver>;
template class Channel<ToDriver, ToServer>;

std::string default_name() { return "opencardboardlink.driver." + std::to_string(geteuid()); }

std::unique_ptr<DriverEnd> connect(const std::string& name) {
    Fd fd(socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0));
    sockaddr_un address;
    const socklen_t size = make_address(name, address);
    // A Unix socket connects at once or fails, unless the listener's queue is full.
    timeval limit{1, 0};
    if (!fd) return nullptr;
    setsockopt(fd.get(), SOL_SOCKET, SO_SNDTIMEO, &limit, sizeof limit);
    if (::connect(fd.get(), reinterpret_cast<sockaddr*>(&address), size) != 0) return nullptr;
    if (!same_user(fd.get()) || !greet(fd.get(), std::chrono::seconds(1))) return nullptr;
    return std::make_unique<DriverEnd>(std::move(fd));
}

std::unique_ptr<Listener> Listener::open(std::string& error, const std::string& name) {
    Fd fd(socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0));
    sockaddr_un address;
    const socklen_t size = make_address(name, address);
    if (!fd || bind(fd.get(), reinterpret_cast<sockaddr*>(&address), size) != 0 || listen(fd.get(), 4) != 0) {
        error = errno == EADDRINUSE ? "another OpenCardboardLink client is already running"
                                    : std::string("cannot open the driver socket: ") + std::strerror(errno);
        return nullptr;
    }
    return std::unique_ptr<Listener>(new Listener(std::move(fd)));
}

std::unique_ptr<ServerEnd> Listener::accept(std::chrono::milliseconds timeout) {
    if (wait_readable(socket_.get(), deadline_after(timeout)) != 1) return nullptr;
    Fd fd(accept4(socket_.get(), nullptr, nullptr, SOCK_CLOEXEC));
    if (!fd || !same_user(fd.get()) || !greet(fd.get(), std::chrono::seconds(1))) return nullptr;
    return std::make_unique<ServerEnd>(std::move(fd));
}

}  // namespace ocl::ipc
