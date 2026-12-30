#include "vsync.h"

#include <chrono>

namespace ocl::driver {

void Vsync::start() {
    if (thread_.joinable()) return;
    stopping_ = false;
    thread_ = std::thread([this] { run(); });
}

void Vsync::stop() {
    {
        std::lock_guard lock(mutex_);
        stopping_ = true;
    }
    wake_.notify_all();
    if (thread_.joinable()) thread_.join();
}

void Vsync::run() {
    using Clock = std::chrono::steady_clock;
    auto next = Clock::now();
    std::unique_lock lock(mutex_);
    for (;;) {
        const std::chrono::nanoseconds interval(interval_ns_.load());
        next += interval;
        // After a suspended PC, go on from now instead of catching up.
        if (const auto now = Clock::now(); next < now) next = now + interval;
        if (wake_.wait_until(lock, next, [this] { return stopping_; })) return;
        ++count_;
        lock.unlock();
        tick_();
        lock.lock();
    }
}

}  // namespace ocl::driver
