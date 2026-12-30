#pragma once

#include <openvr_driver.h>

#include <array>
#include <atomic>
#include <mutex>

#include "ocl/hand.h"

namespace ocl::driver {

/** One hand's controller. */
class Controller final : public vr::ITrackedDeviceServerDriver {
public:
    explicit Controller(Hand hand) : hand_(hand) {}

    const char* serial() const;
    Hand hand() const { return hand_; }
    /** One thread at a time. */
    void update(const HandState& state);
    bool owns_haptic(uint64_t component) const { return active() && component == haptic_; }

    vr::EVRInitError Activate(uint32_t id) override;
    void Deactivate() override { id_ = vr::k_unTrackedDeviceIndexInvalid; }
    void EnterStandby() override {}
    void* GetComponent(const char*) override { return nullptr; }
    void DebugRequest(const char*, char* response, uint32_t size) override;
    vr::DriverPose_t GetPose() override;

private:
    enum Scalar { kStickX, kStickY, kTrigger, kGrip, kScalars };
    static constexpr int kButtons = 7;

    bool active() const { return id_ != vr::k_unTrackedDeviceIndexInvalid; }

    const Hand hand_;
    std::atomic<uint32_t> id_{vr::k_unTrackedDeviceIndexInvalid};
    // Written in Activate before id_, and read only once id_ is set.
    vr::PropertyContainerHandle_t properties_ = vr::k_ulInvalidPropertyContainer;
    vr::VRInputComponentHandle_t haptic_ = vr::k_ulInvalidInputComponentHandle;
    std::array<vr::VRInputComponentHandle_t, kButtons> buttons_{};
    std::array<vr::VRInputComponentHandle_t, kScalars> scalars_{};

    // What SteamVR was told last. Only touched by update().
    uint32_t sent_buttons_ = 0;
    std::array<float, kScalars> sent_scalars_{};
    int sent_battery_ = -1;
    bool sent_charging_ = false;

    std::mutex mutex_;
    HandState state_;  // guarded by mutex_, for GetPose
};

}  // namespace ocl::driver
