#include "fusion.h"

#include <cmath>
#include <random>

#include "ocl/test.h"

using namespace ocl;
using namespace ocl::joycon;

namespace {

constexpr float kDegree = kPi / 180;
constexpr float kDt = 0.005f;

/** A device that really turns, seen through its sensors. */
struct Truth {
    Quat q;
    Vec3 bias;
    Vec3 accel() const { return rotate(conjugate(q), {0, 1, 0}); }
    void run(Fusion& f, Vec3 rate, float seconds) {
        for (int i = 0; i < static_cast<int>(std::lround(seconds / kDt)); ++i) {
            q = normalized(q * from_angular_velocity(rate, kDt));
            f.update(accel(), rate + bias, kDt);
        }
    }
};

float angle_between(Quat a, Quat b) {
    const Quat d = conjugate(a) * b;
    return 2 * std::atan2(length({d.x, d.y, d.z}), std::fabs(d.w));
}

float tilt_error(const Fusion& f, const Truth& t) {
    const Vec3 up = rotate(f.orientation(), t.accel());
    return std::atan2(std::hypot(up.x, up.z), up.y);
}

}  // namespace

TEST(starts_from_gravity) {
    for (const Vec3 axis : {Vec3{1, 0, 0}, Vec3{0, 0, 1}, Vec3{1, 0, 1}}) {
        for (int degrees = -180; degrees <= 180; degrees += 45) {
            Truth t{from_axis_angle(axis, static_cast<float>(degrees) * kDegree), {}};
            Fusion f;
            CHECK(!f.ready());
            f.update(t.accel(), {}, kDt);
            CHECK(f.ready());
            CHECK_NEAR(tilt_error(f, t), 0, 1e-3);
        }
    }
}

TEST(does_not_start_while_shaken) {
    Fusion f;
    for (int i = 0; i < 100; ++i) f.update({0, 3, 0}, {}, kDt);
    CHECK(!f.ready());
}

TEST(follows_each_turn) {
    for (const Vec3 axis : {Vec3{1, 0, 0}, Vec3{0, 1, 0}, Vec3{0, 0, 1}, Vec3{-1, 1, 1}}) {
        Truth t;
        Fusion f;
        t.run(f, {}, 0.1f);
        t.run(f, axis * (90 * kDegree), 1);
        CHECK_NEAR(angle_between(f.orientation(), t.q), 0, 0.02);
        // The rate settles on what is measured.
        CHECK_NEAR(length(f.rate() - axis * (90 * kDegree)), 0, 0.02);
    }
}

TEST(turn_directions) {
    // Positive x lifts the front, positive y turns it left, positive z lowers the left side.
    Truth t;
    Fusion f;
    t.run(f, {}, 0.1f);
    t.run(f, {30 * kDegree, 0, 0}, 1);
    CHECK_NEAR(rotate(f.orientation(), {0, 0, -1}).y, 0.5, 0.02);
    Truth u;
    Fusion g;
    u.run(g, {}, 0.1f);
    u.run(g, {0, 30 * kDegree, 0}, 1);
    CHECK_NEAR(yaw_of(g.orientation()), 30 * kDegree, 0.02);
    Truth v;
    Fusion h;
    v.run(h, {}, 0.1f);
    v.run(h, {0, 0, 30 * kDegree}, 1);
    CHECK_NEAR(rotate(h.orientation(), {-1, 0, 0}).y, -0.5, 0.02);
}

TEST(tilt_correction_converges_without_changing_yaw) {
    Fusion f;
    Truth t{from_yaw(1), {}};
    t.run(f, {}, 2);
    const float yaw = yaw_of(f.orientation());
    // The device is now pitched by 20 degrees, but the gyroscope never told.
    t.q = t.q * from_axis_angle({1, 0, 0}, 20 * kDegree);
    const float before = tilt_error(f, t);
    CHECK_NEAR(before, 20 * kDegree, 1e-2);
    t.run(f, {}, 1);
    CHECK(tilt_error(f, t) < before * 0.7f);
    t.run(f, {}, 14);
    CHECK_NEAR(tilt_error(f, t), 0, 0.2 * kDegree);
    CHECK_NEAR(yaw_of(f.orientation()), yaw, 0.1 * kDegree);
}

TEST(acceleration_is_not_gravity) {
    Truth t;
    Fusion f;
    t.run(f, {}, 2);
    for (int i = 0; i < 400; ++i) f.update({1.5f, 1, 0}, {}, kDt);
    CHECK_NEAR(tilt_error(f, t), 0, 1e-3);
}

TEST(learns_bias_while_still) {
    std::mt19937 random(1);
    std::normal_distribution<float> noise(0, 0.1f * kDegree), shake(0, 0.003f);
    const Vec3 bias{1.5f * kDegree, -2 * kDegree, 1 * kDegree};
    Fusion f;
    const auto lie = [&](float seconds) {
        for (int i = 0; i < static_cast<int>(seconds / kDt); ++i) {
            f.update({shake(random), 1 + shake(random), shake(random)},
                     bias + Vec3{noise(random), noise(random), noise(random)}, kDt);
        }
    };
    lie(6);
    CHECK_NEAR(length(f.bias() - bias), 0, 0.05 * kDegree);
    const float yaw = yaw_of(f.orientation());
    lie(30);
    CHECK_NEAR(yaw_of(f.orientation()), yaw, 1 * kDegree);
}

TEST(turning_is_not_bias) {
    Truth t;
    Fusion f;
    t.run(f, {}, 1.2f);
    t.run(f, {0, 20 * kDegree, 0}, 5);
    CHECK_NEAR(length(f.bias()), 0, 1e-6);
    CHECK_NEAR(angle_between(f.orientation(), t.q), 0, 0.01);
    // A hand that turns slowly also trembles.
    for (int i = 0; i < 1000; ++i) {
        const float tremble = 2.5f * kDegree * std::sin(static_cast<float>(i) * kDt * 2 * kPi * 8);
        f.update({0, 1, 0}, {tremble, 4 * kDegree, 0}, kDt);
    }
    CHECK_NEAR(length(f.bias()), 0, 1e-6);
}

TEST(nonsense_spreads_no_nan) {
    Fusion f;
    f.update({0, 1, 0}, {}, kDt);
    const Quat before = f.orientation();
    f.update({NAN, 1, 0}, {}, kDt);
    f.update({0, 1, 0}, {0, INFINITY, 0}, kDt);
    f.update({0, 1, 0}, {0, 1, 0}, NAN);
    f.update({0, 1, 0}, {0, 1, 0}, -1);
    f.bridge({NAN, 0, 0}, 0.02f);
    f.bridge({1, 0, 0}, NAN);
    CHECK_NEAR(angle_between(before, f.orientation()), 0, 1e-6);
    f.update({0, 0, 0}, {}, kDt);
    f.update({0, -1, 0}, {}, kDt);
    std::mt19937 random(2);
    std::uniform_real_distribution<float> any(-40, 40);
    for (int i = 0; i < 20000; ++i) {
        f.update({any(random) / 5, any(random) / 5, any(random) / 5}, {any(random), any(random), any(random)}, kDt);
        CHECK_NEAR(norm(f.orientation()), 1, 1e-4);
        CHECK(finite(f.bias()) && finite(f.rate()));
    }
}

namespace {
constexpr uint64_t kMs = 1'000'000;
constexpr uint64_t kPeriod = 15 * kMs;
}  // namespace

TEST(clock_ignores_bursts) {
    ReportClock clock;
    double total = 0;
    uint64_t shown = 0;
    for (int i = 0; i < 600; ++i) {
        // Every ten reports, four are held back and arrive together.
        const int held = i % 10 >= 6 ? 9 - i % 10 : 0;
        const uint64_t arrival = 1000 * kMs + static_cast<uint64_t>(i + held) * kPeriod;
        const auto step = clock.on_report(static_cast<uint8_t>(i * 3), arrival);
        CHECK(!step.gap);
        CHECK_NEAR(step.sample_seconds, 0.005, 1e-6);
        total += step.lost_seconds;
        CHECK(step.time_ns <= arrival && step.time_ns >= shown);
        shown = step.time_ns;
        if (i > 50 && i % 10 < 6) CHECK_NEAR(static_cast<double>(arrival - step.time_ns) * 1e-6, 0, 3);
    }
    CHECK_NEAR(total, 0, 0);
}

TEST(clock_counts_lost_reports) {
    for (const int ticks : {1, 3, 15}) {
        ReportClock clock;
        double lost = 0;
        int missing = 0;
        for (int i = 0; i < 1000; ++i) {
            if (i > 100 && (i % 50 == 7 || i % 50 == 8)) {
                ++missing;
                continue;
            }
            const uint64_t jitter = static_cast<uint64_t>(i * 7919 % 4) * kMs;
            lost += clock.on_report(static_cast<uint8_t>(i * ticks), 1000 * kMs + static_cast<uint64_t>(i) * kPeriod + jitter)
                        .lost_seconds;
        }
        CHECK(missing == 36);
        CHECK_NEAR(lost, missing * 0.015, 1e-6);
    }
}

TEST(clock_does_not_trust_the_timer_byte) {
    ReportClock clock;
    std::mt19937 random(3);
    double claimed = 0;
    for (int i = 0; i < 2000; ++i) {
        const auto step = clock.on_report(static_cast<uint8_t>(random()), 1000 * kMs + static_cast<uint64_t>(i) * kPeriod);
        claimed += step.lost_seconds;
    }
    CHECK_NEAR(claimed, 0, 0.1);  // of 30 seconds
}

TEST(clock_after_a_break) {
    ReportClock clock;
    clock.on_report(0, 1000 * kMs);
    clock.on_report(3, 1015 * kMs);
    const auto step = clock.on_report(9, 3000 * kMs);
    CHECK(step.gap);
    CHECK_NEAR(step.lost_seconds, 0, 0);
    CHECK(step.time_ns == 3000 * kMs);
}

TEST(clock_adopts_another_rate) {
    ReportClock clock;
    ReportClock::Step step;
    for (int i = 0; i < 700; ++i) {
        step = clock.on_report(static_cast<uint8_t>(i * 2), 1000 * kMs + static_cast<uint64_t>(i) * 11 * kMs);
    }
    CHECK_NEAR(step.sample_seconds, 0.011 / 3, 1e-5);
}

TEST(lost_reports_do_not_lose_the_turn) {
    const Vec3 rate{0, 90 * kDegree, 0};
    Fusion f;
    ReportClock clock;
    f.update({0, 1, 0}, {}, kDt);
    int first = -1, last = 0;
    float start = 0;
    for (int i = 0; i < 300; ++i) {
        if (i > 100 && i % 10 == 5) continue;
        const auto step = clock.on_report(static_cast<uint8_t>(i * 3), 1000 * kMs + static_cast<uint64_t>(i) * kPeriod);
        f.bridge(rate, step.lost_seconds);
        for (int k = 0; k < 3; ++k) f.update({0, 1, 0}, rate, step.sample_seconds);
        if (first < 0) first = i, start = yaw_of(f.orientation());
        last = i;
    }
    const float expected = start + static_cast<float>(last - first) * 0.015f * rate.y;
    CHECK_NEAR(std::remainder(yaw_of(f.orientation()) - expected, 2 * kPi), 0, 0.02);
}

TEST_MAIN()
