#include "arms.h"

#include <cmath>
#include <random>

#include "ocl/test.h"

using namespace ocl;
using namespace ocl::joycon;

namespace {

constexpr float kDt = 0.01f;
constexpr float kDegree = kPi / 180;

struct Setup {
    JoyConSettings settings;
    Arms arms{settings};
    std::array<Controls, 2> controls;
    Pose head{{}, {0, 1.6f, 0}};
    std::array<int, 2> recentered{};

    Setup() { run(0.01f); }
    void run(float seconds) {
        for (int i = 0; i < static_cast<int>(std::lround(seconds / kDt)); ++i) {
            const auto r = arms.step(controls, head, kDt);
            for (size_t k = 0; k < 2; ++k) recentered[k] += r[k];
        }
    }
    Vec3 hand(Hand h, Quat q = {}) const { return arms.hand_position(h, q); }
};

void check_near(Vec3 a, Vec3 b, double tolerance) {
    CHECK_NEAR(a.x, b.x, tolerance);
    CHECK_NEAR(a.y, b.y, tolerance);
    CHECK_NEAR(a.z, b.z, tolerance);
}

}  // namespace

TEST(heading_is_defined_everywhere) {
    for (int yaw = -170; yaw <= 170; yaw += 20) {
        for (int pitch = -90; pitch <= 90; pitch += 10) {
            const float y = static_cast<float>(yaw) * kDegree;
            const Quat q = from_yaw(y) * from_axis_angle({1, 0, 0}, static_cast<float>(pitch) * kDegree);
            CHECK_NEAR(std::remainder(heading(q) - y, 2 * kPi), 0, 1e-3);
        }
    }
}

TEST(hands_hang_mirrored_below_and_before_the_head) {
    const Setup s;
    const Vec3 l = s.hand(Hand::Left), r = s.hand(Hand::Right);
    CHECK_NEAR(l.x, -r.x, 1e-6);
    CHECK_NEAR(l.y, r.y, 1e-6);
    CHECK(r.x > 0.1f && r.y < 1.3f && r.y > 0.8f && r.z < -0.2f);
}

TEST(turning_the_joycon_moves_the_hand) {
    const Setup s;
    const Vec3 rest = s.hand(Hand::Right);
    CHECK(s.hand(Hand::Right, from_axis_angle({1, 0, 0}, 1)).y > rest.y + 0.15f);
    CHECK(s.hand(Hand::Right, from_yaw(1)).x < rest.x - 0.15f);
    check_near(s.hand(Hand::Right, from_axis_angle({0, 0, 1}, 1)), rest, 1e-5);  // roll only turns the wrist
    CHECK(finite(s.hand(Hand::Right, from_yaw(kPi))));

    JoyConSettings plain;
    plain.arm_model = false;
    Arms arms(plain);
    arms.step({}, s.head, kDt);
    check_near(arms.hand_position(Hand::Right, from_axis_angle({1, 0, 0}, 1)), rest, 1e-5);
}

TEST(body_follows_the_head_smoothly) {
    Setup s;
    const Vec3 rest = s.hand(Hand::Right, s.head.orientation);
    s.head.orientation = from_yaw(kPi / 2);
    s.run(0.01f);
    CHECK(length(s.hand(Hand::Right) - rest) < 0.05f);
    s.run(5);
    const Vec3 local = rotate(from_yaw(-kPi / 2), s.hand(Hand::Right, s.head.orientation) - s.head.position);
    check_near(local, rest - s.head.position, 1e-3);
    // The short way round, across 180 degrees.
    s.head.orientation = from_yaw(170 * kDegree);
    s.run(5);
    s.head.orientation = from_yaw(-170 * kDegree);
    for (int i = 0; i < 100; ++i) {
        s.run(kDt);
        CHECK(s.hand(Hand::Right, s.head.orientation).z > 0);
    }
}

TEST(sl_moves_the_hand_level_and_hides_the_stick) {
    Setup s;
    s.head.orientation = from_yaw(kPi / 2);  // facing -x
    s.run(5);
    const Vec3 rest = s.hand(Hand::Right, s.head.orientation), left = s.hand(Hand::Left, s.head.orientation);
    s.controls[1] = {{0, 1}, true, false};
    s.run(0.2f);
    check_near(s.hand(Hand::Right, s.head.orientation), rest + Vec3{-0.12f, 0, 0}, 5e-3);
    check_near(s.hand(Hand::Left, s.head.orientation), left, 1e-4);
    CHECK(s.arms.stick(Hand::Right).y == 0);
    s.controls[1].stick = {0.5f, 0};  // right is now -z
    s.run(0.2f);
    check_near(s.hand(Hand::Right, s.head.orientation), rest + Vec3{-0.12f, 0, -0.06f}, 5e-3);
    s.controls[1] = {};
    s.run(1);
    check_near(s.hand(Hand::Right, s.head.orientation), rest + Vec3{-0.12f, 0, -0.06f}, 5e-3);
    check_near(s.arms.body_offset(), {}, 0);
}

TEST(sr_moves_the_hand_up_and_sideways) {
    Setup s;
    const Vec3 rest = s.hand(Hand::Left);
    s.controls[0] = {{0, 1}, false, true};
    s.run(0.3f);
    check_near(s.hand(Hand::Left), rest + Vec3{0, 0.18f, 0}, 5e-3);
    s.controls[0].stick = {-1, 0};
    s.run(0.1f);
    check_near(s.hand(Hand::Left), rest + Vec3{-0.06f, 0.18f, 0}, 5e-3);
}

TEST(both_sl_move_the_body) {
    Setup s;
    s.head.orientation = from_yaw(kPi / 2);
    s.run(5);
    const Vec3 left = s.hand(Hand::Left), right = s.hand(Hand::Right);
    s.controls = {Controls{{0, 1}, true, false}, Controls{{1, -1}, true, false}};
    s.run(0.5f);
    const Vec3 moved{-0.4f, -0.4f, 0};
    check_near(s.arms.body_offset(), moved, 1e-3);
    check_near(s.hand(Hand::Left), left + moved, 1e-3);
    check_near(s.hand(Hand::Right), right + moved, 1e-3);
    CHECK(s.arms.stick(Hand::Left).y == 0 && s.arms.stick(Hand::Right).y == 0);
    s.run(20);
    CHECK_NEAR(s.arms.body_offset().x, -2, 1e-5);
    CHECK_NEAR(s.arms.body_offset().y, -1.2, 1e-5);
    s.controls[1].stick = {0, 1};
    s.run(20);
    CHECK_NEAR(s.arms.body_offset().y, 0.5, 1e-5);
}

TEST(hands_stay_within_reach) {
    std::mt19937 random(4);
    std::uniform_real_distribution<float> any(-1, 1);
    Setup s;
    for (int i = 0; i < 300; ++i) {
        for (Controls& c : s.controls) {
            c = {{any(random), any(random)}, false, false};
            (any(random) > 0 ? c.sl : c.sr) = true;
        }
        s.head.orientation = normalized({any(random), any(random), any(random), any(random)});
        s.run(0.5f);
        for (const Hand h : {Hand::Left, Hand::Right}) {
            const Vec3 p = s.hand(h, normalized({any(random), any(random), any(random), any(random)}));
            CHECK(length(p - s.head.position - s.arms.body_offset()) < 1.05f);
        }
    }
    // Pushed against the limit, the hand comes back at once.
    Setup t;
    t.controls[1] = {{0, 1}, true, false};
    t.run(10);
    const Vec3 far = t.hand(Hand::Right);
    t.controls[1].stick = {0, -1};
    t.run(0.1f);
    CHECK(t.hand(Hand::Right).z > far.z + 0.04f);
}

TEST(released_modifier_waits_for_the_stick) {
    Setup s;
    s.controls[1] = {{1, 0}, true, false};
    s.run(0.1f);
    s.controls[1].sl = false;
    s.run(0.1f);
    CHECK(s.arms.stick(Hand::Right).x == 0);
    s.controls[1].stick = {};
    s.run(kDt);
    s.controls[1].stick = {1, 0};
    s.run(kDt);
    CHECK_NEAR(s.arms.stick(Hand::Right).x, 1, 0);
    // The other hand keeps still when only one of two SL is let go while walking.
    Setup t;
    t.controls = {Controls{{0, 1}, true, false}, Controls{{}, true, false}};
    t.run(0.1f);
    t.controls[1].sl = false;
    const Vec3 before = t.hand(Hand::Left);
    t.run(0.3f);
    check_near(t.hand(Hand::Left), before, 1e-6);
}

TEST(sl_and_sr_recenter) {
    Setup s;
    const Vec3 rest = s.hand(Hand::Right);
    s.controls = {Controls{{0, 1}, true, false}, Controls{{0, 1}, true, false}};
    s.run(0.3f);
    s.controls[0] = {};
    s.controls[1] = {};
    s.run(kDt);
    s.controls[1] = {{0, 1}, true, false};
    s.run(0.3f);
    const Vec3 body = s.arms.body_offset();
    CHECK(length(body) > 0.2f);
    s.controls[1] = {{}, true, true};
    s.run(0.4f);
    CHECK(s.recentered[1] == 0);
    CHECK(length(s.hand(Hand::Right) - rest - body) > 0.1f);
    s.run(2);
    CHECK(s.recentered[1] == 1 && s.recentered[0] == 0);
    check_near(s.hand(Hand::Right), rest + body, 1e-4);
    // The second one joins later: now the body goes back too.
    s.controls[0] = {{}, true, true};
    s.run(0.6f);
    CHECK(s.recentered[0] == 1);
    check_near(s.arms.body_offset(), {}, 0);
}

TEST(recenter_all_and_bad_time) {
    Setup s;
    s.controls = {Controls{{1, 1}, true, false}, Controls{{1, 1}, true, false}};
    s.run(0.5f);
    s.arms.step(s.controls, s.head, NAN);
    s.arms.step(s.controls, s.head, -5);
    CHECK(finite(s.arms.body_offset()));
    s.arms.recenter_all({from_yaw(kPi), {1, 2, 3}});
    check_near(s.arms.body_offset(), {}, 0);
    CHECK(s.hand(Hand::Right, from_yaw(kPi)).x < 1);
}

TEST_MAIN()
