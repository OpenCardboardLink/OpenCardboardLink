#pragma once

#include <atomic>
#include <functional>
#include <memory>
#include <mutex>
#include <optional>
#include <thread>
#include <vector>

#include "ocl/ipc.h"
#include "video_pipeline.h"

namespace ocl::server {

/** The connection to the SteamVR driver, which may come and go. Methods may be called from any thread. */
class DriverLink {
public:
    using OnPicture = std::function<void(Picture)>;
    using OnHaptic = std::function<void(const Haptic&)>;

    /** The callbacks run on this object's thread, between start() and stop(). */
    DriverLink(std::unique_ptr<ipc::Listener> listener, OnPicture on_picture, OnHaptic on_haptic);
    ~DriverLink();

    void start();
    /** Ends the thread and the connection. The other methods then do nothing. */
    void stop();

    /** Sent at once if it is new, and to each driver that connects later. */
    void set_hmd(const ipc::HmdConfig& config);
    void send_tracking(const ipc::Tracking& tracking);
    bool connected() const;

private:
    /** Shared with the pictures in use, which may outlive a connection or even this object. */
    struct Slots {
        std::mutex mutex;
        std::shared_ptr<ipc::ServerEnd> channel;
        uint64_t buffers = 0;            // increases with each FrameBuffers, since slot numbers start again
        std::vector<uint32_t> unsent;    // FrameDone that did not fit into the socket; at most one per slot
        void done(uint32_t slot, uint64_t of_buffers);
        void retry();
    };
    void run();
    void serve(ipc::ServerEnd& channel);
    void send_hmd_locked();

    const std::unique_ptr<ipc::Listener> listener_;
    const OnPicture on_picture_;
    const OnHaptic on_haptic_;
    const std::shared_ptr<Slots> slots_ = std::make_shared<Slots>();
    std::atomic<bool> stopping_{false};

    mutable std::mutex mutex_;  // guards the three below; taken before Slots::mutex
    std::shared_ptr<ipc::ServerEnd> channel_;
    std::optional<ipc::HmdConfig> hmd_;
    bool hmd_sent_ = false;

    std::thread thread_;
};

}  // namespace ocl::server
