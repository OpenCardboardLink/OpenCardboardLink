#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <mutex>
#include <thread>

namespace ocl::driver {

/** Stands in for the display's vertical sync, which a phone on the other end of a cable cannot offer. */
class Vsync {
public:
    explicit Vsync(std::function<void()> tick) : tick_(std::move(tick)) {}
    ~Vsync() { stop(); }

    void set_rate(float hz) { interval_ns_ = static_cast<uint64_t>(1e9 / hz); }
    uint64_t interval_ns() const { return interval_ns_; }
    /** Counts vsyncs since the start. */
    uint64_t count() const { return count_; }

    /** Both from SteamVR's main thread. */
    void start();
    void stop();

private:
    void run();

    const std::function<void()> tick_;
    std::atomic<uint64_t> interval_ns_{16'666'667};
    std::atomic<uint64_t> count_{0};
    std::mutex mutex_;
    std::condition_variable wake_;
    bool stopping_ = false;  // guarded by mutex_
    std::thread thread_;
};

}  // namespace ocl::driver
