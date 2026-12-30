#include "hmd.h"

#include <cmath>
#include <cstring>

#include "convert.h"
#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::driver {
namespace {

constexpr uint64_t kUniverse = 5194572;

/** Our poses count from the floor in the middle of the room, so nobody has to run SteamVR's room setup. */
constexpr const char* kRoom = R"({
  "jsonid": "chaperone_info", "version": 5, "time": "2026-01-01T00:00:00Z",
  "universes": [{
    "universeID": "5194572", "time": "2026-01-01T00:00:00Z", "play_area": [2.0, 2.0],
    "standing": {"translation": [0.0, 0.0, 0.0], "yaw": 0.0},
    "seated": {"translation": [0.0, 0.0, 0.0], "yaw": 0.0},
    "collision_bounds": [
      [[-1.0, 0.0, -1.0], [-1.0, 2.4, -1.0], [-1.0, 2.4, 1.0], [-1.0, 0.0, 1.0]],
      [[-1.0, 0.0, 1.0], [-1.0, 2.4, 1.0], [1.0, 2.4, 1.0], [1.0, 0.0, 1.0]],
      [[1.0, 0.0, 1.0], [1.0, 2.4, 1.0], [1.0, 2.4, -1.0], [1.0, 0.0, -1.0]],
      [[1.0, 0.0, -1.0], [1.0, 2.4, -1.0], [-1.0, 2.4, -1.0], [-1.0, 0.0, -1.0]]
    ]
  }]
})";

}  // namespace

Hmd::Hmd(const ipc::HmdConfig& config, DirectMode& frames, Vsync& vsync)
    : frames_(frames), vsync_(vsync), config_(config) {}

ipc::HmdConfig Hmd::config() const {
    std::lock_guard lock(mutex_);
    return config_;
}

vr::EVRInitError Hmd::Activate(uint32_t id) {
    auto* p = vr::VRProperties();
    properties_ = p->TrackedDeviceToPropertyContainer(id);
    const auto c = properties_;
    p->SetStringProperty(c, vr::Prop_TrackingSystemName_String, "opencardboardlink");
    p->SetStringProperty(c, vr::Prop_ManufacturerName_String, "OpenCardboardLink");
    p->SetStringProperty(c, vr::Prop_ModelNumber_String, "OpenCardboardLink phone");
    p->SetStringProperty(c, vr::Prop_RenderModelName_String, "generic_hmd");
    p->SetStringProperty(c, vr::Prop_ExpectedControllerType_String, "opencardboardlink_controller");
    p->SetInt32Property(c, vr::Prop_ExpectedControllerCount_Int32, 2);
    p->SetStringProperty(c, vr::Prop_DriverProvidedChaperoneJson_String, kRoom);
    p->SetUint64Property(c, vr::Prop_CurrentUniverseId_Uint64, kUniverse);
    p->SetFloatProperty(c, vr::Prop_UserHeadToEyeDepthMeters_Float, 0);
    // How long the phone takes is not known here. The phone corrects for head movement since rendering by itself.
    p->SetFloatProperty(c, vr::Prop_SecondsFromVsyncToPhotons_Float, 0);
    p->SetBoolProperty(c, vr::Prop_IsOnDesktop_Bool, false);
    p->SetBoolProperty(c, vr::Prop_HasDisplayComponent_Bool, true);
    p->SetBoolProperty(c, vr::Prop_HasDriverDirectModeComponent_Bool, true);
    p->SetBoolProperty(c, vr::Prop_DriverDirectModeSendsVsyncEvents_Bool, true);
    p->SetBoolProperty(c, vr::Prop_DeviceProvidesBatteryStatus_Bool, false);

    // Without a sensor that says "worn", SteamVR puts a headset that lies still into standby.
    p->SetBoolProperty(c, vr::Prop_ContainsProximitySensor_Bool, true);
    vr::VRInputComponentHandle_t worn = vr::k_ulInvalidInputComponentHandle;
    vr::VRDriverInput()->CreateBooleanComponent(c, "/proximity", &worn);
    vr::VRDriverInput()->UpdateBooleanComponent(worn, true, 0);

#ifdef _WIN32
    // The driver makes the textures, so SteamVR and the games have to be on its GPU.
    if (frames_.adapter() != 0) p->SetUint64Property(c, vr::Prop_GraphicsAdapterLuid_Uint64, frames_.adapter());
#else
    // The compositor's own reprojection does not work reliably with a driver that takes the frames itself.
    vr::VRSettings()->SetBool(vr::k_pch_SteamVR_Section, vr::k_pch_SteamVR_EnableLinuxVulkanAsync_Bool, false);
#endif

    id_ = id;
    announce(config());
    vsync_.start();
    HeadState head;
    {
        std::lock_guard lock(mutex_);
        head = head_;
    }
    update(head);
    return vr::VRInitError_None;
}

void Hmd::Deactivate() {
    id_ = vr::k_unTrackedDeviceIndexInvalid;
    vsync_.stop();
}

void Hmd::announce(const ipc::HmdConfig& c) {
    const uint32_t id = id_;
    vsync_.set_rate(c.refresh_hz);
    auto* p = vr::VRProperties();
    p->SetFloatProperty(properties_, vr::Prop_DisplayFrequency_Float, c.refresh_hz);
    p->SetFloatProperty(properties_, vr::Prop_UserIpdMeters_Float, c.ipd_m);
    auto* host = vr::VRServerDriverHost();
    host->SetDisplayEyeToHead(id, eye_to_head(0, c.ipd_m), eye_to_head(1, c.ipd_m));
    host->SetDisplayProjectionRaw(id, projection(c.fov[0]), projection(c.fov[1]));
    host->SetRecommendedRenderTargetSize(id, c.eye_width, c.eye_height);
}

void Hmd::configure(const ipc::HmdConfig& config) {
    {
        std::lock_guard lock(mutex_);
        if (std::memcmp(&config, &config_, sizeof config) == 0) return;
        config_ = config;
    }
    if (id_ == vr::k_unTrackedDeviceIndexInvalid) return;
    announce(config);
    refresh_corrections_ = 0;
    vr::VREvent_Data_t data{};
    data.ipd.ipdMeters = config.ipd_m;
    vr::VRServerDriverHost()->VendorSpecificEvent(id_, vr::VREvent_IpdChanged, data, 0);
    vr::VRServerDriverHost()->VendorSpecificEvent(id_, vr::VREvent_LensDistortionChanged, {}, 0);
}

void Hmd::check_refresh_rate() {
    if (id_ == vr::k_unTrackedDeviceIndexInvalid || refresh_corrections_ >= 5) return;
    const float wanted = config().refresh_hz;
    vr::ETrackedPropertyError error{};
    const float now = vr::VRProperties()->GetFloatProperty(properties_, vr::Prop_DisplayFrequency_Float, &error);
    if (error != vr::TrackedProp_Success || std::fabs(now - wanted) < 0.01f) return;
    ++refresh_corrections_;
    log("SteamVR changed the refresh rate to %.1f Hz; setting %.1f Hz again", static_cast<double>(now),
        static_cast<double>(wanted));
    vr::VRProperties()->SetFloatProperty(properties_, vr::Prop_DisplayFrequency_Float, wanted);
}

void Hmd::update(const HeadState& head) {
    {
        std::lock_guard lock(mutex_);
        head_ = head;
    }
    const uint32_t id = id_;
    if (id == vr::k_unTrackedDeviceIndexInvalid) return;
    vr::VRServerDriverHost()->TrackedDevicePoseUpdated(id, pose_of(head, now_ns()), sizeof(vr::DriverPose_t));
}

void* Hmd::GetComponent(const char* name) {
    if (std::strcmp(name, vr::IVRDisplayComponent_Version) == 0) return static_cast<vr::IVRDisplayComponent*>(this);
    if (std::strcmp(name, vr::IVRDriverDirectModeComponent_Version) == 0) {
        return static_cast<vr::IVRDriverDirectModeComponent*>(&frames_);
    }
    return nullptr;
}

void Hmd::DebugRequest(const char*, char* response, uint32_t size) {
    if (size > 0) response[0] = 0;
}

vr::DriverPose_t Hmd::GetPose() {
    std::lock_guard lock(mutex_);
    return pose_of(head_, now_ns());
}

void Hmd::GetWindowBounds(int32_t* x, int32_t* y, uint32_t* width, uint32_t* height) {
    const auto c = config();
    *x = *y = 0;
    *width = c.eye_width * 2;
    *height = c.eye_height;
}

void Hmd::GetRecommendedRenderTargetSize(uint32_t* width, uint32_t* height) {
    const auto c = config();
    *width = c.eye_width;
    *height = c.eye_height;
}

void Hmd::GetEyeOutputViewport(vr::EVREye eye, uint32_t* x, uint32_t* y, uint32_t* width, uint32_t* height) {
    const auto c = config();
    *x = eye == vr::Eye_Left ? 0 : c.eye_width;
    *y = 0;
    *width = c.eye_width;
    *height = c.eye_height;
}

void Hmd::GetProjectionRaw(vr::EVREye eye, float* left, float* right, float* top, float* bottom) {
    const auto r = projection(config().fov[eye == vr::Eye_Left ? 0 : 1]);
    *left = r.vTopLeft.v[0];
    *top = r.vTopLeft.v[1];
    *right = r.vBottomRight.v[0];
    *bottom = r.vBottomRight.v[1];
}

vr::DistortionCoordinates_t Hmd::ComputeDistortion(vr::EVREye, float u, float v) {
    return {{u, v}, {u, v}, {u, v}};  // the phone corrects its lenses
}

bool Hmd::ComputeInverseDistortion(vr::HmdVector2_t* result, vr::EVREye, uint32_t, float u, float v) {
    if (result) *result = {{u, v}};
    return true;
}

}  // namespace ocl::driver
