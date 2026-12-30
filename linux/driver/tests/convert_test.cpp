#include "convert.h"

#include <limits>

#include "frames.h"
#include "layer.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::driver;

TEST(projection_uses_openvrs_vertical_order) {
    const auto r = projection({1.1f, 0.9f, 0.8f, 1.2f});  // left, right, top, bottom
    CHECK_NEAR(r.vTopLeft.v[0], -1.1, 1e-6);
    CHECK_NEAR(r.vBottomRight.v[0], 0.9, 1e-6);
    CHECK_NEAR(r.vTopLeft.v[1], -1.2, 1e-6);  // OpenVR's "top" is the lower edge
    CHECK_NEAR(r.vBottomRight.v[1], 0.8, 1e-6);
}

TEST(orientation_survives_the_matrix) {
    for (const Vec3 axis : {Vec3{1, 0, 0}, Vec3{0, 1, 0}, Vec3{0, 0, 1}, Vec3{1, -2, 0.5f}}) {
        for (const float angle : {0.0f, 0.3f, 1.7f, 3.1f, -2.9f}) {
            const Quat q = from_axis_angle(axis, angle);
            vr::HmdMatrix34_t m{};
            const Vec3 columns[3] = {rotate(q, {1, 0, 0}), rotate(q, {0, 1, 0}), rotate(q, {0, 0, 1})};
            for (int c = 0; c < 3; ++c) {
                m.m[0][c] = columns[c].x;
                m.m[1][c] = columns[c].y;
                m.m[2][c] = columns[c].z;
            }
            const Quat back = orientation_of(m);
            const float same = back.x * q.x + back.y * q.y + back.z * q.z + back.w * q.w;
            CHECK_NEAR(std::fabs(same), 1, 1e-5);
        }
    }
    vr::HmdMatrix34_t broken{};
    broken.m[0][0] = std::numeric_limits<float>::quiet_NaN();
    CHECK(orientation_of(broken).w == 1);
}

TEST(pose_carries_age_and_velocity) {
    HandState hand;
    hand.connected = hand.tracked = true;
    hand.pose.position = {1, 2, 3};
    hand.angular_velocity = {0.1f, 0.2f, 0.3f};
    hand.sample_time_ns = 1'000'000'000;
    auto p = pose_of(hand, 1'004'000'000);
    CHECK(p.poseIsValid && p.deviceIsConnected && p.result == vr::TrackingResult_Running_OK);
    CHECK_NEAR(p.poseTimeOffset, -0.004, 1e-9);
    CHECK_NEAR(p.vecPosition[2], 3, 1e-6);
    CHECK_NEAR(p.vecAngularVelocity[1], 0.2, 1e-6);
    CHECK(p.qWorldFromDriverRotation.w == 1 && p.qDriverFromHeadRotation.w == 1);
    CHECK_NEAR(pose_of(hand, 9'000'000'000).poseTimeOffset, -0.1, 1e-9);
    hand.tracked = false;
    p = pose_of(hand, 1'004'000'000);
    CHECK(!p.poseIsValid && p.deviceIsConnected);
    hand.connected = false;
    CHECK(!pose_of(hand, 1'004'000'000).deviceIsConnected);
}

TEST(nonsense_configurations_are_refused) {
    ipc::HmdConfig good;
    good.eye_width = 1280;
    good.eye_height = 1440;
    CHECK(valid(good));
    auto c = good;
    c.eye_width = 0;
    CHECK(!valid(c));
    c = good;
    c.eye_width = 5000;  // both eyes would not fit into kMaxFrameSide
    CHECK(!valid(c));
    c = good;
    c.refresh_hz = std::numeric_limits<float>::quiet_NaN();
    CHECK(!valid(c));
    c = good;
    c.fov[1].left = -1;  // no width left
    CHECK(!valid(c));
    c = good;
    c.ipd_m = 63;
    CHECK(!valid(c));
}

TEST(haptics_stay_within_limits) {
    Haptic h;
    CHECK(!to_haptic({0, 0, 1, 0, 1}, Hand::Left, h));
    CHECK(!to_haptic({0, 0, 1, 100, 0}, Hand::Left, h));
    CHECK(!to_haptic({0, 0, 1, std::numeric_limits<float>::quiet_NaN(), 1}, Hand::Left, h));
    CHECK(to_haptic({0, 0, 99, 1e9f, 7}, Hand::Right, h));
    CHECK(h.hand == Hand::Right && h.duration_s == 10 && h.amplitude == 1);
    CHECK_NEAR(h.frequency_hz, 3333.3, 0.1);
}

TEST(texture_bounds) {
    CHECK(valid(vr::VRTextureBounds_t{0, 1, 1, 0}));
    CHECK(!valid(vr::VRTextureBounds_t{0, 0, 0, 1}));
    CHECK(!valid(vr::VRTextureBounds_t{-0.1f, 0, 1, 1}));
    CHECK(!valid(vr::VRTextureBounds_t{0, 0, std::numeric_limits<float>::quiet_NaN(), 1}));

    const auto push = layer_push({0.5f, 1, 1, 0}, 200, 400, 100, 100, true);
    CHECK_NEAR(push.inner[0], 0.5025, 1e-6);  // half a texel away from the other eye
    CHECK_NEAR(push.inner[2], 0.9975, 1e-6);
    CHECK_NEAR(push.inner[1], 0.00125, 1e-6);     // sorted, though the image is mirrored
    CHECK_NEAR(push.spread[0], 0, 1e-9);          // one texel per pixel
    CHECK_NEAR(push.spread[1], 1.0 / 400, 1e-9);  // four texels per pixel
}

#ifdef _WIN32
TEST(formats) {
    CHECK(d3d11_format(29).view == DXGI_FORMAT_R8G8B8A8_UNORM_SRGB && !d3d11_format(29).gamma);
    CHECK(d3d11_format(28).view == DXGI_FORMAT_R8G8B8A8_UNORM && d3d11_format(28).gamma);
    CHECK(d3d11_format(27).view == DXGI_FORMAT_R8G8B8A8_UNORM_SRGB && !d3d11_format(27).gamma);
    CHECK(d3d11_format(10).view == DXGI_FORMAT_R16G16B16A16_FLOAT && !d3d11_format(10).gamma);
    CHECK(d3d11_format(40).depth && d3d11_format(45).depth && !d3d11_format(87).depth);
}
#else
TEST(both_ways_to_number_formats) {
    CHECK(swap_format(29) == VK_FORMAT_R8G8B8A8_SRGB);
    CHECK(swap_format(VK_FORMAT_R8G8B8A8_SRGB) == VK_FORMAT_R8G8B8A8_SRGB);
    CHECK(view_format(VK_FORMAT_B8G8R8A8_UNORM) == VK_FORMAT_B8G8R8A8_SRGB);
    CHECK(view_format(VK_FORMAT_R16G16B16A16_SFLOAT) == VK_FORMAT_R16G16B16A16_SFLOAT);
}
#endif

TEST_MAIN()
