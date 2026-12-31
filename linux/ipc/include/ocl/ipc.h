#pragma once

#include <array>
#include <atomic>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <span>
#include <string>
#include <variant>

#include "ocl/hand.h"
#include "ocl/math.h"

/**
 * Connection between the PC client (opencardboardlink) and the SteamVR driver, which SteamVR loads into its own process.
 *
 * It is an abstract Unix socket, because SteamVR runs in a container that shares neither /tmp nor $XDG_RUNTIME_DIR
 * for certain. Both ends accept only peers with the same user ID. On Windows it is a named pipe. It is not the OCL Protocol, and both ends come from the
 * same build: another version is refused.
 */
namespace ocl::ipc {

inline constexpr uint32_t kVersion = 1;
inline constexpr uint32_t kFrameSlots = 3;
inline constexpr uint32_t kMaxFrameSide = 8192;

/** Tangents of the angles from the view axis to each edge, all positive for a normal eye. */
struct EyeFov {
    float left = 1, right = 1, top = 1, bottom = 1;
};

// PC client to driver.

struct HmdConfig {
    uint32_t eye_width = 0, eye_height = 0;
    float refresh_hz = 60;
    float ipd_m = 0.063f;
    std::array<EyeFov, 2> fov;
};

/** Head and hands together, about 250 times a second. */
struct Tracking {
    HeadState head;
    std::array<HandState, 2> hands;
};

/** The driver may write into this slot again. */
struct FrameDone {
    uint32_t slot = 0;
};

// Driver to PC client.

/** Comes with a memfd (on Windows the handle of a file mapping) holding kFrameSlots images of `slot_bytes` each, one after another. Replaces an earlier one. */
struct FrameBuffers {
    uint32_t width = 0, height = 0;  // both eyes side by side
    uint32_t stride = 0;             // bytes per row, R8G8B8A8 sRGB
    uint64_t slot_bytes = 0;
};

struct FrameReady {
    uint32_t slot = 0;
    uint64_t frame_id = 0;
    uint64_t present_time_ns = 0;
    Quat head_orientation;  // the head pose this was rendered for, so the phone can correct for movement since then
};

using ToDriver = std::variant<HmdConfig, Tracking, FrameDone>;
using ToServer = std::variant<FrameBuffers, FrameReady, Haptic>;

#ifdef _WIN32
using NativeFd = void*;  // a HANDLE; INVALID_HANDLE_VALUE is never kept
inline constexpr NativeFd kNoFd = nullptr;
#else
using NativeFd = int;
inline constexpr NativeFd kNoFd = -1;
#endif

/** Owns a file descriptor. */
class Fd {
public:
    Fd() = default;
    explicit Fd(NativeFd fd) : fd_(fd) {}
    Fd(Fd&& other) noexcept : fd_(other.release()) {}
    Fd& operator=(Fd&& other) noexcept;
    ~Fd();
    NativeFd get() const { return fd_; }
    NativeFd release() {
        const NativeFd fd = fd_;
        fd_ = kNoFd;
        return fd;
    }
    explicit operator bool() const { return fd_ != kNoFd; }

private:
    NativeFd fd_ = kNoFd;
};

/** kFrameSlots images in shared memory, mapped until destroyed. */
class FrameMemory {
public:
    /** Driver side: creates the memory. Null on failure. */
    static std::unique_ptr<FrameMemory> create(uint32_t width, uint32_t height);
    /** PC client side: maps what came with FrameBuffers. Null unless the sizes are sane and the memory can hold them. */
    static std::unique_ptr<FrameMemory> map(const FrameBuffers& layout, Fd fd);
    ~FrameMemory();
    FrameMemory(const FrameMemory&) = delete;
    FrameMemory& operator=(const FrameMemory&) = delete;

    const FrameBuffers& layout() const { return layout_; }
    NativeFd fd() const { return fd_.get(); }
    /** slot < kFrameSlots */
    std::span<uint8_t> slot(uint32_t slot) const {
        return {base_ + slot * layout_.slot_bytes, static_cast<size_t>(layout_.slot_bytes)};
    }

private:
    FrameMemory(FrameBuffers layout, Fd fd, uint8_t* base) : layout_(layout), fd_(std::move(fd)), base_(base) {}
    FrameBuffers layout_;
    Fd fd_;
    uint8_t* base_;
};

enum class Status { Ok, Timeout, Closed };

/** One end of the connection. send() from any thread, receive() from one. Messages arrive whole and in order. */
template <class Out, class In>
class Channel {
public:
    explicit Channel(Fd socket);
    ~Channel();

    /** Never blocks: a full socket drops the message and returns false. `fd` is only for FrameBuffers. */
    bool send(const Out& message, NativeFd fd = kNoFd);

    /** `fd` receives the descriptor sent with FrameBuffers. */
    Status receive(In& message, Fd& fd, std::chrono::milliseconds timeout);

    /** Wakes receive(), which then returns Closed. */
    void close();

private:
#ifdef _WIN32
    struct Pipe;
    const std::unique_ptr<Pipe> pipe_;
#else
    Fd socket_;
#endif
    std::atomic<bool> closed_{false};
};

using DriverEnd = Channel<ToServer, ToDriver>;
using ServerEnd = Channel<ToDriver, ToServer>;

/** Default socket name for this user, without the leading zero byte. */
std::string default_name();

/** Driver side. Null if the PC client is not running, or is another version. Takes at most about a second. */
std::unique_ptr<DriverEnd> connect(const std::string& name = default_name());

/** PC client side. */
class Listener {
public:
    /** Null and `error` if the name is taken, which means that another PC client is running. */
    static std::unique_ptr<Listener> open(std::string& error, const std::string& name = default_name());
    /** Null on timeout or a refused peer. */
    std::unique_ptr<ServerEnd> accept(std::chrono::milliseconds timeout);

private:
    explicit Listener(Fd socket) : socket_(std::move(socket)) {}
    Fd socket_;
#ifdef _WIN32
    std::string name_;
#endif
};

}  // namespace ocl::ipc
