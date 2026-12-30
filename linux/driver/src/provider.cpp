#include "provider.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#include "convert.h"
#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::driver {
namespace {

constexpr const char* kSection = "driver_opencardboardlink";

void log_to_steamvr(const char* line) {
    if (auto* sink = vr::VRDriverLog()) sink->Log(line);
}

std::string text_setting(const char* key) {
    char value[128] = {};
    vr::EVRSettingsError error{};
    vr::VRSettings()->GetString(kSection, key, value, sizeof value, &error);
    value[sizeof value - 1] = 0;
    return error == vr::VRSettingsError_None ? value : "";
}

template <class T>
T limited(T value, vr::EVRSettingsError error, T least, T most, T otherwise) {
    return error == vr::VRSettingsError_None && value >= least && value <= most ? value : otherwise;
}

}  // namespace

vr::EVRInitError Provider::Init(vr::IVRDriverContext* context) {
    VR_INIT_SERVER_DRIVER_CONTEXT(context);
    log_sink() = log_to_steamvr;

    vr::EVRSettingsError error{};
    const float wait_value = vr::VRSettings()->GetFloat(kSection, "startupWaitSeconds", &error);
    const float wait_s = limited(wait_value, error, 0.0f, 10.0f, 3.0f);
    error = {};
    const int32_t delay_value = vr::VRSettings()->GetInt32(kSection, "unsyncedFrameDelayMs", &error);
    const int32_t delay_ms = limited(delay_value, error, 0, 50, 4);

    vsync_ = std::make_unique<Vsync>([] { vr::VRServerDriverHost()->VsyncEvent(0); });
    frames_ = std::make_unique<DirectMode>(sink_, *vsync_, text_setting("gpu"), static_cast<uint32_t>(delay_ms));
    controllers_ = {std::make_unique<Controller>(Hand::Left), std::make_unique<Controller>(Hand::Right)};
    link_ = std::make_unique<Link>(static_cast<LinkListener&>(*this), text_setting("connectionName"));

    {
        // SteamVR prefers a headset that is there from the start. Without a PC client there is nothing to wait for.
        std::unique_lock lock(mutex_);
        changed_.wait_for(lock, std::chrono::duration<float>(wait_s),
                          [this] { return shared_.config || shared_.absent; });
        if (!shared_.config) {
            log("%s",
                shared_.absent
                    ? "The OpenCardboardLink PC client is not running. Start it and connect the phone; the headset "
                      "then appears by itself. If it does not, restart SteamVR."
                    : "The OpenCardboardLink PC client is running, but no phone is ready. Connect the phone and open "
                      "PC VR on it; the headset then appears by itself. If it does not, restart SteamVR.");
        }
    }
    apply_config();
    return vr::VRInitError_None;
}

void Provider::Cleanup() {
    // The threads first: they call into the devices and into SteamVR.
    link_.reset();
    if (vsync_) vsync_->stop();
    frames_.reset();
    hmd_ready_ = nullptr;
    hmd_.reset();
    controllers_ = {};
    vsync_.reset();
    // SteamVR may call Init again without loading the library anew.
    shared_ = {};
    seen_[0] = seen_[1] = false;
    added_ = {};
    refused_ = false;
    log_sink() = [](const char*) {};
    VR_CLEANUP_SERVER_DRIVER_CONTEXT();
}

void Provider::RunFrame() {
    apply_config();
    add_controllers();
    poll_events();
    if (const uint64_t now = now_ns(); hmd_ && now >= next_check_ns_) {
        next_check_ns_ = now + 1'000'000'000;
        hmd_->check_refresh_rate();
    }
}

void Provider::apply_config() {
    std::optional<ipc::HmdConfig> config;
    {
        std::lock_guard lock(mutex_);
        std::swap(config, shared_.config);
    }
    if (!config || refused_) return;
    if (hmd_) {
        hmd_->configure(*config);
        return;
    }
    hmd_ = std::make_unique<Hmd>(*config, *frames_, *vsync_);
    hmd_ready_ = hmd_.get();
    if (!vr::VRServerDriverHost()->TrackedDeviceAdded("opencardboardlink_phone", vr::TrackedDeviceClass_HMD,
                                                      hmd_.get())) {
        // SteamVR has room for one headset. Our controllers would have no place in the other one's room.
        refused_ = true;
        log("SteamVR did not accept the phone as headset, probably because another headset is in use. Disconnect that "
            "one, "
            "or set \"forcedDriver\" to \"opencardboardlink\" in the \"steamvr\" section of steamvr.vrsettings, and "
            "restart SteamVR.");
        return;
    }
    log("Phone added as headset: %ux%u per eye, %.1f Hz", config->eye_width, config->eye_height,
        static_cast<double>(config->refresh_hz));
}

void Provider::add_controllers() {
    if (!hmd_ || refused_) return;
    for (size_t i = 0; i < controllers_.size(); ++i) {
        if (added_[i] || !seen_[i]) continue;
        added_[i] = true;
        if (!vr::VRServerDriverHost()->TrackedDeviceAdded(controllers_[i]->serial(), vr::TrackedDeviceClass_Controller,
                                                          controllers_[i].get())) {
            log("SteamVR did not accept the %s controller", i == 0 ? "left" : "right");
        }
    }
}

void Provider::poll_events() {
    vr::VREvent_t event;
    while (vr::VRServerDriverHost()->PollNextEvent(&event, sizeof event)) {
        if (event.eventType != vr::VREvent_Input_HapticVibration) continue;
        vr::VREvent_HapticVibration_t wish;  // a copy, because the event is packed and misaligns it
        std::memcpy(&wish, &event.data, sizeof wish);
        for (const auto& controller : controllers_) {
            Haptic haptic;
            if (controller->owns_haptic(wish.componentHandle) && to_haptic(wish, controller->hand(), haptic)) {
                link_->send(haptic);
            }
        }
    }
}

void Provider::on_connected(std::shared_ptr<ipc::DriverEnd> client) {
    log("Connected to the PC client");
    sink_.connected(std::move(client));
    std::lock_guard lock(mutex_);
    shared_.absent = false;
}

bool Provider::on_config(const ipc::HmdConfig& config) {
    if (!valid(config)) {
        log("The PC client sent a display configuration that makes no sense; ignored");
        return true;
    }
    if (!sink_.configure(config.eye_width * 2, config.eye_height)) return false;
    {
        std::lock_guard lock(mutex_);
        shared_.config = config;
    }
    changed_.notify_all();
    return true;
}

void Provider::on_tracking(const ipc::Tracking& tracking) {
    if (Hmd* hmd = hmd_ready_) hmd->update(tracking.head);
    for (size_t i = 0; i < controllers_.size(); ++i) {
        if (tracking.hands[i].connected) seen_[i] = true;
        controllers_[i]->update(tracking.hands[i]);
    }
}

void Provider::lose_tracking() {
    if (Hmd* hmd = hmd_ready_) hmd->update({});
    for (const auto& controller : controllers_) controller->update({});
}

void Provider::on_tracking_stopped() { lose_tracking(); }

void Provider::on_disconnected() {
    log("The PC client is gone; waiting for it to come back");
    sink_.disconnected();
    lose_tracking();
}

void Provider::on_absent() {
    {
        std::lock_guard lock(mutex_);
        shared_.absent = true;
    }
    changed_.notify_all();
}

}  // namespace ocl::driver
