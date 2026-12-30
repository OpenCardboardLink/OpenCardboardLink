#pragma once

#include <array>
#include <cstddef>
#include <cstdint>

#include "ocl/math.h"

namespace ocl::joycon {

/**
 * When the motion samples were taken. Bluetooth delivers reports late and in bursts, so arrival times cannot be used
 * as they are. The report's timer byte tells how many reports are missing; its unit is not documented and learned here.
 */
class ReportClock {
public:
    struct Step {
        float sample_seconds = 0;  // between the three samples of a report
        float lost_seconds = 0;    // covered by reports that never came
        uint64_t time_ns = 0;      // of the newest sample, now_ns() clock
        bool gap = false;          // so long a break that nothing is known about the time between
    };
    Step on_report(uint8_t timer, uint64_t arrival_ns);

private:
    void measure_period(uint64_t arrival_ns, int reports);

    bool started_ = false;
    uint8_t last_timer_ = 0;
    uint64_t last_arrival_ns_ = 0;
    double time_ns_ = 0;
    double period_ns_ = 15e6;

    std::array<uint8_t, 15> first_ticks_{};
    size_t first_tick_count_ = 0;
    float ticks_per_report_ = 0;  // 0: not known yet

    uint64_t window_start_ns_ = 0;
    int window_reports_ = 0;
};

/**
 * Orientation from gyroscope and accelerometer. The accelerometer corrects pitch and roll only. Nothing measures yaw,
 * so it drifts by whatever gyroscope error remains.
 */
class Fusion {
public:
    /** `accel` in g, `gyro` in rad/s, both in the device's axes. */
    void update(Vec3 accel, Vec3 gyro, float seconds);

    /** Bridges missing samples, assuming the rate went evenly from the last sample to `next_gyro`. */
    void bridge(Vec3 next_gyro, float seconds);

    /** Nothing is known about the last moments, so trust gravity more for a while. */
    void after_gap() { age_ = 0; }

    /** False until gravity has been seen once. */
    bool ready() const { return ready_; }
    Quat orientation() const { return q_; }
    /** Device axes, without bias, lightly smoothed. */
    Vec3 rate() const { return rate_; }
    Vec3 bias() const { return bias_; }

private:
    void turn(Vec3 gyro, float seconds);
    void correct_tilt(Vec3 accel, float seconds);
    void learn_bias(Vec3 accel, Vec3 gyro, float seconds);

    bool ready_ = false;
    Quat q_;
    Vec3 bias_, rate_, last_gyro_;
    float age_ = 0;

    // Extremes and sum of the current second, to see whether the device lies still.
    Vec3 gyro_min_, gyro_max_, accel_min_, accel_max_, gyro_sum_;
    float still_seconds_ = 0;
    int still_samples_ = 0;
};

}  // namespace ocl::joycon
