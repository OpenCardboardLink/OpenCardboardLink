#pragma once

#include <openvr_driver.h>

#include <array>
#include <atomic>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <optional>

#include "controller.h"
#include "direct_mode.h"
#include "frame_sink.h"
#include "hmd.h"
#include "link.h"
#include "vsync.h"

namespace ocl::driver {

/**
 * What SteamVR loads. Devices are added and configured on SteamVR's main thread (Init and RunFrame). Poses and buttons
 * go to SteamVR straight from the link's thread, because RunFrame would delay them.
 */
class Provider final : public vr::IServerTrackedDeviceProvider, private LinkListener {
public:
    vr::EVRInitError Init(vr::IVRDriverContext* context) override;
    void Cleanup() override;
    const char* const* GetInterfaceVersions() override { return vr::k_InterfaceVersions; }
    void RunFrame() override;
    bool ShouldBlockStandbyMode() override { return false; }
    void EnterStandby() override {}
    void LeaveStandby() override {}

private:
    void on_connected(std::shared_ptr<ipc::DriverEnd> client) override;
    bool on_config(const ipc::HmdConfig& config) override;
    void on_tracking(const ipc::Tracking& tracking) override;
    void on_tracking_stopped() override;
    void on_frame_done(uint32_t slot) override { sink_.done(slot); }
    void on_disconnected() override;
    void on_absent() override;

    void lose_tracking();
    void apply_config();
    void add_controllers();
    void poll_events();

    struct Shared {
        std::optional<ipc::HmdConfig> config;  // the latest one, until apply_config takes it
        bool absent = false;
    };
    std::mutex mutex_;
    std::condition_variable changed_;
    Shared shared_;  // guarded by mutex_

    FrameSink sink_;
    std::unique_ptr<Vsync> vsync_;
    std::unique_ptr<DirectMode> frames_;
    std::unique_ptr<Hmd> hmd_;  // created on the main thread; the link's thread uses hmd_ready_
    std::atomic<Hmd*> hmd_ready_{nullptr};
    std::array<std::unique_ptr<Controller>, 2> controllers_;
    std::array<std::atomic<bool>, 2> seen_{};  // the controller was connected at least once
    std::array<bool, 2> added_{};
    bool refused_ = false;
    uint64_t next_check_ns_ = 0;
    std::unique_ptr<Link> link_;
};

}  // namespace ocl::driver
