#pragma once

#include <array>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <span>
#include <string>
#include <thread>

#include "config.h"
#include "decisions.h"
#include "ocl/video_encoder.h"
#include "sender.h"

namespace ocl::server {

/** Null and an error if there is no such encoder. make_video_encoder() in the real program. */
using EncoderFactory = std::function<std::unique_ptr<VideoEncoder>(const VideoSettings&, std::string& error)>;

/** A picture with both eyes side by side, R8G8B8A8 sRGB. */
struct Picture {
    std::span<const uint8_t> pixels;
    uint32_t width = 0, height = 0, stride = 0;
    uint64_t render_time_ns = 0;
    Quat head_orientation;
    std::shared_ptr<void> hold;  // keeps the pixels as they are; dropped as soon as they are no longer needed
};

/** What the connected phone can take. */
struct VideoTarget {
    std::shared_ptr<Sender> sender;
    uint32_t max_width = 0, max_height = 0;
    uint32_t fps = 60;   // of the video
    uint32_t codecs = protocol::kCodecH264;
    uint32_t every = 1;  // encode only every so many of the pictures that come
};

/** Counts since the last call of VideoPipeline::take_measurements(). */
struct VideoMeasurements {
    uint32_t frames = 0, skipped = 0, keyframes = 0, dropped = 0;  // dropped: by the phone
    uint64_t bytes = 0;
    uint64_t send_ns = 0, encode_ns = 0;        // sums over the frames
    uint64_t arrival_ns = 0, decoded_ns = 0, display_ns = 0;  // sums, from rendering until the phone had done that
    uint32_t arrivals = 0, decodes = 0, displays = 0;
    uint32_t at_once = 0;  // frames that may be on their way to the phone's screen, see FrameGate

    void add(const VideoMeasurements& m);
};

/**
 * Latest picture in, encoded frames out to the Sender. Keeps one picture at most: a newer one replaces it.
 * All methods may be called from any thread; none waits for encoding.
 */
class VideoPipeline {
public:
    VideoPipeline(EncoderFactory factory, const Config& config);
    ~VideoPipeline();

    void submit(Picture picture);

    /** Whether this PC's hardware encodes H.265 in that size. Makes an encoder to find out, once per size. */
    bool encodes_h265(uint32_t width, uint32_t height, uint32_t fps);

    void set_phone(VideoTarget target);
    void phone_gone();
    /** Each start begins a new stream, because the phone may have a new decoder. */
    void set_streaming(bool on);
    void set_max_bitrate(uint32_t kbps);
    void request_keyframe(uint32_t stream);
    /** Times on the PC's clock, 0 if unknown. */
    void phone_stats(const protocol::VideoStats& stats);

    struct State {
        bool streaming = false;       // the phone wants video
        bool flowing = false;         // a frame was sent in the last second
        bool wrong_size = false;      // pictures are too large for this phone
        std::string encoder;          // name, size and rate; empty if there is none
        std::string encoder_problem;  // empty if all is well
    };
    State state() const;
    VideoMeasurements take_measurements();

private:
    void run();
    bool size_fits(const Picture& picture) const;
    /** Rate to start with and to return to, for that size and codec. */
    uint32_t highest_rate(const VideoSettings& settings) const;
    /** `fixed_kbps` 0: whatever suits the codec. Called without the lock. */
    std::unique_ptr<VideoEncoder> choose_encoder(VideoSettings settings, uint32_t codecs, uint32_t fixed_kbps,
                                                 std::string& error) const;

    const EncoderFactory factory_;
    const Config config_;

    std::mutex tried_mutex_;
    std::map<std::array<uint32_t, 3>, bool> tried_h265_;

    mutable std::mutex mutex_;  // guards everything below, except the encoder, which belongs to the thread
    std::condition_variable changed_;
    std::optional<Picture> next_;
    uint64_t taken_at_ = 0;  // render time of the last picture that was not left out for `every`
    std::optional<VideoTarget> target_;
    bool streaming_ = false;
    bool stopping_ = false;
    bool encoding_ = false;
    uint64_t session_ = 0;     // increases with each phone
    uint64_t generation_ = 0;  // increases when a new stream has to start
    uint32_t stream_ = 0;
    uint32_t phone_max_kbps_ = 0;  // from the phone, 0 if it said nothing
    FrameGate gate_;
    KeyframeLimiter keyframes_;
    BitrateController bitrate_;
    VideoMeasurements measured_;
    std::optional<uint32_t> dropped_total_;
    uint64_t last_sent_at_ = 0;
    bool wrong_size_ = false;
    std::string encoder_name_, encoder_problem_;

    std::thread thread_;
};

}  // namespace ocl::server
