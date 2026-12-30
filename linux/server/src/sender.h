#pragma once

#include <condition_variable>
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <optional>
#include <thread>
#include <vector>

#include "ocl/protocol.h"
#include "ocl/transport.h"

namespace ocl::server {

/**
 * The only writer of one connection, on its own thread. Control messages go out before the next piece of video, so
 * they wait for one transfer (16 KB) at most, never for a whole frame.
 *
 * All methods may be called from any thread. The Transport must live until finish() or the destructor returns.
 */
class Sender {
public:
    static constexpr size_t kMaxControl = 64;

    struct Frame {
        std::optional<protocol::VideoConfig> config;  // goes out first, if this frame starts a stream
        uint32_t stream = 0, frame = 0;
        bool keyframe = false;
        uint64_t render_time_ns = 0;
        Quat head_orientation;
        std::vector<uint8_t> data;
        /** Called on the sender thread after the last piece, with the time it took since send_frame(). */
        std::function<void(uint64_t send_ns)> on_sent;
    };

    Sender(Transport& transport, std::chrono::milliseconds write_timeout);
    ~Sender();

    /**
     * Never blocks. False once the connection is over, or if the queue is full. Losing a PING, PONG or haptic pulse to
     * a full queue is harmless; losing anything else ends the connection. The times in PING and PONG are filled in on
     * sending.
     */
    bool send(protocol::Message message);

    /** Never blocks. False if the last frame is not sent yet, or the connection is over. */
    bool send_frame(Frame frame);

    /** Why writing failed, if it did. */
    std::optional<Transport::Status> failure() const;

    /** Sends what is queued and DISCONNECT, for at most that long, then closes the connection. */
    void finish(protocol::DisconnectReason reason, std::chrono::milliseconds timeout);

private:
    void run();
    /** False: stop. */
    bool write(protocol::TransferWriter& writer);
    void stop();

    Transport& transport_;
    const std::chrono::milliseconds write_timeout_;

    mutable std::mutex mutex_;  // guards everything below, except what run() keeps to itself
    std::condition_variable changed_;
    std::deque<protocol::Message> control_;
    std::optional<Frame> next_frame_;
    uint64_t frame_queued_at_ = 0;
    bool frame_busy_ = false;  // from send_frame() until the last piece is written
    bool finishing_ = false;   // no more video, and stop once control_ is empty
    bool stopped_ = false;
    std::optional<Transport::Status> failure_;

    std::thread thread_;
};

}  // namespace ocl::server
