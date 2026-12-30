#pragma once

#include <openvr_driver.h>

#include <cstdint>

#include "ocl/hand.h"
#include "ocl/ipc.h"

/** Pure conversions between this project's types and OpenVR's. */
namespace ocl::driver {

/** Refuses values that would break SteamVR. */
bool valid(const ipc::HmdConfig& config);

/** The edges of one eye's view in GetProjectionRaw's order: "top" is the lower edge, "bottom" the upper one. */
vr::HmdRect2_t projection(const ipc::EyeFov& fov);

vr::HmdMatrix34_t eye_to_head(int eye, float ipd_m);

/** Rotation part only. Identity if the matrix holds none. */
Quat orientation_of(const vr::HmdMatrix34_t& matrix);

/** A pose that is not known: the device stays, but nothing should be drawn at its last place. */
vr::DriverPose_t lost_pose(bool connected);

vr::DriverPose_t tracked_pose(const Pose& pose, Vec3 angular_velocity, uint64_t sample_time_ns, uint64_t now_ns);

vr::DriverPose_t pose_of(const HeadState& head, uint64_t now_ns);
vr::DriverPose_t pose_of(const HandState& hand, uint64_t now_ns);

/** What an application asked for, within the limits OpenVR documents. False if nothing should vibrate. */
bool to_haptic(const vr::VREvent_HapticVibration_t& event, Hand hand, Haptic& out);

}  // namespace ocl::driver
