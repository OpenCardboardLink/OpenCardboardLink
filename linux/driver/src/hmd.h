#pragma once

#include <openvr_driver.h>

#include <atomic>
#include <mutex>

#include "direct_mode.h"
#include "ocl/hand.h"
#include "ocl/ipc.h"
#include "vsync.h"

namespace ocl::driver {

/** The phone in its viewer, as SteamVR sees it. */
class Hmd final : public vr::ITrackedDeviceServerDriver, public vr::IVRDisplayComponent {
public:
    Hmd(const ipc::HmdConfig& config, DirectMode& frames, Vsync& vsync);

    /** SteamVR's main thread: passes on what may change while SteamVR runs. */
    void configure(const ipc::HmdConfig& config);
    /** SteamVR's main thread, now and then: vrcompositor has been seen putting back its own refresh rate. */
    void check_refresh_rate();
    /** Any thread. */
    void update(const HeadState& head);

    vr::EVRInitError Activate(uint32_t id) override;
    void Deactivate() override;
    void EnterStandby() override {}
    void* GetComponent(const char* name) override;
    void DebugRequest(const char*, char* response, uint32_t size) override;
    vr::DriverPose_t GetPose() override;

    void GetWindowBounds(int32_t* x, int32_t* y, uint32_t* width, uint32_t* height) override;
    bool IsDisplayOnDesktop() override { return false; }
    bool IsDisplayRealDisplay() override { return false; }
    void GetRecommendedRenderTargetSize(uint32_t* width, uint32_t* height) override;
    void GetEyeOutputViewport(vr::EVREye eye, uint32_t* x, uint32_t* y, uint32_t* width, uint32_t* height) override;
    void GetProjectionRaw(vr::EVREye eye, float* left, float* right, float* top, float* bottom) override;
    vr::DistortionCoordinates_t ComputeDistortion(vr::EVREye eye, float u, float v) override;
    bool ComputeInverseDistortion(vr::HmdVector2_t* result, vr::EVREye eye, uint32_t channel, float u,
                                  float v) override;

private:
    ipc::HmdConfig config() const;
    void announce(const ipc::HmdConfig& config);

    DirectMode& frames_;
    Vsync& vsync_;
    std::atomic<uint32_t> id_{vr::k_unTrackedDeviceIndexInvalid};
    vr::PropertyContainerHandle_t properties_ = vr::k_ulInvalidPropertyContainer;
    int refresh_corrections_ = 0;
    mutable std::mutex mutex_;  // never held while calling SteamVR, which may be calling back
    ipc::HmdConfig config_;     // guarded by mutex_
    HeadState head_;            // guarded by mutex_
};

}  // namespace ocl::driver
