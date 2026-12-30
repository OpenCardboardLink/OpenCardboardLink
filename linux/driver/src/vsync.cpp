#include "vsync.h"

#include <chrono>

#ifdef _WIN32
#include <windows.h>

#include <timeapi.h>
#endif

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
#ifdef _WIN32
    timeBeginPeriod(1);  // or waiting could last 15 ms longer. SteamVR may do so too, and it ends with the process
#endif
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
