#include "video_pipeline.h"

#include <algorithm>
#include <chrono>
#include <utility>

#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::server {

using namespace std::chrono_literals;

VideoPipeline::VideoPipeline(EncoderFactory factory, const Config& config)
    : factory_(std::move(factory)), config_(config), thread_([this] { run(); }) {}

VideoPipeline::~VideoPipeline() {
    {
        const std::lock_guard lock(mutex_);
        stopping_ = true;
        changed_.notify_all();
    }
    thread_.join();
}

bool VideoPipeline::size_fits(const Picture& p) const {
    return p.width >= 32 && p.height >= 16 && p.width % 2 == 0 && p.height % 2 == 0 && p.stride >= p.width * 4 &&
           p.pixels.size() >= uint64_t{p.stride} * p.height && p.width <= target_->max_width &&
           p.height <= target_->max_height;
}

void VideoPipeline::submit(Picture picture) {
    std::optional<Picture> replaced;  // released after the lock
    const std::lock_guard lock(mutex_);
    if (!target_ || !streaming_) return;
    wrong_size_ = !size_fits(picture);
    if (wrong_size_) return;
    if (target_->every > 1) {
        // By time instead of counting, so that a picture SteamVR leaves out does not add to the gap.
        const uint64_t interval = 1'000'000'000 / std::max(target_->fps, 1u);
        const uint64_t since = picture.render_time_ns - taken_at_;
        if (since < interval - interval / (2 * target_->every)) return;
        taken_at_ = picture.render_time_ns;
    }
    if (next_) {
        ++measured_.skipped;
        if (gate_.unsent() && !encoding_) bitrate_.frame_skipped();
        else if (!encoding_ && !gate_.open(now_ns())) gate_.frame_skipped();
    }
    replaced = std::exchange(next_, std::move(picture));
    changed_.notify_all();
}

void VideoPipeline::set_phone(VideoTarget target) {
    std::optional<Picture> old;
    const std::lock_guard lock(mutex_);
    if (!target_ || target_->sender != target.sender) {
        ++session_;
        streaming_ = false;
        phone_max_kbps_ = 0;
        gate_.reset();
        dropped_total_.reset();
        last_sent_at_ = 0;
        encoder_name_.clear();  // the encoder of the phone before
    }
    target_ = std::move(target);
    old = std::exchange(next_, std::nullopt);
    wrong_size_ = false;
    ++generation_;
    changed_.notify_all();
}

void VideoPipeline::phone_gone() {
    std::optional<Picture> old;
    const std::lock_guard lock(mutex_);
    target_.reset();
    streaming_ = false;
    last_sent_at_ = 0;
    encoder_name_.clear();
    old = std::exchange(next_, std::nullopt);
    gate_.reset();
    ++session_;
    ++generation_;
    changed_.notify_all();
}

void VideoPipeline::set_streaming(bool on) {
    std::optional<Picture> old;
    const std::lock_guard lock(mutex_);
    if (!target_) return;
    streaming_ = on;
    if (!on) old = std::exchange(next_, std::nullopt);
    ++generation_;
    changed_.notify_all();
}

void VideoPipeline::set_max_bitrate(uint32_t kbps) {
    const std::lock_guard lock(mutex_);
    phone_max_kbps_ = std::clamp(kbps, 1000u, 200000u);
    bitrate_.set_max(phone_max_kbps_);
}

void VideoPipeline::request_keyframe(uint32_t stream) {
    const std::lock_guard lock(mutex_);
    // A newer stream started with a keyframe anyway.
    if (stream == stream_ || stream == 0) keyframes_.request();
}

void VideoPipeline::phone_stats(const protocol::VideoStats& stats) {
    const std::lock_guard lock(mutex_);
    const auto render_time = gate_.answered(stats.frame);
    if (dropped_total_ && stats.dropped_total > *dropped_total_) {
        measured_.dropped += stats.dropped_total - *dropped_total_;
        if (stats.decoded_ns == 0) bitrate_.phone_dropped();
    }
    dropped_total_ = stats.dropped_total;
    if (render_time) {
        // More than 10 s is no latency. The phone's numbers may be anything.
        const auto since = [&](uint64_t t) {
            return t > *render_time && t - *render_time < 10'000 * kMs ? t - *render_time : 0;
        };
        if (const uint64_t d = since(stats.received_ns)) measured_.arrival_ns += d, ++measured_.arrivals;
        if (const uint64_t d = since(stats.decoded_ns)) measured_.decoded_ns += d, ++measured_.decodes;
        if (const uint64_t d = since(stats.displayed_ns)) measured_.display_ns += d, ++measured_.displays;
    }
    changed_.notify_all();
}

VideoPipeline::State VideoPipeline::state() const {
    const std::lock_guard lock(mutex_);
    State s;
    s.streaming = streaming_;
    s.flowing = streaming_ && last_sent_at_ != 0 && now_ns() - last_sent_at_ < 1000 * kMs;
    s.wrong_size = wrong_size_;
    s.encoder = encoder_name_;
    s.encoder_problem = encoder_problem_;
    return s;
}

void VideoMeasurements::add(const VideoMeasurements& m) {
    frames += m.frames, skipped += m.skipped, keyframes += m.keyframes, dropped += m.dropped;
    bytes += m.bytes, send_ns += m.send_ns, encode_ns += m.encode_ns;
    arrival_ns += m.arrival_ns, decoded_ns += m.decoded_ns, display_ns += m.display_ns;
    arrivals += m.arrivals, decodes += m.decodes, displays += m.displays;
    at_once = m.at_once;
}

VideoMeasurements VideoPipeline::take_measurements() {
    const std::lock_guard lock(mutex_);
    measured_.at_once = static_cast<uint32_t>(gate_.limit());
    return std::exchange(measured_, {});
}

uint32_t VideoPipeline::highest_rate(const VideoSettings& s) const {
    if (phone_max_kbps_ != 0) return phone_max_kbps_;
    return config_.bitrate_kbps != 0 ? config_.bitrate_kbps : default_bitrate_kbps(s.width, s.height, s.fps, s.codec);
}

bool VideoPipeline::encodes_h265(uint32_t width, uint32_t height, uint32_t fps) {
    const std::lock_guard lock(tried_mutex_);
    const auto [tried, first] = tried_h265_.try_emplace({width, height, fps}, false);
    if (first) {
        std::string error;
        tried->second = choose_encoder({.width = width, .height = height, .fps = fps,
                                        .vaapi_device = config_.vaapi_device}, protocol::kCodecH265, 0, error) != nullptr;
    }
    return tried->second;
}

std::unique_ptr<VideoEncoder> VideoPipeline::choose_encoder(VideoSettings settings, uint32_t codecs,
                                                            uint32_t fixed_kbps, std::string& error) const {
    const auto make = [&](VideoCodec codec, VideoBackend backend) {
        settings.codec = codec;
        settings.backend = backend;
        settings.bitrate_kbps =
            fixed_kbps != 0 ? fixed_kbps : default_bitrate_kbps(settings.width, settings.height, settings.fps, codec);
        return factory_(settings, error);
    };
    // H.265 saves bits, but only hardware is fast enough for it.
    if ((codecs & protocol::kCodecH265) != 0 && config_.codec != CodecChoice::H264) {
        for (const VideoBackend backend : {VideoBackend::Nvenc, VideoBackend::Vaapi, VideoBackend::Amf, VideoBackend::Qsv}) {
            if (config_.encoder != VideoBackend::Auto && config_.encoder != backend) continue;
            if (auto encoder = make(VideoCodec::H265, backend)) return encoder;
        }
    }
    if ((codecs & protocol::kCodecH264) == 0) {
        error = "the phone does not decode H.264, and this PC has no hardware encoder for H.265";
        return nullptr;
    }
    if (config_.codec == CodecChoice::H265)
        log("H.265 needs a phone that decodes it and a hardware encoder. Using H.264.");
    return make(VideoCodec::H264, config_.encoder);
}

void VideoPipeline::run() {
    // Of the encoder and the stream that exist now. They belong to this thread.
    std::unique_ptr<VideoEncoder> encoder;
    uint64_t encoder_session = 0;
    uint32_t encoder_codecs = 0;
    uint64_t stream_generation = 0;
    uint32_t frame_number = 0;
    uint64_t retry_at = 0;

    std::unique_lock lock(mutex_);
    for (;;) {
        if (stopping_) return;
        const uint64_t started = now_ns();
        if (!target_ || !streaming_ || !next_ || started < retry_at || !gate_.open(started)) {
            // The gate and retry_at also open by time alone.
            if (next_) changed_.wait_for(lock, 10ms);
            else changed_.wait(lock);
            continue;
        }

        Picture picture = std::move(*next_);
        next_.reset();
        const VideoTarget target = *target_;
        const uint64_t generation = generation_, session = session_;
        gate_.encoding();
        encoding_ = true;

        const bool same_format = encoder && encoder_session == session && encoder_codecs == target.codecs &&
                                 encoder->settings().width == picture.width &&
                                 encoder->settings().height == picture.height && encoder->settings().fps == target.fps;
        const bool new_rate = same_format && bitrate_.change_due(started);
        const uint32_t rate = bitrate_.wanted();
        const uint32_t fixed_rate = phone_max_kbps_ != 0 ? phone_max_kbps_ : config_.bitrate_kbps;
        const bool lost = gate_.take_keyframe();
        bool new_stream = !same_format || generation != stream_generation;
        const bool keyframe_due = lost || keyframes_.due(started);
        lock.unlock();

        std::string error;
        bool new_encoder = false;
        if (!same_format) {
            encoder = choose_encoder({.width = picture.width, .height = picture.height, .fps = target.fps,
                                      .vaapi_device = config_.vaapi_device}, target.codecs, fixed_rate, error);
            new_encoder = encoder != nullptr;
        } else if (new_rate) {
            VideoSettings settings = encoder->settings();
            settings.bitrate_kbps = rate;
            if (auto made = factory_(settings, error)) {
                encoder = std::move(made);
                new_encoder = new_stream = true;
            } else {
                log("Cannot change the bitrate: %s", error.c_str());  // the old encoder still works
            }
        }
        const bool keyframe = new_stream || keyframe_due;
        EncodedFrame encoded;
        bool ok = encoder && encoder->encode(picture.pixels, picture.stride, keyframe, encoded, error);
        if (ok && (encoded.data.empty() || encoded.data.size() > protocol::kMaxFrameSize)) {
            ok = false;
            error = "the encoder returned a frame of " + std::to_string(encoded.data.size()) + " bytes";
        }
        picture.hold.reset();  // SteamVR may draw into it again while the frame is being sent
        const uint64_t finished = now_ns();

        lock.lock();
        encoding_ = false;
        if (!ok) {
            if (error.empty()) error = "unknown problem";
            if (encoder_problem_ != error) log("Cannot encode video: %s", error.c_str());
            encoder_problem_ = error;
            encoder_name_.clear();
            encoder.reset();
            if (session == session_) gate_.cancelled();
            retry_at = finished + 2000 * kMs;
            continue;
        }
        encoder_problem_.clear();
        const VideoSettings& settings = encoder->settings();
        if (new_encoder) {
            encoder_session = session;
            encoder_codecs = target.codecs;
            char text[128];
            std::snprintf(text, sizeof text, "%s, %ux%u at %u fps, %.1f Mbit/s", encoder->name(), settings.width,
                          settings.height, settings.fps, settings.bitrate_kbps / 1000.0);
            encoder_name_ = text;
            if (!same_format) bitrate_ = BitrateController(settings.bitrate_kbps);
            bitrate_.started(finished, settings.bitrate_kbps);
            bitrate_.set_max(highest_rate(settings));  // the phone may have asked for another one meanwhile
        } else if (new_rate) {
            bitrate_.started(finished, settings.bitrate_kbps);
        }
        if (generation != generation_) {
            // The stream ended while this frame was encoded. The next one starts with a keyframe.
            if (session == session_) gate_.cancelled();
            continue;
        }
        stream_generation = generation;
        if (keyframe) keyframes_.made(finished);

        Sender::Frame out;
        if (new_stream) {
            ++stream_;
            const auto header = encoder->codec_config();
            out.config = protocol::VideoConfig{.stream = stream_,
                                               .codec = static_cast<protocol::Codec>(settings.codec),
                                               .width = static_cast<uint16_t>(settings.width),
                                               .height = static_cast<uint16_t>(settings.height),
                                               .fps = static_cast<uint16_t>(settings.fps),
                                               .bitrate_kbps = settings.bitrate_kbps,
                                               .codec_config = {header.begin(), header.end()}};
        }
        const uint32_t number = ++frame_number;
        out.stream = stream_;
        out.frame = number;
        out.keyframe = encoded.keyframe;
        out.render_time_ns = picture.render_time_ns;
        out.head_orientation = picture.head_orientation;
        out.data = std::move(encoded.data);
        out.on_sent = [this, session, generation, number, bytes = out.data.size(), key = out.keyframe,
                       render_time = picture.render_time_ns, encode_ns = finished - started,
                       frame_ns = 1'000'000'000ULL / std::max(target.fps, 1u)](uint64_t send_ns) {
            const std::lock_guard sent_lock(mutex_);
            if (session != session_) return;
            const uint64_t now = now_ns();
            ++measured_.frames;
            measured_.keyframes += key;
            measured_.bytes += bytes;
            measured_.send_ns += send_ns;
            measured_.encode_ns += encode_ns;
            last_sent_at_ = now;
            if (generation == generation_) {
                gate_.sent(number, render_time, now);
                bitrate_.frame_sent(send_ns, frame_ns);
            } else {
                gate_.cancelled();
            }
            changed_.notify_all();
        };
        if (!target.sender->send_frame(std::move(out))) {
            // The connection is over. If not, a frame is missing now, so start again with a keyframe.
            gate_.cancelled();
            ++generation_;
        }
    }
}

}  // namespace ocl::server
