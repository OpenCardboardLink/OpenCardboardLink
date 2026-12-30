#pragma once

#include <poll.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdint>

#include "ocl/clock.h"

namespace ocl {

inline uint64_t deadline_after(std::chrono::milliseconds timeout) {
    return now_ns() + static_cast<uint64_t>(std::clamp<int64_t>(timeout.count(), 0, 86'400'000)) * 1'000'000;
}

/** 1: ready (or broken, which the next call will tell), 0: timeout, -1: error */
inline int wait_for(int fd, short events, uint64_t deadline) {
    for (;;) {
        const uint64_t now = now_ns();
        pollfd p{fd, events, 0};
        const int n = poll(&p, 1, now >= deadline ? 0 : static_cast<int>((deadline - now + 999'999) / 1'000'000));
        if (n >= 0 || errno != EINTR) return n;
    }
}

}  // namespace ocl
