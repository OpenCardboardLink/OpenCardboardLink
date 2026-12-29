#include "ocl/math.h"
#include "ocl/test.h"

using namespace ocl;

TEST(rotates_forward_to_left_for_positive_yaw) {
    const Vec3 f = rotate(from_yaw(kPi / 2), {0, 0, -1});
    CHECK_NEAR(f.x, -1, 1e-5);
    CHECK_NEAR(f.z, 0, 1e-5);
    CHECK_NEAR(yaw_of(from_yaw(0.7f)), 0.7, 1e-5);
}

TEST(product_applies_right_side_first) {
    const Quat pitch = from_axis_angle({1, 0, 0}, 0.4f), yaw = from_yaw(1.1f);
    const Vec3 v{0.3f, -2, 5};
    const Vec3 a = rotate(yaw * pitch, v), b = rotate(yaw, rotate(pitch, v));
    CHECK_NEAR(length(a - b), 0, 1e-5);
}

TEST(normalizing_garbage_gives_identity) {
    CHECK_NEAR(normalized({NAN, 0, 0, 1}).w, 1, 0);
    CHECK_NEAR(normalized({0, 0, 0, 0}).w, 1, 0);
}

TEST(integrates_angular_velocity) {
    CHECK_NEAR(yaw_of(from_angular_velocity({0, 2, 0}, 0.25f)), 0.5, 1e-5);
}

TEST_MAIN()
