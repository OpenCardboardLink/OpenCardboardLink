#include "decisions.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <utility>

namespace ocl::server {

VideoPlan plan_video(const protocol::DeviceInfo& phone) {
    const uint32_t panel_width = phone.panel_width, panel_height = phone.panel_height;
    uint32_t width = std::min<uint32_t>({panel_width, phone.max_video_width, protocol::kMaxVideoWidth});
    uint32_t height = std::min<uint32_t>({panel_height, phone.max_video_height, protocol::kMaxVideoHeight});
    // Shrink the side that is too large for the panel's shape.
    if (uint64_t{width} * panel_height > uint64_t{height} * panel_width) {
        width = height * panel_width / panel_height;
    } else {
        height = width * panel_height / panel_width;
    }
    VideoPlan plan;
    plan.codecs = phone.codecs;
    plan.eye_width = static_cast<uint16_t>(std::max(width / 2 / 16 * 16, 16u));
    plan.eye_height = static_cast<uint16_t>(std::max(height / 2 * 2, 16u));
    plan.refresh_mhz = std::min(phone.refresh_mhz, phone.max_video_fps * 1000u);
    plan.fps = static_cast<uint16_t>((plan.refresh_mhz + 500) / 1000);
    // No headset runs at 30 Hz, and games would move in steps. Then only every second picture is encoded.
    while (plan.refresh_mhz < 50000) plan.refresh_mhz *= 2;
    const int64_t off = int64_t{plan.refresh_mhz} - phone.refresh_mhz;
    if (std::abs(off) < 1000) plan.refresh_mhz = phone.refresh_mhz;  // 59.94 instead of 60
    return plan;
}

std::optional<VideoPlan> plan_h265(const protocol::DeviceInfo& phone) {
    if ((phone.codecs & protocol::kCodecH265) == 0 || phone.h265_width == 0) return std::nullopt;
    protocol::DeviceInfo h265 = phone;
    h265.codecs = protocol::kCodecH265;
    h265.max_video_width = phone.h265_width;
    h265.max_video_height = phone.h265_height;
    h265.max_video_fps = phone.h265_fps;
    const VideoPlan most = plan_video(phone), more = plan_video(h265);
    const bool larger = uint32_t{more.eye_width} * more.eye_height > uint32_t{most.eye_width} * most.eye_height;
    if (!larger || more.fps < most.fps) return std::nullopt;
    return more;
}

uint32_t default_bitrate_kbps(uint32_t width, uint32_t height, uint32_t fps, VideoCodec codec) {
    const double share = double(width) * height * fps / (2560.0 * 1440.0 * 60.0);
    const double kbps = 40000 * share * (codec == VideoCodec::H265 ? 0.7 : 1.0);
    return static_cast<uint32_t>(std::clamp(kbps, 2000.0, 80000.0));
}

void ClockSync::add(uint64_t pc_sent, uint64_t phone_received, uint64_t phone_sent, uint64_t pc_received) {
    if (pc_sent > pc_received || phone_received > phone_sent) return;
    const uint64_t total = pc_received - pc_sent, inside = phone_sent - phone_received;
    if (inside > total || total > 3000 * kMs) return;
    const uint64_t round_trip = total - inside;
    samples_.push_back({phone_received - pc_sent - round_trip / 2, round_trip});
    if (samples_.size() > 16) samples_.pop_front();
    best_ = *std::min_element(samples_.begin(), samples_.end(),
                              [](const Sample& a, const Sample& b) { return a.round_trip < b.round_trip; });
}

uint64_t ClockSync::to_pc_unchecked(uint64_t phone_ns) const { return best_ ? phone_ns - best_->offset : 0; }

uint64_t ClockSync::to_pc(uint64_t phone_ns, uint64_t now) const {
    if (!best_) return now;
    const uint64_t time = to_pc_unchecked(phone_ns);
    return time > now || now - time > 100 * kMs ? now : time;
}

bool FrameGate::open(uint64_t now) {
    if (!unanswered_.empty() && now - unanswered_.front().sent_at > kAnswerTimeout) {
        // Either they are lost, or the phone waits for more before it gives any out.
        if (unanswered_.size() >= limit_ && limit_ < kMostUnanswered) ++limit_;
        trying_ = false;
        step_ = 1;
        window_start_ = 0;
        unanswered_.clear();
        keyframe_ = true;
    }
    adapt(now);
    return !busy_ && unanswered_.size() < limit_;
}

void FrameGate::adapt(uint64_t now) {
    if (window_start_ != 0 && now - window_start_ < 1000 * kMs) return;
    const double rate = window_start_ != 0 ? answers_ * 1e9 / double(now - window_start_) : 0;
    const bool waited = window_start_ != 0 && skipped_ >= 3;
    window_start_ = now;
    answers_ = skipped_ = 0;
    if (trying_) {
        trying_ = false;
        // More must be worth the delay that it adds. Fewer only must not cost frames.
        if (step_ > 0 ? waited && rate < rate_before_ * 1.05 : rate < rate_before_ * 0.97) {
            limit_ -= static_cast<size_t>(step_);
            step_ = -step_;
            wait_until_ = now + 10'000 * kMs;
        }
    }
    if (!waited || now < wait_until_) return;
    if (step_ > 0 ? limit_ >= kMostUnanswered : limit_ <= kLeastUnanswered) {
        step_ = -step_;
        wait_until_ = now + 10'000 * kMs;
        return;
    }
    rate_before_ = rate;
    limit_ += static_cast<size_t>(step_);
    trying_ = true;
}

void FrameGate::reset() {
    const size_t limit = limit_;
    *this = {};
    limit_ = limit;
}

void FrameGate::sent(uint32_t frame, uint64_t render_time, uint64_t now) {
    busy_ = false;
    unanswered_.push_back({frame, render_time, now});
}

std::optional<uint64_t> FrameGate::answered(uint32_t frame) {
    std::optional<uint64_t> render_time;
    while (!unanswered_.empty() && static_cast<int32_t>(frame - unanswered_.front().frame) >= 0) {
        if (unanswered_.front().frame == frame) render_time = unanswered_.front().render_time;
        unanswered_.pop_front();
        ++answers_;
    }
    return render_time;
}

bool FrameGate::take_keyframe() { return std::exchange(keyframe_, false); }

uint32_t BitrateController::lowest() const { return std::min(max_, std::max(max_ / 8, 2000u)); }

void BitrateController::set_max(uint32_t kbps) {
    if (kbps == max_) return;
    max_ = kbps;
    wanted_ = kbps;
}

void BitrateController::frame_sent(uint64_t send_ns, uint64_t frame_ns) {
    const double load = double(send_ns) / double(std::max<uint64_t>(frame_ns, 1));
    ++sent_;
    load_ += load;
    if (load > 0.6) ++slow_;
}

void BitrateController::started(uint64_t now, uint32_t kbps) {
    current_ = wanted_ = kbps;
    changed_at_ = clean_since_ = now;
    start_window(now);
}

void BitrateController::start_window(uint64_t now) {
    window_start_ = now;
    sent_ = slow_ = skipped_ = dropped_ = 0;
    load_ = 0;
}

void BitrateController::end_window(uint64_t now) {
    const uint32_t total = sent_ + skipped_;
    // A single slow frame or keyframe says nothing about the link.
    const bool behind = (slow_ + skipped_) * 5 >= total && slow_ + skipped_ >= 5;
    const bool dropping = dropped_ >= 2 && dropped_ * 20 >= total;
    if (behind || dropping) {
        const double load = sent_ > 0 ? load_ / sent_ : 0;
        const double factor = load > 0.6 ? std::clamp(0.45 / load, 0.5, 0.8) : 0.75;
        wanted_ = std::max(lowest(), static_cast<uint32_t>(current_ * factor));
        clean_since_ = now;
        // The last raise was too much: wait longer before the next one.
        if (raised_at_ != 0 && now - raised_at_ < 15'000 * kMs) raise_wait_ = std::min(raise_wait_ * 2, 120'000 * kMs);
        raised_at_ = 0;
    } else if (now - clean_since_ >= raise_wait_ && current_ < max_) {
        const auto next = static_cast<uint32_t>(std::min(current_ * 1.25, 1e9));
        wanted_ = next >= max_ - max_ / 10 ? max_ : next;
        raised_at_ = now;
        clean_since_ = now;
    }
    start_window(now);
}

bool BitrateController::change_due(uint64_t now) {
    if (current_ == 0) return false;
    if (now - changed_at_ < 3000 * kMs) {
        if (now - window_start_ >= 1000 * kMs) start_window(now);  // too early to act on it
        return false;
    }
    if (wanted_ == current_ && now - window_start_ >= 1000 * kMs && sent_ + skipped_ >= 10) end_window(now);
    const uint32_t step = wanted_ > current_ ? wanted_ - current_ : current_ - wanted_;
    if (uint64_t{step} * 10 < current_) wanted_ = current_;
    return wanted_ != current_;
}

protocol::AppStatus app_status(const AppInputs& in) {
    using protocol::AppState;
    if (in.encoder_problem) return {AppState::Problem, "The PC cannot encode video. See its messages."};
    if (!in.driver && !in.test_pattern) return {AppState::NoSteamVr, "Start SteamVR on the PC"};
    if (in.wrong_size) return {AppState::Problem, "Restart SteamVR on the PC"};
    if (!in.wants_video) return {AppState::Waiting, "The PC is ready"};
    if (!in.video_flows)
        return {AppState::Waiting,
                in.test_pattern ? "Starting the test pattern" : "Waiting for a picture from SteamVR"};
    return {AppState::Streaming, in.test_pattern ? "Test pattern" : ""};
}

}  // namespace ocl::server
