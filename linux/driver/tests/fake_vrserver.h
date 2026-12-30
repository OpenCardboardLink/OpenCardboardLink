#pragma once

#include <openvr_driver.h>

#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "ocl/ipc.h"

/** Enough of SteamVR's side of the driver interface to load the real driver library and watch what it does. */
namespace ocl::test {

/** Waits until the condition holds, at most a few seconds. */
bool eventually(const std::function<bool()>& condition);

class FakeVrServer final : public vr::IVRDriverContext,
                           vr::IVRServerDriverHost,
                           vr::IVRSettings,
                           vr::IVRProperties,
                           vr::IVRDriverLog,
                           vr::IVRDriverManager,
                           vr::IVRResources,
                           vr::IVRDriverInput {
public:
    /** Loads the built driver library. `name` is the connection name the driver gets as setting. */
    explicit FakeVrServer(std::string name);
    ~FakeVrServer();

    vr::IServerTrackedDeviceProvider* provider = nullptr;
    vr::IVRIPCResourceManagerClient* resources = nullptr;
    bool accept_hmd = true;

    struct Device {
        std::string serial;
        vr::ETrackedDeviceClass kind{};
        vr::ITrackedDeviceServerDriver* driver = nullptr;
    };
    size_t device_count();
    /** Index of the device with this serial number, or -1. */
    int device(const std::string& serial);
    Device at(int index);
    vr::DriverPose_t pose(int device);
    uint64_t pose_count(int device);
    std::string text(int device, vr::ETrackedDeviceProperty property);
    float number(int device, vr::ETrackedDeviceProperty property);
    bool flag(int device, vr::ETrackedDeviceProperty property);
    /** Last value of an input component, e.g. "/input/a/click"; NaN if it was never set. */
    float input(int device, const std::string& path);
    std::vector<std::string> components(int device);
    void vibrate(int device, float seconds, float frequency, float amplitude);
    bool logged(const std::string& part);
    uint64_t vsyncs();
    void set_float(int device, vr::ETrackedDeviceProperty property, float value);
    bool setting_was_set(const std::string& key);

    vr::HmdRect2_t projection[2]{};
    vr::HmdMatrix34_t eyes[2]{};
    uint32_t render_width = 0, render_height = 0;

    // IVRDriverContext
    void* GetGenericInterface(const char* version, vr::EVRInitError* error) override;
    vr::DriverHandle_t GetDriverHandle() override { return 1; }

private:
    bool TrackedDeviceAdded(const char* serial, vr::ETrackedDeviceClass kind,
                            vr::ITrackedDeviceServerDriver* driver) override;
    void TrackedDevicePoseUpdated(uint32_t device, const vr::DriverPose_t& pose, uint32_t size) override;
    void VsyncEvent(double) override;
    void VendorSpecificEvent(uint32_t, vr::EVREventType, const vr::VREvent_Data_t&, double) override {}
    bool IsExiting() override { return false; }
    bool PollNextEvent(vr::VREvent_t* event, uint32_t size) override;
    void GetRawTrackedDevicePoses(float, vr::TrackedDevicePose_t*, uint32_t) override {}
    void RequestRestart(const char*, const char*, const char*, const char*) override {}
    uint32_t GetFrameTimings(vr::Compositor_FrameTiming*, uint32_t) override { return 0; }
    void SetDisplayEyeToHead(uint32_t, const vr::HmdMatrix34_t& left, const vr::HmdMatrix34_t& right) override;
    void SetDisplayProjectionRaw(uint32_t, const vr::HmdRect2_t& left, const vr::HmdRect2_t& right) override;
    void SetRecommendedRenderTargetSize(uint32_t, uint32_t width, uint32_t height) override;

    const char* GetSettingsErrorNameFromEnum(vr::EVRSettingsError) override { return ""; }
    void SetBool(const char*, const char* key, bool, vr::EVRSettingsError*) override;
    void SetInt32(const char*, const char*, int32_t, vr::EVRSettingsError*) override {}
    void SetFloat(const char*, const char*, float, vr::EVRSettingsError*) override {}
    void SetString(const char*, const char*, const char*, vr::EVRSettingsError*) override {}
    bool GetBool(const char*, const char*, vr::EVRSettingsError*) override { return true; }
    int32_t GetInt32(const char*, const char*, vr::EVRSettingsError* error) override;
    float GetFloat(const char*, const char*, vr::EVRSettingsError* error) override;
    void GetString(const char*, const char* key, char* value, uint32_t size, vr::EVRSettingsError*) override;
    void RemoveSection(const char*, vr::EVRSettingsError*) override {}
    void RemoveKeyInSection(const char*, const char*, vr::EVRSettingsError*) override {}

    vr::ETrackedPropertyError ReadPropertyBatch(uint64_t container, vr::PropertyRead_t* batch, uint32_t count) override;
    vr::ETrackedPropertyError WritePropertyBatch(uint64_t container, vr::PropertyWrite_t* batch,
                                                 uint32_t count) override;
    const char* GetPropErrorNameFromEnum(vr::ETrackedPropertyError) override { return ""; }
    vr::PropertyContainerHandle_t TrackedDeviceToPropertyContainer(uint32_t device) override { return device + 1; }

    void Log(const char* line) override;

    uint32_t GetDriverCount() const override { return 1; }
    uint32_t GetDriverName(vr::DriverId_t, char*, uint32_t) override { return 0; }
    vr::DriverHandle_t GetDriverHandle(const char*) override { return 1; }
    bool IsEnabled(vr::DriverId_t) const override { return true; }

    uint32_t LoadSharedResource(const char*, char*, uint32_t) override { return 0; }
    uint32_t GetResourceFullPath(const char*, const char*, char*, uint32_t) override { return 0; }

    using Component = vr::VRInputComponentHandle_t;
    vr::EVRInputError create(uint64_t container, const char* path, Component* handle);
    vr::EVRInputError set(Component component, float value);
    vr::EVRInputError CreateBooleanComponent(uint64_t c, const char* n, Component* h) override {
        return create(c, n, h);
    }
    vr::EVRInputError UpdateBooleanComponent(Component c, bool v, double) override { return set(c, v ? 1.0f : 0.0f); }
    vr::EVRInputError CreateScalarComponent(uint64_t c, const char* n, Component* h, vr::EVRScalarType,
                                            vr::EVRScalarUnits) override {
        return create(c, n, h);
    }
    vr::EVRInputError UpdateScalarComponent(Component c, float v, double) override { return set(c, v); }
    vr::EVRInputError CreateHapticComponent(uint64_t c, const char* n, Component* h) override {
        return create(c, n, h);
    }
    vr::EVRInputError CreateSkeletonComponent(uint64_t, const char*, const char*, const char*,
                                              vr::EVRSkeletalTrackingLevel, const vr::VRBoneTransform_t*, uint32_t,
                                              Component*) override {
        return vr::VRInputError_InvalidParam;
    }
    vr::EVRInputError UpdateSkeletonComponent(Component, vr::EVRSkeletalMotionRange, const vr::VRBoneTransform_t*,
                                              uint32_t) override {
        return vr::VRInputError_InvalidParam;
    }
    vr::EVRInputError CreatePoseComponent(uint64_t c, const char* n, Component* h) override { return create(c, n, h); }
    vr::EVRInputError UpdatePoseComponent(Component c, const vr::HmdMatrix34_t*, double) override { return set(c, 1); }
    vr::EVRInputError CreateEyeTrackingComponent(uint64_t, const char*, Component*) override {
        return vr::VRInputError_InvalidParam;
    }
    vr::EVRInputError UpdateEyeTrackingComponent(Component, const vr::VREyeTrackingData_t*, double) override {
        return vr::VRInputError_InvalidParam;
    }

    struct Input {
        uint64_t container;
        std::string path;
        float value;
    };
    struct Last {
        vr::DriverPose_t pose{};
        uint64_t count = 0;
    };
    std::vector<uint8_t> property(int device, vr::ETrackedDeviceProperty property);

    const std::string name_;
    void* library_ = nullptr;
    std::mutex mutex_;
    std::vector<Device> devices_;
    std::map<uint32_t, Last> poses_;
    std::map<uint64_t, std::map<int, std::vector<uint8_t>>> properties_;
    std::vector<Input> inputs_;
    std::vector<vr::VREvent_t> events_;
    std::vector<std::string> log_, set_keys_;
    uint64_t vsyncs_ = 0;
};

}  // namespace ocl::test
