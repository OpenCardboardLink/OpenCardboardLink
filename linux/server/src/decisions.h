#pragma once

#include <cstdint>
#include <deque>
#include <optional>

#include "ocl/protocol.h"
#include "ocl/video_encoder.h"

/** The rules of the session that need no threads and no clock of their own: every time is passed in. */
namespace ocl::server {

inline constexpr uint64_t kMs = 1'000'000;

/** What is streamed to a phone: half of the video for each eye. */
struct VideoPlan {
    uint16_t eye_width = 0, eye_height = 0;
    uint32_t refresh_mhz = 60000;
    uint16_t fps = 60;  // of the video. The headset's refresh rate is this or a multiple
    uint32_t codecs = protocol::kCodecH264;  // that the phone decodes at this size
};

/** The largest picture with the panel's shape that the panel, its decoder and the protocol allow, in every codec. */
VideoPlan plan_video(const protocol::DeviceInfo& phone);

/** The same in H.265 only, if the phone decodes a larger picture in it at no lower rate. */
std::optional<VideoPlan> plan_h265(const protocol::DeviceInfo& phone);

/** 40 Mbit/s for 2560x1440 at 60 Hz in H.264, less for fewer pixels and for H.265. */
uint32_t default_bitrate_kbps(uint32_t width, uint32_t height, uint32_t fps, VideoCodec codec);

/** Turns phone timestamps into this PC's clock. */
class ClockSync {
public:
    /** All four times of one PING and its PONG. Ignores impossible ones, since three of them come from the phone. */
    void add(uint64_t pc_sent, uint64_t phone_received, uint64_t phone_sent, uint64_t pc_received);

    /** `now` if the result would be in the future or more than 100 ms old, or if no PONG has arrived yet. */
    uint64_t to_pc(uint64_t phone_ns, uint64_t now) const;

    /** For measurements only: not checked in any way. 0 if unknown. */
    uint64_t to_pc_unchecked(uint64_t phone_ns) const;

    /** Of the PING that is used now, 0 if there is none. */
    uint64_t round_trip_ns() const { return best_ ? best_->round_trip : 0; }

private:
    struct Sample {
        uint64_t offset;  // phone clock minus PC clock, modulo 2^64
        uint64_t round_trip;
    };
    std::deque<Sample> samples_;  // the last 16
    std::optional<Sample> best_;
};

/**
 * Says when a frame may be encoded. An encoded frame can never be dropped, because later ones build on it, so frames
 * are skipped before encoding while the link or the phone is behind.
 *
 * Phones differ in how many frames they need at once: some decoders give out a picture only after several more went in.
 * With too few the phone waits for the PC and the PC for the phone; with too many a slow phone shows old pictures. So
 * while the phone is what frames wait for, this tries one more or one less for a second and keeps what is better.
 */
class FrameGate {
public:
    static constexpr size_t kLeastUnanswered = 3, kMostUnanswered = 8;
    static constexpr uint64_t kAnswerTimeout = 500 * kMs;

    /** False while a frame is encoded or unsent, or while limit() of them have had no VIDEO_STATS. */
    bool open(uint64_t now);
    void encoding() { busy_ = true; }
    /** Whether a frame is encoded or waits to be sent. */
    bool unsent() const { return busy_; }
    void cancelled() { busy_ = false; }
    /** A frame was skipped only because the phone has not answered. */
    void frame_skipped() { ++skipped_; }
    size_t limit() const { return limit_; }
    void sent(uint32_t frame, uint64_t render_time, uint64_t now);
    /** Render time of that frame, if it was still waiting for VIDEO_STATS. Older ones no longer count either. */
    std::optional<uint64_t> answered(uint32_t frame);
    /** True once after frames went unanswered for too long: the phone may have lost them. */
    bool take_keyframe();
    /** For a new connection. What suited the phone is kept, as it is probably the same one again. */
    void reset();

private:
    void adapt(uint64_t now);

    struct Unanswered {
        uint32_t frame;
        uint64_t render_time;
        uint64_t sent_at;
    };
    std::deque<Unanswered> unanswered_;
    bool busy_ = false;
    bool keyframe_ = false;

    size_t limit_ = kLeastUnanswered;
    int step_ = 1;         // of the next try, or of the one that is running
    bool trying_ = false;
    double rate_before_ = 0;  // answers per second before the try
    uint64_t window_start_ = 0, wait_until_ = 0;
    uint32_t answers_ = 0, skipped_ = 0;  // in this window
};

/** Collects requests for keyframes. A keyframe is a burst on the link, so it answers at most one request per 250 ms. */
class KeyframeLimiter {
public:
    void request() { wanted_ = true; }
    bool due(uint64_t now) const { return wanted_ && (last_ == 0 || now - last_ >= 250 * kMs); }
    void made(uint64_t now) {
        wanted_ = false;
        last_ = now;
    }

private:
    bool wanted_ = false;
    uint64_t last_ = 0;
};

/**
 * Lowers the bitrate when the link or the phone cannot keep up, and slowly raises it again. Each change costs a new
 * encoder and a keyframe, so changes are at least 3 s apart and at least 10 % in size.
 */
class BitrateController {
public:
    explicit BitrateController(uint32_t max_kbps = 40000) : max_(max_kbps), wanted_(max_kbps) {}

    /** Takes effect at the next change that is allowed. */
    void set_max(uint32_t kbps);
    uint32_t max() const { return max_; }

    void frame_sent(uint64_t send_ns, uint64_t frame_ns);
    /** A frame was skipped because the one before was not sent yet. Not if encoding or the phone is slow. */
    void frame_skipped() { ++skipped_; }
    /** The phone gave up a frame before decoding it. Pictures that it decoded but had no time to show do not count. */
    void phone_dropped() { ++dropped_; }

    /** Rate for the next encoder. */
    uint32_t wanted() const { return wanted_; }
    /** An encoder with that rate starts now. */
    void started(uint64_t now, uint32_t kbps);
    /** Call before each frame. True: make a new encoder with wanted(). */
    bool change_due(uint64_t now);

private:
    void start_window(uint64_t now);
    void end_window(uint64_t now);
    uint32_t lowest() const;

    uint32_t max_, wanted_, current_ = 0;
    uint64_t changed_at_ = 0, window_start_ = 0, clean_since_ = 0, raised_at_ = 0;
    uint64_t raise_wait_ = 10'000 * kMs;
    uint32_t sent_ = 0, slow_ = 0, skipped_ = 0, dropped_ = 0;
    double load_ = 0;  // sum of send time / frame time
};

struct AppInputs {
    bool test_pattern = false;
    bool driver = false;          // SteamVR's driver is connected
    bool wants_video = false;     // the phone is in Streaming mode
    bool video_flows = false;     // a frame was sent in the last second
    bool encoder_problem = false;
    bool wrong_size = false;      // SteamVR still renders for another phone
};

/** What the phone shows the user. */
protocol::AppStatus app_status(const AppInputs& in);

}  // namespace ocl::server
