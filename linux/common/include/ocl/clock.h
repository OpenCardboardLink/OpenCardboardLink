#pragma once

#include <time.h>

#include <cstdint>

namespace ocl {

/** CLOCK_MONOTONIC in nanoseconds. Every process on this PC sees the same clock. */
inline uint64_t now_ns() {
    timespec t{};
    clock_gettime(CLOCK_MONOTONIC, &t);
    return static_cast<uint64_t>(t.tv_sec) * 1'000'000'000ULL + static_cast<uint64_t>(t.tv_nsec);
}

}  // namespace ocl
