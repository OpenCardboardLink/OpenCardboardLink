#include "fusion.h"

#include <algorithm>
#include <cmath>

namespace ocl::joycon {
namespace {

constexpr float kDegree = kPi / 180;
constexpr float kMaxBias = 6 * kDegree;           // more is a slow turn, not an error
constexpr float kStillGyroRange = 2 * kDegree;    // the sensor's noise stays below, a hand's trembling does not
constexpr float kStillAccelRange = 0.05f;
constexpr double kNominalPeriodNs = 15e6;
constexpr uint64_t kGapNs = 250'000'000;

Vec3 min3(Vec3 a, Vec3 b) { return {std::min(a.x, b.x), std::min(a.y, b.y), std::min(a.z, b.z)}; }
Vec3 max3(Vec3 a, Vec3 b) { return {std::max(a.x, b.x), std::max(a.y, b.y), std::max(a.z, b.z)}; }
bool all_below(Vec3 a, float limit) { return a.x < limit && a.y < limit && a.z < limit; }

}  // namespace

ReportClock::Step ReportClock::on_report(uint8_t timer, uint64_t arrival_ns) {
    Step step;
    const double arrival = static_cast<double>(arrival_ns);
    if (!started_ || arrival_ns < last_arrival_ns_ || arrival_ns - last_arrival_ns_ > kGapNs) {
        step.gap = started_;
        started_ = true;
        time_ns_ = arrival;
        window_reports_ = 0;
        window_start_ns_ = arrival_ns;
    } else {
        const uint8_t ticks = static_cast<uint8_t>(timer - last_timer_);
        int lost = 0;
        if (ticks_per_report_ <= 0) {
            first_ticks_[first_tick_count_++] = ticks;
            if (first_tick_count_ == first_ticks_.size()) {
                std::sort(first_ticks_.begin(), first_ticks_.end());
                ticks_per_report_ = first_ticks_[first_ticks_.size() / 2];
                first_tick_count_ = 0;
            }
        } else {
            const float reports = static_cast<float>(ticks) / ticks_per_report_;
            // Never more than really fits into the time since the last report.
            const double room = (arrival - time_ns_ - period_ns_) / period_ns_;
            lost = std::max(0, static_cast<int>(std::lround(std::min(static_cast<double>(reports) - 1, room))));
            if (lost == 0 && reports > 0) {
                ticks_per_report_ += (std::min(static_cast<float>(ticks), ticks_per_report_ * 2) - ticks_per_report_) * 0.02f;
            }
        }
        step.lost_seconds = static_cast<float>(lost * period_ns_ * 1e-9);
        time_ns_ += period_ns_ * (1 + lost);
        // The least delayed reports show the true time. Later ones pull only a little, to follow clock drift.
        time_ns_ += arrival < time_ns_ ? arrival - time_ns_ : (arrival - time_ns_) * 0.02;
        measure_period(arrival_ns, 1 + lost);
    }
    last_timer_ = timer;
    last_arrival_ns_ = arrival_ns;
    step.sample_seconds = static_cast<float>(period_ns_ * 1e-9 / 3);
    step.time_ns = static_cast<uint64_t>(time_ns_);
    return step;
}

void ReportClock::measure_period(uint64_t arrival_ns, int reports) {
    window_reports_ += reports;
    if (window_reports_ < 300) return;
    const double measured = static_cast<double>(arrival_ns - window_start_ns_) / window_reports_;
    // Some Bluetooth stacks make it 11 ms. Close to 15 ms the difference is only the measurement's own error.
    period_ns_ = std::fabs(measured - kNominalPeriodNs) < 1.5e6 ? kNominalPeriodNs : std::clamp(measured, 5e6, 20e6);
    window_reports_ = 0;
    window_start_ns_ = arrival_ns;
}

void Fusion::update(Vec3 accel, Vec3 gyro, float seconds) {
    if (!finite(accel) || !finite(gyro) || !(seconds > 0) || seconds > 0.25f) return;
    if (!ready_) last_gyro_ = gyro;
    turn((last_gyro_ + gyro) * 0.5f, seconds);
    last_gyro_ = gyro;
    rate_ = rate_ + ((gyro - bias_) - rate_) * 0.4f;
    age_ += seconds;
    correct_tilt(accel, seconds);
    learn_bias(accel, gyro, seconds);
}

void Fusion::bridge(Vec3 next_gyro, float seconds) {
    if (!ready_ || !finite(next_gyro) || !(seconds > 0) || seconds > 0.5f) return;
    turn((last_gyro_ + next_gyro) * 0.5f, seconds);
}

void Fusion::turn(Vec3 gyro, float seconds) {
    q_ = normalized(q_ * from_angular_velocity(gyro - bias_, seconds));
}

void Fusion::correct_tilt(Vec3 accel, float seconds) {
    const float size = length(accel);
    const float trust = std::clamp((0.2f - std::fabs(size - 1)) / 0.15f, 0.0f, 1.0f);
    if (trust <= 0) return;  // moving: this is not gravity alone
    const Vec3 up = rotate(q_, accel * (1 / size));
    // Turning around a horizontal axis is what keeps the correction out of the yaw.
    Vec3 axis{-up.z, 0, up.x};
    const float sine = length(axis);
    if (sine < 1e-6f) axis = {0, 0, 1};
    const float angle = std::atan2(sine, up.y);
    const float per_second = age_ < 1 ? 5.0f : 0.5f;
    const float share = ready_ ? std::min(per_second * trust * seconds, 1.0f) : 1.0f;
    q_ = normalized(from_axis_angle(axis, angle * share) * q_);
    ready_ = true;
}

void Fusion::learn_bias(Vec3 accel, Vec3 gyro, float seconds) {
    if (still_samples_ == 0) {
        gyro_min_ = gyro_max_ = gyro;
        accel_min_ = accel_max_ = accel;
        gyro_sum_ = {};
        still_seconds_ = 0;
    }
    gyro_min_ = min3(gyro_min_, gyro);
    gyro_max_ = max3(gyro_max_, gyro);
    accel_min_ = min3(accel_min_, accel);
    accel_max_ = max3(accel_max_, accel);
    gyro_sum_ = gyro_sum_ + gyro;
    still_seconds_ += seconds;
    ++still_samples_;
    if (!all_below(gyro_max_ - gyro_min_, kStillGyroRange) || !all_below(accel_max_ - accel_min_, kStillAccelRange)) {
        still_samples_ = 0;
        return;
    }
    if (still_seconds_ < 1) return;
    const Vec3 mean = gyro_sum_ * (1.0f / static_cast<float>(still_samples_));
    if (length(mean) < kMaxBias) bias_ = bias_ + (mean - bias_) * 0.7f;
    still_samples_ = 0;
}

}  // namespace ocl::joycon
