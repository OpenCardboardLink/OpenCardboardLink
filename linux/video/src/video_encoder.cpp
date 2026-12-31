#include "ocl/video_encoder.h"

#ifndef _WIN32
#include <unistd.h>
#endif

#include <algorithm>
#include <array>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cstring>
#include <mutex>
#include <thread>
#include <utility>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/hwcontext.h>
#include <libavutil/log.h>
#include <libavutil/opt.h>
}

#include "color.h"
#include "h26x.h"
#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl {
namespace {

constexpr uint32_t kMinSide = 64, kMaxSide = 8192, kMaxFps = 240;
constexpr uint32_t kMinKbps = 100, kMaxKbps = 1'000'000;
constexpr int kMaxSoftwareThreads = 8;  // each is one slice, and more slices cost quality

// ---- FFmpeg's log ----

/** While a backend is tried, its first error explains the failure and nothing is logged. */
thread_local std::string* first_error = nullptr;

/** False if the same message was logged in the last ten seconds, since some come with every frame. */
bool may_log(const char* format) {
    struct Seen {
        const char* format = nullptr;
        uint64_t at = 0;
    };
    static std::mutex mutex;
    static std::array<Seen, 16> seen;
    const std::lock_guard lock(mutex);
    const uint64_t now = now_ns();
    Seen* oldest = &seen[0];
    for (Seen& entry : seen) {
        if (entry.format == format) {
            if (now - entry.at < 10'000'000'000ULL) return false;
            oldest = &entry;
            break;
        }
        if (entry.at < oldest->at) oldest = &entry;
    }
    *oldest = {format, now};
    return true;
}

[[gnu::format(OCL_PRINTF, 3, 0)]] void on_ffmpeg_log(void*, int level, const char* format, va_list args) {
    level &= 0xFF;  // the rest is a color
    if (level > AV_LOG_WARNING) return;
    const bool probing = first_error != nullptr;
    if (probing ? level > AV_LOG_ERROR || !first_error->empty() : !may_log(format)) return;
    char line[400];
    std::vsnprintf(line, sizeof line, format, args);
    size_t size = std::strlen(line);
    while (size > 0 && (line[size - 1] == '\n' || line[size - 1] == '.')) line[--size] = 0;
    if (size == 0) return;
    if (probing) {
        *first_error = line;
    } else {
        log("ffmpeg: %s", line);
    }
}

std::string describe(int code) {
    char text[AV_ERROR_MAX_STRING_SIZE] = {};
    av_strerror(code, text, sizeof text);
    return text;
}

// ---- Handles ----

struct Free {
    void operator()(AVCodecContext* p) const { avcodec_free_context(&p); }
    void operator()(AVFrame* p) const { av_frame_free(&p); }
    void operator()(AVPacket* p) const { av_packet_free(&p); }
    void operator()(AVBufferRef* p) const { av_buffer_unref(&p); }
};
template <class T>
using Handle = std::unique_ptr<T, Free>;

struct Options {
    AVDictionary* dictionary = nullptr;
    Options() = default;
    Options(const Options&) = delete;
    Options& operator=(const Options&) = delete;
    ~Options() { av_dict_free(&dictionary); }
    void set(const char* key, const char* value) { av_dict_set(&dictionary, key, value, 0); }
    void set(const char* key, int64_t value) { av_dict_set_int(&dictionary, key, value, 0); }
};

// ---- Encoder ----

enum class Kind { Nvenc, Vaapi, Amf, Qsv, X264, X265, OpenH264 };

struct Candidate {
    Kind kind;
    const char* name;
    std::string device = {};
    bool low_power = false;
};

VideoBackend backend_of(Kind kind) {
    if (kind == Kind::Nvenc) return VideoBackend::Nvenc;
    if (kind == Kind::Amf) return VideoBackend::Amf;
    if (kind == Kind::Qsv) return VideoBackend::Qsv;
    return kind == Kind::Vaapi ? VideoBackend::Vaapi : VideoBackend::Software;
}

class FfmpegEncoder final : public VideoEncoder {
public:
    FfmpegEncoder(const VideoSettings& settings, const Candidate& candidate)
        : settings_(settings), kind_(candidate.kind), name_(candidate.name) {
        settings_.backend = backend_of(kind_);
        settings_.vaapi_device = candidate.device;
    }

    bool open(bool low_power, std::string& error);

    /** Encodes two pictures: the first gives the codec configuration, both prove that each one comes out at once. */
    bool probe(std::string& error);

    bool encode(std::span<const uint8_t> rgba, uint32_t stride, bool keyframe, EncodedFrame& out,
                std::string& error) override;
    std::span<const uint8_t> codec_config() const override { return codec_config_; }
    const VideoSettings& settings() const override { return settings_; }
    const char* name() const override { return name_; }

private:
    bool open_vaapi(std::string& error);
    void set_options(Options& options, const video::Level& level, bool low_power);
    bool fail(std::string& error, const char* what, int code) const {
        error = std::string(what) + ": " + describe(code);
        return false;
    }

    VideoSettings settings_;
    Kind kind_;
    const char* name_;
    Handle<AVBufferRef> device_, surfaces_;
    Handle<AVCodecContext> context_;
    Handle<AVFrame> picture_;  // NV12 or YUV420P in ordinary memory
    Handle<AVPacket> packet_;
    std::vector<uint8_t> codec_config_;
    int64_t next_pts_ = 0;
    bool started_ = false;  // the first picture after probing is a keyframe
};

void FfmpegEncoder::set_options(Options& options, const video::Level& level, bool low_power) {
    AVCodecContext& c = *context_;
    const bool h264 = settings_.codec == VideoCodec::H264;
    c.profile = h264 ? AV_PROFILE_H264_HIGH : AV_PROFILE_HEVC_MAIN;
    c.gop_size = INT_MAX;
    c.max_b_frames = 0;
    c.refs = 1;
    options.set("level", level.idc);
    if (!h264 && kind_ != Kind::X265) options.set("tier", level.high_tier ? "high" : "main");

    switch (kind_) {
        case Kind::Nvenc:
            c.refs = 0;  // unset: 1 is refused by GPUs that cannot choose the number. dpb_size does the same.
            options.set("dpb_size", 1);
            options.set("profile", h264 ? "high" : "main");
            options.set("preset", "p4");
            options.set("tune", "ull");
            options.set("rc", "cbr");
            options.set("multipass", "qres");  // finds the right quantizer for so small a buffer
            options.set("spatial-aq", 1);
            options.set("delay", int64_t{0});
            options.set("zerolatency", 1);
            options.set("forced-idr", 1);
            options.set("no-scenecut", 1);
            if (h264) options.set("coder", "cabac");
            break;
        case Kind::Vaapi:
            // rc_mode stays automatic: equal bit_rate and rc_max_rate mean CBR, or VBR if the driver has no CBR.
            options.set("async_depth", 1);
            options.set("low_power", low_power);
            if (h264) {
                options.set("coder", "cabac");
                options.set("sei", int64_t{0});  // nothing here needs buffering periods
            }
            break;
        // The next two are for Windows and were never run on such a GPU.
        case Kind::Amf:
            c.refs = 0;  // unset: its own names and limits
            options.set("usage", "ultralowlatency");
            options.set("profile", h264 ? "high" : "main");
            options.set("quality", "balanced");
            options.set("rc", "cbr");
            options.set("enforce_hrd", 1);
            options.set("filler_data", int64_t{0});
            options.set("preanalysis", int64_t{0});
            if (h264) options.set("coder", "cabac");
            break;
        case Kind::Qsv:
            options.set("level", nullptr);  // it takes other numbers, and finds the level by itself
            options.set("tier", nullptr);
            options.set("preset", "faster");
            options.set("profile", h264 ? "high" : "main");
            options.set("async_depth", 1);
            options.set("low_delay_brc", 1);
            options.set("look_ahead", int64_t{0});
            options.set("forced_idr", 1);
            options.set("scenario", "displayremoting");
            break;
        case Kind::X264:
            options.set("profile", "high");
            options.set("preset", "superfast");  // veryfast looked no better in measurements and was slower
            options.set("tune", "zerolatency");  // no lookahead, and threads work on slices of one frame
            options.set("forced-idr", 1);
            options.set("x264-params", "scenecut=0:weightp=0");
            break;
        case Kind::X265:
            // x265 chooses the level itself. repeat-headers puts VPS, SPS and PPS in front of each keyframe.
            options.set("level", nullptr);
            options.set("preset", "ultrafast");
            options.set("tune", "zerolatency");
            options.set("forced-idr", 1);
            options.set("x265-params",
                        "repeat-headers=1:annexb=1:info=0:scenecut=0:open-gop=0:keyint=-1:log-level=error");
            break;
        case Kind::OpenH264:
            c.gop_size = 0;  // means "no periodic keyframes" there
            c.slices = c.thread_count;
            options.set("rc_mode", "bitrate");
            options.set("allow_skip_frames", int64_t{0});
            options.set("coder", "cabac");
            break;
    }
}

bool FfmpegEncoder::open_vaapi(std::string& error) {
    AVBufferRef* device = nullptr;
    int code = av_hwdevice_ctx_create(&device, AV_HWDEVICE_TYPE_VAAPI, settings_.vaapi_device.c_str(), nullptr, 0);
    if (code < 0) return fail(error, "cannot open the VAAPI device", code);
    device_.reset(device);
    surfaces_.reset(av_hwframe_ctx_alloc(device));
    if (!surfaces_) return fail(error, "cannot allocate surfaces", AVERROR(ENOMEM));
    auto& frames = *reinterpret_cast<AVHWFramesContext*>(surfaces_->data);
    frames.format = AV_PIX_FMT_VAAPI;
    frames.sw_format = AV_PIX_FMT_NV12;
    frames.width = static_cast<int>(settings_.width);
    frames.height = static_cast<int>(settings_.height);
    frames.initial_pool_size = 4;
    code = av_hwframe_ctx_init(surfaces_.get());
    if (code < 0) return fail(error, "cannot create NV12 surfaces", code);
    context_->hw_frames_ctx = av_buffer_ref(surfaces_.get());
    if (!context_->hw_frames_ctx) return fail(error, "cannot reference surfaces", AVERROR(ENOMEM));
    context_->pix_fmt = AV_PIX_FMT_VAAPI;
    return true;
}

bool FfmpegEncoder::open(bool low_power, std::string& error) {
    const AVCodec* codec = avcodec_find_encoder_by_name(name_);
    if (!codec) {
        error = "not part of this FFmpeg";
        return false;
    }
    const uint32_t peak_kbps = settings_.bitrate_kbps + (kind_ == Kind::X264 ? settings_.bitrate_kbps / 2 : 0);
    const auto level = video::find_level(settings_.codec, settings_.width, settings_.height, settings_.fps, peak_kbps);
    if (!level) {
        error = "no level of the video format allows this size, frame rate and bitrate";
        return false;
    }
    context_.reset(avcodec_alloc_context3(codec));
    packet_.reset(av_packet_alloc());
    if (!context_ || !packet_) return fail(error, "cannot create the encoder", AVERROR(ENOMEM));

    // NV12 for NVENC too, though it takes RGB: it would convert to BT.601, and phones that ignore the signaled matrix
    // would show wrong colors. The upload would also be 2.7 times larger, and our conversion is cheap.
    const AVPixelFormat format =
        kind_ == Kind::X265 || kind_ == Kind::OpenH264 ? AV_PIX_FMT_YUV420P : AV_PIX_FMT_NV12;
    AVCodecContext& c = *context_;
    c.width = static_cast<int>(settings_.width);
    c.height = static_cast<int>(settings_.height);
    c.time_base = {1, static_cast<int>(settings_.fps)};
    c.framerate = {static_cast<int>(settings_.fps), 1};
    c.sample_aspect_ratio = {1, 1};
    c.pix_fmt = format;
    c.color_range = AVCOL_RANGE_MPEG;
    c.colorspace = AVCOL_SPC_BT709;
    c.color_primaries = AVCOL_PRI_BT709;
    // The pixels are sRGB, but decoders treat video as BT.709 without converting, which is what we want.
    c.color_trc = AVCOL_TRC_BT709;
    c.chroma_sample_location = AVCHROMA_LOC_CENTER;
    c.bit_rate = int64_t{settings_.bitrate_kbps} * 1000;
    c.rc_max_rate = c.bit_rate;
    // No frame may be larger than 1.5 average ones, so none keeps the USB link busy for long.
    c.rc_buffer_size = static_cast<int>(c.bit_rate * 3 / (2 * int64_t{settings_.fps}));
    if (backend_of(kind_) == VideoBackend::Software) {
        c.thread_count = std::clamp(static_cast<int>(std::thread::hardware_concurrency()), 1, kMaxSoftwareThreads);
        c.thread_type = FF_THREAD_SLICE;
    }
    if (kind_ == Kind::X264 || kind_ == Kind::X265) {
        // The limit per frame stays, the average still follows bit_rate. With both equal, x264 leaves half of the
        // bitrate unused with so small a buffer (measured: 3 dB worse at 20 Mbit/s).
        c.rc_max_rate = c.bit_rate * 3 / 2;
    }
    if (kind_ == Kind::X265) c.thread_count = 1;  // that is frames at once; it has its own threads for rows
    if (kind_ == Kind::Vaapi && !open_vaapi(error)) return false;

    Options options;
    set_options(options, *level, low_power);
    int code = avcodec_open2(context_.get(), codec, &options.dictionary);
    if (code < 0) return fail(error, "cannot start", code);

    picture_.reset(av_frame_alloc());
    if (!picture_) return fail(error, "cannot allocate a picture", AVERROR(ENOMEM));
    picture_->format = format;
    picture_->width = c.width;
    picture_->height = c.height;
    code = av_frame_get_buffer(picture_.get(), 0);
    return code >= 0 || fail(error, "cannot allocate a picture", code);
}

bool FfmpegEncoder::probe(std::string& error) {
    const uint32_t width = settings_.width, height = settings_.height;
    std::vector<uint8_t> rgba(size_t{width} * height * 4);
    for (uint32_t y = 0; y < height; ++y) {
        for (uint32_t x = 0; x < width; ++x) {
            uint8_t* p = &rgba[(size_t{y} * width + x) * 4];
            p[0] = static_cast<uint8_t>(x * 255 / width);
            p[1] = static_cast<uint8_t>(y * 255 / height);
            p[2] = static_cast<uint8_t>((x ^ y) & 0x40);
        }
    }
    EncodedFrame frame;
    if (!encode(rgba, width * 4, true, frame, error)) return false;
    if (!frame.keyframe || codec_config_.empty()) {
        error = "the first frame is not a keyframe with its parameter sets";
        return false;
    }
    if (!encode(rgba, width * 4, false, frame, error)) return false;
    started_ = false;
    return true;
}

bool FfmpegEncoder::encode(std::span<const uint8_t> rgba, uint32_t stride, bool keyframe, EncodedFrame& out,
                           std::string& error) {
    out.data.clear();
    out.keyframe = false;
    const uint32_t width = settings_.width, height = settings_.height;
    if (stride < width * 4 || rgba.size() < uint64_t{stride} * (height - 1) + width * 4) {
        error = "the picture is smaller than " + std::to_string(width) + "x" + std::to_string(height);
        return false;
    }

    if (!av_frame_is_writable(picture_.get())) {  // the encoder still reads it
        const AVPixelFormat format = static_cast<AVPixelFormat>(picture_->format);
        av_frame_unref(picture_.get());
        picture_->format = format;
        picture_->width = static_cast<int>(width);
        picture_->height = static_cast<int>(height);
        const int code = av_frame_get_buffer(picture_.get(), 0);
        if (code < 0) return fail(error, "cannot allocate a picture", code);
    }
    video::rgba_to_yuv420(rgba.data(), stride, width, height,
                          {picture_->data[0], picture_->data[1], picture_->data[2], picture_->linesize[0],
                           picture_->linesize[1]});

    AVFrame* input = picture_.get();
    Handle<AVFrame> surface;
    if (surfaces_) {
        surface.reset(av_frame_alloc());
        int code = surface ? av_hwframe_get_buffer(surfaces_.get(), surface.get(), 0) : AVERROR(ENOMEM);
        if (code >= 0) code = av_hwframe_transfer_data(surface.get(), picture_.get(), 0);
        if (code < 0) return fail(error, "cannot upload the picture", code);
        input = surface.get();
    }
    input->pts = next_pts_++;
    input->pict_type = keyframe || !started_ ? AV_PICTURE_TYPE_I : AV_PICTURE_TYPE_NONE;
    input->color_range = context_->color_range;
    input->colorspace = context_->colorspace;
    input->color_primaries = context_->color_primaries;
    input->color_trc = context_->color_trc;
    input->chroma_location = context_->chroma_sample_location;

    int code = avcodec_send_frame(context_.get(), input);
    if (code < 0) return fail(error, "cannot encode", code);
    code = avcodec_receive_packet(context_.get(), packet_.get());
    // AMF and QSV may say "not yet" while the GPU still works on the picture.
    const uint64_t give_up = now_ns() + 100'000'000;
    while (code == AVERROR(EAGAIN) && (kind_ == Kind::Amf || kind_ == Kind::Qsv) && now_ns() < give_up) {
        std::this_thread::sleep_for(std::chrono::microseconds(500));
        code = avcodec_receive_packet(context_.get(), packet_.get());
    }
    if (code == AVERROR(EAGAIN)) {
        error = "the encoder holds frames back";
        return false;
    }
    if (code < 0) return fail(error, "cannot encode", code);
    started_ = true;

    const std::span<const uint8_t> data(packet_->data, static_cast<size_t>(std::max(packet_->size, 0)));
    video::Rewritten result = video::rewrite_access_unit(settings_.codec, data, out.data);
    av_packet_unref(packet_.get());
    if (!result.has_picture) {
        error = "the encoder returned no picture";
        return false;
    }
    out.keyframe = result.keyframe;
    if (!result.parameter_sets.empty()) {
        codec_config_ = std::move(result.parameter_sets);
    } else if (result.keyframe) {
        if (codec_config_.empty() && context_->extradata_size > 0) {
            std::vector<uint8_t> ignored;
            codec_config_ = video::rewrite_access_unit(
                                settings_.codec, {context_->extradata, static_cast<size_t>(context_->extradata_size)},
                                ignored)
                                .parameter_sets;
        }
        out.data.insert(out.data.begin(), codec_config_.begin(), codec_config_.end());
    }
    return true;
}

// ---- Choosing one ----

/** Empty if fine. */
std::string check(const VideoSettings& s) {
    if (s.codec != VideoCodec::H264 && s.codec != VideoCodec::H265) return "unknown video codec";
    if (s.width % 2 || s.height % 2) return "the video size must be even";
    if (s.width < kMinSide || s.height < kMinSide || s.width > kMaxSide || s.height > kMaxSide) {
        return "the video size must be between " + std::to_string(kMinSide) + " and " + std::to_string(kMaxSide);
    }
    if (s.fps == 0 || s.fps > kMaxFps) return "the frame rate must be between 1 and " + std::to_string(kMaxFps);
    if (s.bitrate_kbps < kMinKbps || s.bitrate_kbps > kMaxKbps) {
        return "the bitrate must be between " + std::to_string(kMinKbps) + " and " + std::to_string(kMaxKbps) +
               " kbit/s";
    }
    return {};
}

#ifndef _WIN32
void add_vaapi(const VideoSettings& settings, const char* name, std::vector<Candidate>& out, std::string& problems) {
    std::vector<std::string> nodes;
    if (!settings.vaapi_device.empty()) {
        nodes.push_back(settings.vaapi_device);
    } else {
        for (int i = 128; i < 192; ++i) {
            std::string node = "/dev/dri/renderD" + std::to_string(i);
            if (access(node.c_str(), F_OK) == 0) nodes.push_back(std::move(node));
        }
        if (nodes.empty()) problems += std::string("; ") + name + ": no /dev/dri/renderD* device";
    }
    for (const std::string& node : nodes) {
        if (access(node.c_str(), R_OK | W_OK) != 0) {
            problems += std::string("; ") + name + ": cannot open " + node + ": " + std::strerror(errno);
            if (errno == EACCES) problems += " (is the user in the group that owns it?)";
            continue;
        }
        out.push_back({Kind::Vaapi, name, node, false});
        out.push_back({Kind::Vaapi, name, node, true});  // all that newer Intel GPUs have
    }
}
#endif

std::unique_ptr<VideoEncoder> try_candidate(const VideoSettings& settings, const Candidate& candidate,
                                            std::string& problem) {
    std::string cause;
    first_error = &cause;
    auto encoder = std::make_unique<FfmpegEncoder>(settings, candidate);
    const bool works = encoder->open(candidate.low_power, problem) && encoder->probe(problem);
    if (!works) encoder.reset();
    first_error = nullptr;
    if (!works && !cause.empty()) problem += " (" + cause + ")";
    return encoder;
}

}  // namespace

std::unique_ptr<VideoEncoder> make_video_encoder(const VideoSettings& settings, std::string& error) {
    static std::once_flag once;
    std::call_once(once, [] { av_log_set_callback(on_ffmpeg_log); });

    error = check(settings);
    if (!error.empty()) return nullptr;

    const bool h264 = settings.codec == VideoCodec::H264;
    const auto wanted = [&](VideoBackend backend) {
        return settings.backend == VideoBackend::Auto || settings.backend == backend;
    };
    std::vector<Candidate> candidates;
    std::string problems;
    if (wanted(VideoBackend::Nvenc)) candidates.push_back({Kind::Nvenc, h264 ? "h264_nvenc" : "hevc_nvenc"});
#ifdef _WIN32
    if (wanted(VideoBackend::Amf)) candidates.push_back({Kind::Amf, h264 ? "h264_amf" : "hevc_amf"});
    if (wanted(VideoBackend::Qsv)) candidates.push_back({Kind::Qsv, h264 ? "h264_qsv" : "hevc_qsv"});
#else
    if (wanted(VideoBackend::Vaapi)) add_vaapi(settings, h264 ? "h264_vaapi" : "hevc_vaapi", candidates, problems);
#endif
    if (wanted(VideoBackend::Software)) {
        if (h264) {
            candidates.push_back({Kind::X264, "libx264"});
            candidates.push_back({Kind::OpenH264, "libopenh264"});
        } else {
            candidates.push_back({Kind::X265, "libx265"});
        }
    }
    for (const Candidate& candidate : candidates) {
        std::string problem;
        if (auto encoder = try_candidate(settings, candidate, problem)) {
            if (settings.backend == VideoBackend::Auto && candidate.kind != Kind::Nvenc && !problems.empty()) {
                log("video: using %s. Not usable: %s", candidate.name, problems.c_str() + 2);
            }
            if (candidate.kind == Kind::OpenH264) {
                log("video: libopenh264 cannot limit the size of single frames. An FFmpeg with libx264 is better.");
            }
            return encoder;
        }
        problems += std::string("; ") + candidate.name;
        if (!candidate.device.empty()) problems += " on " + candidate.device;
        if (candidate.low_power) problems += " (low power)";
        problems += ": " + problem;
    }
    error = "no video encoder works: " + (problems.empty() ? std::string("unknown backend") : problems.substr(2));
    return nullptr;
}

}  // namespace ocl
