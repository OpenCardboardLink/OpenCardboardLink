#include "convert.h"

#include <algorithm>
#include <cmath>

namespace ocl::driver {
namespace {

vr::HmdQuaternion_t to_vr(Quat q) { return {q.w, q.x, q.y, q.z}; }

bool valid(const ipc::EyeFov& f) {
    for (const float side : {f.left, f.right, f.top, f.bottom}) {
        if (!std::isfinite(side) || std::fabs(side) > 10) return false;
    }
    return f.left + f.right > 0.1f && f.top + f.bottom > 0.1f;
}

}  // namespace

bool valid(const ipc::HmdConfig& c) {
    return c.eye_width >= 16 && c.eye_width <= ipc::kMaxFrameSide / 2 && c.eye_height >= 16 &&
           c.eye_height <= ipc::kMaxFrameSide && c.refresh_hz >= 10 && c.refresh_hz <= 360 && c.ipd_m >= 0 &&
           c.ipd_m <= 0.2f && valid(c.fov[0]) && valid(c.fov[1]);
}

vr::HmdRect2_t projection(const ipc::EyeFov& fov) { return {{{-fov.left, -fov.bottom}}, {{fov.right, fov.top}}}; }

vr::HmdMatrix34_t eye_to_head(int eye, float ipd_m) {
    vr::HmdMatrix34_t m{};
    m.m[0][0] = m.m[1][1] = m.m[2][2] = 1;
    m.m[0][3] = (eye == vr::Eye_Left ? -0.5f : 0.5f) * ipd_m;
    return m;
}

Quat orientation_of(const vr::HmdMatrix34_t& matrix) {
    const auto& m = matrix.m;
    // Starts from the largest component, which keeps the divisions stable.
    const float trace = m[0][0] + m[1][1] + m[2][2];
    Quat q;
    if (trace > 0) {
        q = {m[2][1] - m[1][2], m[0][2] - m[2][0], m[1][0] - m[0][1], 1 + trace};
    } else if (m[0][0] > m[1][1] && m[0][0] > m[2][2]) {
        q = {1 + m[0][0] - m[1][1] - m[2][2], m[0][1] + m[1][0], m[0][2] + m[2][0], m[2][1] - m[1][2]};
    } else if (m[1][1] > m[2][2]) {
        q = {m[0][1] + m[1][0], 1 + m[1][1] - m[0][0] - m[2][2], m[1][2] + m[2][1], m[0][2] - m[2][0]};
    } else {
        q = {m[0][2] + m[2][0], m[1][2] + m[2][1], 1 + m[2][2] - m[0][0] - m[1][1], m[1][0] - m[0][1]};
    }
    return normalized(q);
}

vr::DriverPose_t lost_pose(bool connected) {
    vr::DriverPose_t p{};
    p.qWorldFromDriverRotation = p.qDriverFromHeadRotation = p.qRotation = {1, 0, 0, 0};
    p.deviceIsConnected = connected;
    p.poseIsValid = false;
    p.result = vr::TrackingResult_Running_OutOfRange;
    return p;
}

vr::DriverPose_t tracked_pose(const Pose& pose, Vec3 w, uint64_t sample_time_ns, uint64_t now) {
    vr::DriverPose_t p = lost_pose(true);
    const Vec3 at = finite(pose.position) ? pose.position : Vec3{};
    if (!finite(w)) w = {};
    // SteamVR predicts from here with the velocity. A sample older than 0.1 s is beyond what it extrapolates.
    p.poseTimeOffset = std::clamp(static_cast<double>(static_cast<int64_t>(sample_time_ns - now)) * 1e-9, -0.1, 0.05);
    p.qRotation = to_vr(normalized(pose.orientation));
    p.vecPosition[0] = at.x, p.vecPosition[1] = at.y, p.vecPosition[2] = at.z;
    // OpenVR's driver documentation: "in driver world space", which is what w is in.
    p.vecAngularVelocity[0] = w.x, p.vecAngularVelocity[1] = w.y, p.vecAngularVelocity[2] = w.z;
    p.poseIsValid = true;
    p.result = vr::TrackingResult_Running_OK;
    return p;
}

vr::DriverPose_t pose_of(const HeadState& head, uint64_t now) {
    return head.tracked ? tracked_pose(head.pose, head.angular_velocity, head.sample_time_ns, now) : lost_pose(true);
}

vr::DriverPose_t pose_of(const HandState& hand, uint64_t now) {
    return hand.connected && hand.tracked ? tracked_pose(hand.pose, hand.angular_velocity, hand.sample_time_ns, now)
                                          : lost_pose(hand.connected);
}

bool to_haptic(const vr::VREvent_HapticVibration_t& event, Hand hand, Haptic& out) {
    // Written so that NaN is refused too.
    if (!(event.fFrequency > 0) || !(event.fAmplitude > 0) || std::isnan(event.fDurationSeconds)) return false;
    out.hand = hand;
    out.duration_s = std::clamp(event.fDurationSeconds, 0.0f, 10.0f);
    out.frequency_hz = std::clamp(event.fFrequency, 1e6f / 65535, 1e6f / 300);
    out.amplitude = std::min(event.fAmplitude, 1.0f);
    return true;
}

}  // namespace ocl::driver
