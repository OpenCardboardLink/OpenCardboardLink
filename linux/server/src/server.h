#pragma once

#include <atomic>
#include <memory>
#include <mutex>
#include <optional>
#include <string>

#include "config.h"
#include "driver_link.h"
#include "ocl/joycon.h"
#include "ocl/transport.h"
#include "ocl/wifi.h"
#include "session.h"
#include "test_pattern.h"
#include "tracker.h"
#include "video_pipeline.h"

namespace ocl::server {

/** The whole program without its command line: joins phone, SteamVR driver, encoder and Joy-Cons. See Session for the
 * threads. */
class Server final : private SessionHandler {
public:
    struct Parts {
        std::unique_ptr<Connector> connector;
        std::unique_ptr<WirelessHost> wifi;       // may be null
        std::unique_ptr<JoyCons> joycons;         // may be null
        EncoderFactory make_encoder;
        std::unique_ptr<ipc::Listener> listener;  // null: send the test pattern
    };

    struct Extras {
        bool verbose = false;
        bool test_noise = false;
        SessionTiming timing;
    };

    Server(Parts parts, const Config& config, const Extras& extras);
    ~Server() override;

    /** For the user, in words, and what the words say about each part. */
    struct Status {
        std::string phone, steamvr, video, joycons;  // steamvr is empty with the test pattern, joycons without any
        bool phone_connected = false, steamvr_connected = false, video_flows = false, video_problem = false;
        double fps = 0, mbit_per_second = 0;  // of the last second
        double delay_ms = 0;                  // from rendering until the phone showed it; 0 if unknown
    };
    /** From any thread, while run() runs. */
    Status status() const;

    /** Returns soon after `stop` becomes true, with everything closed. */
    void run(const std::atomic<bool>& stop);

private:
    void phone_ready(const protocol::DeviceInfo& phone, const std::shared_ptr<Sender>& sender) override;
    void mode_changed(protocol::Mode mode) override;
    void head_pose(const protocol::HeadPose& pose, uint64_t sampled_at) override;
    void controller_pose(const protocol::ControllerPose& pose, uint64_t sampled_at, uint64_t now) override;
    void config_update(const protocol::ConfigUpdate& update) override;
    void video_request(const protocol::VideoRequest& request) override;
    void video_stats(const protocol::VideoStats& stats) override;
    void wifi_request() override;
    void phone_gone() override;

    void phone_loop(const std::atomic<bool>& stop);
    void haptic(const Haptic& haptic);
    void set_phone_status(const std::string& text);
    void send_hmd_config();
    void update_status();
    void measure();
    void print_measurements(double seconds);

    const std::unique_ptr<Connector> connector_;
    const std::unique_ptr<WirelessHost> wifi_;
    const std::unique_ptr<JoyCons> joycons_;
    const bool verbose_;
    const SessionTiming timing_;

    mutable std::mutex mutex_;  // guards the five below
    std::string phone_status_;
    std::string phone_model_;
    protocol::HmdConfig hmd_;
    std::shared_ptr<Sender> sender_;  // null without a phone
    Status status_;

    // Only used by the phone's thread.
    std::string told_video_;
    bool wireless_ = false;  // this session

    // Only used by the thread in run().
    std::string shown_phone_, shown_driver_, shown_video_, shown_joycons_;
    std::shared_ptr<Sender> told_sender_;
    std::optional<protocol::AppStatus> told_;
    uint64_t joycons_checked_at_ = 0, measured_at_ = 0, printed_at_ = 0;
    VideoMeasurements since_print_;

    // The destructor takes these apart in the right order.
    std::unique_ptr<VideoPipeline> pipeline_;
    std::unique_ptr<DriverLink> driver_;    // or pattern_
    std::unique_ptr<Tracker> tracker_;
    std::unique_ptr<TestPattern> pattern_;
};

/** Values for the phone are kept inside what the protocol allows, whatever SteamVR asks for. */
protocol::ControllerHaptic to_protocol(const Haptic& haptic);

}  // namespace ocl::server
