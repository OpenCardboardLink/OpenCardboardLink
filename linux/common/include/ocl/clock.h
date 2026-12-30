#pragma once

#ifdef _WIN32
#include <chrono>
#else
#include <time.h>
#endif

#include <cstdint>

namespace ocl {

/** CLOCK_MONOTONIC in nanoseconds, on Windows the performance counter. Every process on this PC sees the same clock. */
inline uint64_t now_ns() {
#ifdef _WIN32
    const auto t = std::chrono::steady_clock::now().time_since_epoch();
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(t).count());
#else
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return static_cast<uint64_t>(t.tv_sec) * 1'000'000'000ULL + static_cast<uint64_t>(t.tv_nsec);
#endif
}

}  // namespace ocl
