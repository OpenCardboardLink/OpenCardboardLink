#include "controller.h"

#include <algorithm>
#include <cmath>

#include "convert.h"
#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::driver {
namespace {

struct ButtonPath {
    uint32_t bit;
    const char* path;
};
constexpr ButtonPath kButtonPaths[] = {
    {button::kA, "/input/a/click"},
    {button::kB, "/input/b/click"},
    {button::kSystem, "/input/system/click"},
    {button::kMenu, "/input/application_menu/click"},
    {button::kStick, "/input/joystick/click"},
    {button::kTrigger, "/input/trigger/click"},
    {button::kGrip, "/input/grip/click"},
};
constexpr const char* kScalarPaths[] = {"/input/joystick/x", "/input/joystick/y", "/input/trigger/value",
                                        "/input/grip/value"};

float in_range(float value, float least) { return std::isfinite(value) ? std::clamp(value, least, 1.0f) : 0.0f; }

}  // namespace

const char* Controller::serial() const {
    return hand_ == Hand::Left ? "opencardboardlink_left" : "opencardboardlink_right";
}

vr::EVRInitError Controller::Activate(uint32_t id) {
    const bool left = hand_ == Hand::Left;
    auto* p = vr::VRProperties();
    properties_ = p->TrackedDeviceToPropertyContainer(id);
    const auto c = properties_;
    p->SetStringProperty(c, vr::Prop_TrackingSystemName_String, "opencardboardlink");
    p->SetStringProperty(c, vr::Prop_ManufacturerName_String, "OpenCardboardLink");
    p->SetStringProperty(c, vr::Prop_ModelNumber_String,
                         left ? "OpenCardboardLink left controller" : "OpenCardboardLink right controller");
    // Comes with SteamVR, and its -z axis points forward like ours.
    p->SetStringProperty(c, vr::Prop_RenderModelName_String, "vr_controller_vive_1_5");
    p->SetStringProperty(c, vr::Prop_ControllerType_String, "opencardboardlink_controller");
    p->SetStringProperty(c, vr::Prop_InputProfilePath_String,
                         "{opencardboardlink}/input/opencardboardlink_controller_profile.json");
    p->SetInt32Property(c, vr::Prop_ControllerRoleHint_Int32,
                        left ? vr::TrackedControllerRole_LeftHand : vr::TrackedControllerRole_RightHand);
    p->SetBoolProperty(c, vr::Prop_DeviceIsWireless_Bool, true);
    p->SetBoolProperty(c, vr::Prop_DeviceProvidesBatteryStatus_Bool, false);  // until a level is known

    auto* input = vr::VRDriverInput();
    static_assert(std::size(kButtonPaths) == kButtons && std::size(kScalarPaths) == kScalars);
    bool ok = true;
    for (int i = 0; i < kButtons; ++i) {
        ok &= input->CreateBooleanComponent(c, kButtonPaths[i].path, &buttons_[i]) == vr::VRInputError_None;
    }
    for (int i = 0; i < kScalars; ++i) {
        const auto units = i <= kStickY ? vr::VRScalarUnits_NormalizedTwoSided : vr::VRScalarUnits_NormalizedOneSided;
        ok &= input->CreateScalarComponent(c, kScalarPaths[i], &scalars_[i], vr::VRScalarType_Absolute, units) ==
              vr::VRInputError_None;
    }
    ok &= input->CreateHapticComponent(c, "/output/haptic", &haptic_) == vr::VRInputError_None;
    // The hand's -z axis is already where it points, so the tip has no offset.
    vr::VRInputComponentHandle_t tip = vr::k_ulInvalidInputComponentHandle;
    vr::HmdMatrix34_t identity{};
    identity.m[0][0] = identity.m[1][1] = identity.m[2][2] = 1;
    ok &= input->CreatePoseComponent(c, "/pose/tip", &tip) == vr::VRInputError_None &&
          input->UpdatePoseComponent(tip, &identity, 0) == vr::VRInputError_None;
    if (!ok) log("SteamVR refused some inputs of the %s controller", left ? "left" : "right");

    id_ = id;
    return vr::VRInitError_None;
}

void Controller::update(const HandState& given) {
    {
        std::lock_guard lock(mutex_);
        state_ = given;
    }
    const uint32_t id = id_;
    if (id == vr::k_unTrackedDeviceIndexInvalid) return;
    // A controller that is gone holds no buttons.
    const HandState state = given.connected ? given : HandState{};
    const uint64_t now = now_ns();
    vr::VRServerDriverHost()->TrackedDevicePoseUpdated(id, pose_of(state, now), sizeof(vr::DriverPose_t));

    const double age =
        std::clamp(static_cast<double>(static_cast<int64_t>(state.sample_time_ns - now)) * 1e-9, -0.1, 0.0);
    auto* input = vr::VRDriverInput();
    const uint32_t changed = state.buttons ^ sent_buttons_;
    for (int i = 0; i < kButtons; ++i) {
        const uint32_t bit = kButtonPaths[i].bit;
        if (changed & bit) input->UpdateBooleanComponent(buttons_[i], (state.buttons & bit) != 0, age);
    }
    sent_buttons_ = state.buttons;

    const std::array<float, kScalars> scalars{in_range(state.stick_x, -1), in_range(state.stick_y, -1),
                                              in_range(state.trigger, 0), in_range(state.grip, 0)};
    for (int i = 0; i < kScalars; ++i) {
        if (scalars[i] != sent_scalars_[i]) input->UpdateScalarComponent(scalars_[i], scalars[i], age);
    }
    sent_scalars_ = scalars;

    auto* p = vr::VRProperties();
    if (state.connected && state.battery >= 0) {
        const int percent = static_cast<int>(std::lround(in_range(state.battery, 0) * 100));
        if (sent_battery_ < 0) p->SetBoolProperty(properties_, vr::Prop_DeviceProvidesBatteryStatus_Bool, true);
        if (percent != sent_battery_) {
            p->SetFloatProperty(properties_, vr::Prop_DeviceBatteryPercentage_Float, static_cast<float>(percent) / 100);
        }
        sent_battery_ = percent;
    }
    if (state.connected && state.charging != sent_charging_) {
        p->SetBoolProperty(properties_, vr::Prop_DeviceIsCharging_Bool, state.charging);
        sent_charging_ = state.charging;
    }
}

void Controller::DebugRequest(const char*, char* response, uint32_t size) {
    if (size > 0) response[0] = 0;
}

vr::DriverPose_t Controller::GetPose() {
    std::lock_guard lock(mutex_);
    return pose_of(state_, now_ns());
}

}  // namespace ocl::driver
