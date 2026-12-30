#include "server.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <thread>

#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::server {

using namespace std::chrono_literals;

namespace {

ipc::HmdConfig to_ipc(const protocol::HmdConfig& c) {
    ipc::HmdConfig out;
    out.eye_width = c.eye_width;
    out.eye_height = c.eye_height;
    out.refresh_hz = static_cast<float>(c.refresh_mhz) / 1000.0f;
    out.ipd_m = c.ipd_m;
    for (size_t i = 0; i < 2; ++i) out.fov[i] = {c.fov[i].left, c.fov[i].right, c.fov[i].top, c.fov[i].bottom};
    return out;
}

void sleep_unless(const std::atomic<bool>& stop, std::chrono::milliseconds time) {
    const auto end = std::chrono::steady_clock::now() + time;
    while (!stop && std::chrono::steady_clock::now() < end) std::this_thread::sleep_for(10ms);
}

float limited(float value, float low, float high) { return std::isfinite(value) ? std::clamp(value, low, high) : low; }

constexpr const char* kOpenApp = "connected by cable. Open OpenCardboardLink on the phone and choose PC VR";

}  // namespace

protocol::ControllerHaptic to_protocol(const Haptic& h) {
    protocol::ControllerHaptic out;
    out.hand = h.hand;
    out.duration_ms = static_cast<uint16_t>(limited(h.duration_s * 1000, 0, 5000));
    out.frequency_hz = limited(h.frequency_hz, 0, 2000);
    out.amplitude = limited(h.amplitude, 0, 1);
    return out;
}

Server::Server(Parts parts, const Config& config, const Extras& extras)
    : connector_(std::move(parts.connector)), wifi_(std::move(parts.wifi)), joycons_(std::move(parts.joycons)), verbose_(extras.verbose),
      timing_(extras.timing) {
    pipeline_ = std::make_unique<VideoPipeline>(std::move(parts.make_encoder), config);
    if (parts.listener) {
        driver_ = std::make_unique<DriverLink>(
            std::move(parts.listener), [this](Picture p) { pipeline_->submit(std::move(p)); },
            [this](const Haptic& h) { haptic(h); });
    }
    tracker_ = std::make_unique<Tracker>(joycons_.get(), config.eye_height_m, [this](const ipc::Tracking& t) {
        if (driver_) driver_->send_tracking(t);
    });
    if (driver_) {
        driver_->start();
    } else {
        pattern_ =
            std::make_unique<TestPattern>([this] { return tracker_->head().pose.orientation; },
                                          [this](Picture p) { pipeline_->submit(std::move(p)); }, extras.test_noise);
    }
}

Server::~Server() {
    if (driver_) driver_->stop();  // the tracker may still call it
    pattern_.reset();
    tracker_.reset();
    pipeline_.reset();
    driver_.reset();
}

void Server::run(const std::atomic<bool>& stop) {
    std::thread phone([&] { phone_loop(stop); });
    while (!stop) {
        update_status();
        std::this_thread::sleep_for(50ms);
    }
    phone.join();
}

void Server::set_phone_status(const std::string& text) {
    const std::lock_guard lock(mutex_);
    phone_status_ = text;
}

void Server::phone_loop(const std::atomic<bool>& stop) {
    uint64_t last_session = 0;
    while (!stop) {
        std::string problem;
        std::unique_ptr<Transport> transport = wifi_ ? wifi_->take() : nullptr;
        wireless_ = transport != nullptr;
        if (!transport) transport = connector_->try_connect(problem);
        if (!transport) {
            // A phone vanishes for a moment while it switches to accessory mode. That is not worth a message.
            if (!problem.empty()) set_phone_status(problem);
            else if (last_session == 0 || now_ns() - last_session > 3000 * kMs)
                set_phone_status("not connected. Connect it with a USB cable, or over Wi-Fi if it is paired");
            sleep_unless(stop, 300ms);
            continue;
        }
        if (last_session == 0 || now_ns() - last_session > 3000 * kMs)
            set_phone_status(wireless_ ? "connecting over Wi-Fi" : kOpenApp);
        SessionTiming timing = timing_;
        if (wireless_) timing.write = timing.silence;  // radio has gaps that a cable has not
        Session session(*transport, *this, timing);
        auto wait = 500ms;
        switch (session.run(stop, [this] { return wifi_ && wifi_->waiting(); })) {
            case SessionEnd::Stopped: break;
            case SessionEnd::NotOpen: set_phone_status(wireless_ ? "does not answer over Wi-Fi" : kOpenApp); break;
            case SessionEnd::Replaced: wait = 0ms; break;
            case SessionEnd::Closed:
                set_phone_status("connection closed");
                wait = 100ms;  // a loose cable is back at once
                break;
            case SessionEnd::Silent: set_phone_status("stopped answering, connecting again"); break;
            case SessionEnd::OtherVersion:
                set_phone_status("its app is another version. Update the app and this program");
                wait = 5000ms;
                break;
            case SessionEnd::Refused:
                set_phone_status("the app refused the connection");
                wait = 5000ms;
                break;
            case SessionEnd::ProtocolError:
                set_phone_status("sent something unexpected, connecting again");
                wait = 1000ms;
                break;
            case SessionEnd::PhoneLeft:
                set_phone_status(session.phone_reason() == protocol::DisconnectReason::ProtocolError
                                     ? "the app did not understand this program, connecting again"
                                     : "the app ended the connection");
                wait = 1000ms;
                break;
        }
        last_session = now_ns();
        sleep_unless(stop, wait);
    }
}

void Server::phone_ready(const protocol::DeviceInfo& phone, const std::shared_ptr<Sender>& sender) {
    VideoPlan plan = plan_video(phone);
    const auto h265 = plan_h265(phone);
    if (h265 && pipeline_->encodes_h265(h265->eye_width * 2u, h265->eye_height, h265->fps)) plan = *h265;
    {
        const std::lock_guard lock(mutex_);
        sender_ = sender;
        phone_model_ = phone.model;
        hmd_.eye_width = plan.eye_width;
        hmd_.eye_height = plan.eye_height;
        hmd_.refresh_mhz = plan.refresh_mhz;
        hmd_.ipd_m = phone.ipd_m;
        hmd_.fov = phone.fov;
        phone_status_ = (wireless_ ? "connected over Wi-Fi (" : "connected (") + (phone.model.empty() ? std::string("unknown model") : phone.model) + ")";
    }
    char more[60] = "";
    if (phone.h265_width != 0)
        std::snprintf(more, sizeof more, ", in H.265 up to %ux%u at %u fps", phone.h265_width, phone.h265_height,
                      phone.h265_fps);
    char text[300];
    std::snprintf(text, sizeof text,
                  "screen %ux%u at %.1f Hz, decodes up to %ux%u at %u fps%s; the video will be %ux%u at %u fps%s",
                  phone.panel_width, phone.panel_height, phone.refresh_mhz / 1000.0, phone.max_video_width,
                  phone.max_video_height, phone.max_video_fps, more, plan.eye_width * 2, plan.eye_height, plan.fps,
                  plan.codecs == protocol::kCodecH265 ? " in H.265" : "");
    if (told_video_ != text) log("Phone: %s", text);
    told_video_ = text;
    pipeline_->set_phone({.sender = sender,
                          .max_width = std::max<uint32_t>(std::min(phone.max_video_width, protocol::kMaxVideoWidth), plan.eye_width * 2u),
                          .max_height = std::max<uint32_t>(std::min(phone.max_video_height, protocol::kMaxVideoHeight), plan.eye_height),
                          .fps = plan.fps,
                          .codecs = plan.codecs,
                          .every = static_cast<uint32_t>((plan.refresh_mhz + 500) / 1000 / plan.fps)});
    send_hmd_config();
}

void Server::send_hmd_config() {
    protocol::HmdConfig hmd;
    std::shared_ptr<Sender> sender;
    {
        const std::lock_guard lock(mutex_);
        hmd = hmd_;
        sender = sender_;
    }
    if (sender) sender->send(hmd);
    if (driver_) driver_->set_hmd(to_ipc(hmd));
    if (pattern_) pattern_->set_hmd(hmd);
}

void Server::wifi_request() {
    if (wireless_) return;  // a key only ever goes over the cable
    std::string model;
    std::shared_ptr<Sender> sender;
    {
        const std::lock_guard lock(mutex_);
        model = phone_model_;
        sender = sender_;
    }
    protocol::WifiOffer offer;
    offer.state = protocol::WifiState::TurnedOff;
    offer.text = "Wi-Fi is turned off in the PC client's settings.";
    if (wifi_) offer = wifi_->pair(model);
    if (sender) sender->send(offer);
}

void Server::phone_gone() {
    pipeline_->phone_gone();
    tracker_->phone_gone();
    if (pattern_) pattern_->set_running(false);
    const std::lock_guard lock(mutex_);
    sender_.reset();
}

void Server::mode_changed(protocol::Mode mode) {
    const bool on = mode == protocol::Mode::Streaming;
    pipeline_->set_streaming(on);
    if (pattern_) pattern_->set_running(on);
}

void Server::head_pose(const protocol::HeadPose& pose, uint64_t sampled_at) {
    tracker_->head_pose(pose, sampled_at, now_ns());
}

void Server::controller_pose(const protocol::ControllerPose& pose, uint64_t sampled_at, uint64_t now) {
    tracker_->controller_pose(pose, sampled_at, now);
}

void Server::config_update(const protocol::ConfigUpdate& update) {
    switch (update.key) {
        case protocol::ConfigKey::BitrateKbps:
            if (update.value > 0) pipeline_->set_max_bitrate(static_cast<uint32_t>(std::min(update.value, 200000.0f)));
            break;
        case protocol::ConfigKey::IpdMeters:
            if (update.value < 0.03f || update.value > 0.1f) break;
            {
                const std::lock_guard lock(mutex_);
                hmd_.ipd_m = update.value;
            }
            send_hmd_config();
            break;
        case protocol::ConfigKey::Recenter:
            if (joycons_) joycons_->recenter();
            break;
    }
}

void Server::video_request(const protocol::VideoRequest& request) { pipeline_->request_keyframe(request.stream); }

void Server::video_stats(const protocol::VideoStats& stats) { pipeline_->phone_stats(stats); }

void Server::haptic(const Haptic& h) {
    if (joycons_ && tracker_->hand_is_joycon(h.hand)) {
        joycons_->rumble(h);
        return;
    }
    const std::lock_guard lock(mutex_);
    if (sender_) sender_->send(to_protocol(h));
}

void Server::update_status() {
    const auto show = [](std::string& shown, const char* what, const std::string& text) {
        if (shown == text || text.empty()) return;
        shown = text;
        log("%s: %s", what, text.c_str());
    };
    const VideoPipeline::State video = pipeline_->state();
    const bool driver = driver_ && driver_->connected();
    std::string phone;
    std::shared_ptr<Sender> sender;
    {
        const std::lock_guard lock(mutex_);
        phone = phone_status_;
        sender = sender_;
    }

    const auto status = app_status({.test_pattern = pattern_ != nullptr,
                                    .driver = driver,
                                    .wants_video = video.streaming,
                                    .video_flows = video.flowing,
                                    .encoder_problem = !video.encoder_problem.empty(),
                                    .wrong_size = video.wrong_size});
    if (sender != told_sender_) told_.reset();
    told_sender_ = sender;
    if (sender && (!told_ || told_->state != status.state || told_->text != status.text)) {
        sender->send(status);
        told_ = status;
    }

    show(shown_phone_, "Phone", phone);
    if (driver_)
        show(shown_driver_, "SteamVR",
             driver ? "connected" : "not running, or its driver is not installed. Start SteamVR");
    std::string video_text = "off";
    if (!video.encoder_problem.empty()) video_text = "no encoder works: " + video.encoder_problem;
    else if (video.wrong_size) video_text = "SteamVR renders for another phone. Restart SteamVR";
    else if (video.flowing) video_text = video.encoder;
    else if (video.streaming) video_text = "waiting for a picture";
    show(shown_video_, "Video", video_text);

    const uint64_t now = now_ns();
    if (joycons_ && (joycons_checked_at_ == 0 || now - joycons_checked_at_ > 1000 * kMs)) {
        joycons_checked_at_ = now;
        show(shown_joycons_, "Joy-Cons", joycons_->status());
    }
    {
        const std::lock_guard lock(mutex_);
        status_.phone = phone;
        status_.phone_connected = sender != nullptr;
        status_.steamvr = shown_driver_;
        status_.steamvr_connected = driver;
        status_.video = video_text;
        status_.video_flows = video.flowing;
        status_.video_problem = !video.encoder_problem.empty() || video.wrong_size;
        status_.joycons = shown_joycons_;
    }
    measure();
}

Server::Status Server::status() const {
    const std::lock_guard lock(mutex_);
    return status_;
}

void Server::measure() {
    const uint64_t now = now_ns();
    if (measured_at_ == 0) measured_at_ = printed_at_ = now;
    if (now - measured_at_ < 1000 * kMs) return;
    const double seconds = static_cast<double>(now - measured_at_) / 1e9;
    measured_at_ = now;
    const VideoMeasurements m = pipeline_->take_measurements();
    {
        const std::lock_guard lock(mutex_);
        status_.fps = m.frames / seconds;
        status_.mbit_per_second = static_cast<double>(m.bytes) * 8 / 1e6 / seconds;
        status_.delay_ms = m.displays ? static_cast<double>(m.display_ns) / m.displays / 1e6 : 0;
    }
    since_print_.add(m);
    if (now - printed_at_ < 5000 * kMs) return;
    if (verbose_) print_measurements(static_cast<double>(now - printed_at_) / 1e9);
    printed_at_ = now;
    since_print_ = {};
}

void Server::print_measurements(double seconds) {
    const VideoMeasurements& m = since_print_;
    if (m.frames == 0) return;
    const auto average = [](uint64_t sum, uint32_t count) {
        return count ? static_cast<double>(sum) / count / 1e6 : 0.0;
    };
    log("  %.1f fps, %.1f Mbit/s, %u keyframes, %u skipped, %u dropped by the phone; on average encoded in %.1f ms, "
        "sent in "
        "%.1f ms; received %.1f, decoded %.1f and shown %.1f ms after rendering; up to %u at once",
        m.frames / seconds, static_cast<double>(m.bytes) * 8 / 1e6 / seconds, m.keyframes, m.skipped, m.dropped,
        average(m.encode_ns, m.frames), average(m.send_ns, m.frames), average(m.arrival_ns, m.arrivals),
        average(m.decoded_ns, m.decodes), average(m.display_ns, m.displays), m.at_once);
}

}  // namespace ocl::server
