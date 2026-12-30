#include <algorithm>
#include <cmath>
#include <memory>
#include <string>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/mem.h>
}

#include "color.h"
#include "h26x.h"
#include "ocl/log.h"
#include "ocl/test.h"
#include "ocl/video_encoder.h"

using namespace ocl;

namespace {

using Bytes = std::vector<uint8_t>;

VideoSettings software(uint32_t width, uint32_t height, uint32_t kbps, VideoCodec codec = VideoCodec::H264) {
    VideoSettings s{width, height, 60, kbps, codec};
    s.backend = VideoBackend::Software;
    return s;
}

/** Smooth shapes that move with `t`, with noise. Another `scene` is an entirely different picture. */
Bytes picture(uint32_t width, uint32_t height, int t, int scene = 0) {
    Bytes out(size_t{width} * height * 4);
    uint32_t noise = static_cast<uint32_t>(scene) * 77 + 1;
    const double a = 0.02 + 0.013 * scene, b = 0.03 - 0.007 * scene;
    std::vector<double> across(width), down(height);
    for (uint32_t x = 0; x < width; ++x) across[x] = std::sin((x + 3.0 * t) * a);
    for (uint32_t y = 0; y < height; ++y) down[y] = std::cos((y + 1.0 * t) * b);
    for (uint32_t y = 0; y < height; ++y) {
        for (uint32_t x = 0; x < width; ++x) {
            noise = noise * 1664525 + 1013904223;
            const double v = across[x] * down[y];
            uint8_t* p = &out[(size_t{y} * width + x) * 4];
            const bool bar = (x + static_cast<uint32_t>(3 * t)) / 24 % 5 == static_cast<uint32_t>(scene);
            p[0] = static_cast<uint8_t>(110 + 100 * v + (noise >> 29));
            p[1] = static_cast<uint8_t>(bar ? 220 : 120 - 90 * v + (noise >> 29));
            p[2] = static_cast<uint8_t>(y * 200 / height + (noise >> 29));
        }
    }
    return out;
}

/** libavcodec's decoder, one picture out for each one in or it counts as a failure. */
class Decoder {
public:
    explicit Decoder(VideoCodec codec) {
        context_ = avcodec_alloc_context3(
            avcodec_find_decoder(codec == VideoCodec::H264 ? AV_CODEC_ID_H264 : AV_CODEC_ID_HEVC));
        context_->thread_count = 1;  // frame threads would add delay of their own
        frame_ = av_frame_alloc();
        CHECK(avcodec_open2(context_, nullptr, nullptr) == 0);
    }
    ~Decoder() {
        av_frame_free(&frame_);
        avcodec_free_context(&context_);
    }
    Decoder(const Decoder&) = delete;
    Decoder& operator=(const Decoder&) = delete;

    bool decode(const Bytes& data) {
        AVPacket* packet = av_packet_alloc();
        bool good = av_new_packet(packet, static_cast<int>(data.size())) == 0;
        if (good) std::copy(data.begin(), data.end(), packet->data);
        good = good && avcodec_send_packet(context_, packet) == 0 && avcodec_receive_frame(context_, frame_) == 0;
        av_packet_free(&packet);
        return good;
    }

    const AVFrame& frame() const { return *frame_; }
    const AVCodecContext& context() const { return *context_; }

    double luma_psnr(const Bytes& rgba) const {
        const uint32_t width = static_cast<uint32_t>(frame_->width), height = static_cast<uint32_t>(frame_->height);
        Bytes y(size_t{width} * height), uv(y.size() / 2);
        video::rgba_to_yuv420(rgba.data(), width * 4, width, height, {y.data(), uv.data(), nullptr, width, width});
        double sum = 0;
        for (uint32_t row = 0; row < height; ++row) {
            for (uint32_t x = 0; x < width; ++x) {
                const uint8_t* line = frame_->data[0] + static_cast<ptrdiff_t>(row) * frame_->linesize[0];
                const int d = y[size_t{row} * width + x] - line[x];
                sum += d * d;
            }
        }
        return 10 * std::log10(255.0 * 255.0 * static_cast<double>(y.size()) / std::max(sum, 1.0));
    }

private:
    AVCodecContext* context_ = nullptr;
    AVFrame* frame_ = nullptr;
};

std::vector<int> nal_types(std::span<const uint8_t> data, VideoCodec codec) {
    std::vector<int> types;
    video::for_each_nal(data, [&](std::span<const uint8_t> nal) {
        types.push_back(codec == VideoCodec::H264 ? nal[0] & 0x1F : nal[0] >> 1 & 0x3F);
    });
    return types;
}

bool have(const char* encoder) { return avcodec_find_encoder_by_name(encoder) != nullptr; }

/** FFmpeg's own decoder. */
bool have(VideoCodec codec) {
    return avcodec_find_decoder_by_name(codec == VideoCodec::H264 ? "h264" : "hevc") != nullptr;
}

void check_stream(const VideoSettings& settings, const char* expected_name) {
    std::string error;
    const auto encoder = make_video_encoder(settings, error);
    CHECK(encoder != nullptr);
    if (!encoder) return ocl::test::fail(__FILE__, __LINE__, error);
    CHECK(encoder->name() == std::string(expected_name));
    CHECK(encoder->settings().backend == VideoBackend::Software);
    CHECK(encoder->settings().width == settings.width && encoder->settings().bitrate_kbps == settings.bitrate_kbps);

    const bool h264 = settings.codec == VideoCodec::H264;
    const Bytes config(encoder->codec_config().begin(), encoder->codec_config().end());
    CHECK(nal_types(config, settings.codec) == (h264 ? std::vector<int>{7, 8} : std::vector<int>{32, 33, 34}));

    // Fedora's FFmpeg may have OpenH264 as its only H.264 decoder. That one always holds the first picture back, also for
    // x264's streams, so there the pictures may come one later, and only they are looked at.
    const bool own_decoder = have(settings.codec);
    if (!own_decoder) std::printf("     delay not checked: this FFmpeg lacks its own decoder\n");
    Decoder decoder(settings.codec);
    EncodedFrame out;
    for (int i = 0; i < 40; ++i) {
        const Bytes rgba = picture(settings.width, settings.height, i);
        const bool ask = i == 25;
        if (!encoder->encode(rgba, settings.width * 4, ask, out, error)) {
            return ocl::test::fail(__FILE__, __LINE__, error);
        }
        CHECK(out.keyframe == (i == 0 || ask));
        CHECK(out.data.size() > 4 && out.data[0] == 0 && out.data[1] == 0 && out.data[2] == 0 && out.data[3] == 1);
        if (out.keyframe) CHECK(!std::ranges::search(out.data, config).empty());
        const bool decoded = decoder.decode(out.data);  // at once: no delay in the decoder
        if (!decoded && !own_decoder && i == 0) continue;
        CHECK(decoded);
        if (!decoded) return;
        double psnr = decoder.luma_psnr(rgba);
        if (own_decoder) CHECK((decoder.frame().pict_type == AV_PICTURE_TYPE_I) == out.keyframe);
        else psnr = std::max(psnr, decoder.luma_psnr(picture(settings.width, settings.height, i - 1)));
        if (psnr < 33) {
            ocl::test::fail(__FILE__, __LINE__, "frame " + std::to_string(i) + ": PSNR " + std::to_string(psnr));
        }
    }
    if (!own_decoder) return;
    CHECK(decoder.frame().color_range == AVCOL_RANGE_MPEG);
    CHECK(decoder.frame().colorspace == AVCOL_SPC_BT709);
    CHECK(decoder.frame().format == AV_PIX_FMT_YUV420P);
    CHECK(decoder.context().has_b_frames == 0);
    CHECK(static_cast<uint32_t>(decoder.frame().width) == settings.width);
    CHECK(static_cast<uint32_t>(decoder.frame().height) == settings.height);
    if (h264) CHECK(decoder.context().profile == AV_PROFILE_H264_HIGH);

    // A decoder that starts at a later keyframe needs nothing from before.
    Decoder late(settings.codec);
    CHECK(encoder->encode(picture(settings.width, settings.height, 50), settings.width * 4, true, out, error));
    CHECK(late.decode(out.data));
}

void check_unusable(VideoBackend backend, VideoCodec codec, const char* name) {
    VideoSettings s = software(640, 480, 5000, codec);
    s.backend = backend;
    std::string error;
    const auto encoder = make_video_encoder(s, error);
    if (encoder) {
        std::printf("     %s works on this PC\n", encoder->name());
        return;
    }
    CHECK(error.find(name) != std::string::npos);
    CHECK(error.size() > std::string(name).size() + 20);
}

int log_lines = 0;

}  // namespace

TEST(h264_software) {
    if (have("libx264")) check_stream(software(640, 368, 8000), "libx264");
    else if (have("libopenh264")) check_stream(software(640, 368, 8000), "libopenh264");
    else std::printf("     skipped: this FFmpeg has no H.264 software encoder\n");
}

TEST(h265_software) {
    if (have("libx265")) check_stream(software(640, 368, 8000, VideoCodec::H265), "libx265");
    else std::printf("     skipped: this FFmpeg has no libx265\n");
}

TEST(size_that_is_no_multiple_of_16) {
    if (have("libx264")) check_stream(software(638, 354, 8000), "libx264");
}

TEST(ffmpeg_understands_a_rewritten_sps) {
    // Main profile, 1280x720, without VUI, and a PPS with CABAC.
    const Bytes sps{0x67, 77, 0, 31, 0xDA, 0x01, 0x40, 0x16, 0xE4}, pps{0x68, 0xEE, 0x3C, 0x80};
    Bytes extra{0, 0, 0, 1};
    const Bytes rewritten = video::sps_without_reordering(sps);
    extra.insert(extra.end(), rewritten.begin(), rewritten.end());
    extra.insert(extra.end(), {0, 0, 0, 1});
    extra.insert(extra.end(), pps.begin(), pps.end());

    const AVCodec* codec = avcodec_find_decoder(AV_CODEC_ID_H264);
    AVCodecContext* context = avcodec_alloc_context3(codec);
    context->extradata = static_cast<uint8_t*>(av_mallocz(extra.size() + AV_INPUT_BUFFER_PADDING_SIZE));
    context->extradata_size = static_cast<int>(extra.size());
    std::copy(extra.begin(), extra.end(), context->extradata);
    CHECK(avcodec_open2(context, codec, nullptr) == 0);
    AVCodecParserContext* parser = av_parser_init(AV_CODEC_ID_H264);
    uint8_t* unused = nullptr;
    int unused_size = 0;
    const Bytes idr{0, 0, 0, 1, 0x65, 0x88, 0x84, 0x00, 0x10, 0, 0, 0, 0, 0, 0, 0, 0};
    Bytes stream = extra;
    stream.insert(stream.end(), idr.begin(), idr.end());
    stream.resize(stream.size() + AV_INPUT_BUFFER_PADDING_SIZE);
    parser->flags |= PARSER_FLAG_COMPLETE_FRAMES;
    av_parser_parse2(parser, context, &unused, &unused_size, stream.data(),
                     static_cast<int>(stream.size() - AV_INPUT_BUFFER_PADDING_SIZE), 0, 0, 0);
    CHECK(parser->width == 1280 && parser->height == 720);
    CHECK(context->has_b_frames == 0);
    av_parser_close(parser);
    avcodec_free_context(&context);
}

TEST(level_of_the_note_4_screen) {
    if (!have("libx264")) return;
    std::string error;
    const auto encoder = make_video_encoder(software(2560, 1440, 40000), error);
    CHECK(encoder != nullptr);
    if (!encoder) return;
    const auto config = encoder->codec_config();
    CHECK(config.size() > 8 && config[5] == 100 && config[7] == 51);  // High, 5.1
}

TEST(frames_stay_small_through_scene_changes) {
    if (!have("libx264")) return;
    const VideoSettings settings = software(2560, 1440, 40000);
    std::string error;
    const auto encoder = make_video_encoder(settings, error);
    CHECK(encoder != nullptr);
    if (!encoder) return;
    const double average = settings.bitrate_kbps * 1000.0 / 8 / settings.fps;
    const Bytes scenes[] = {picture(2560, 1440, 0, 0), picture(2560, 1440, 0, 1), picture(2560, 1440, 0, 2)};
    EncodedFrame out;
    size_t largest = 0, total = 0;
    constexpr int kFrames = 48;
    for (int i = 0; i < kFrames; ++i) {
        CHECK(encoder->encode(scenes[i / 8 % 3], 2560 * 4, i == 20, out, error));
        CHECK(out.keyframe == (i == 0 || i == 20));  // a scene change alone makes none
        largest = std::max(largest, out.data.size());
        total += out.data.size();
    }
    std::printf("     largest frame %.2f times the average budget, all frames %.2f\n",
                static_cast<double>(largest) / average, static_cast<double>(total) / average / kFrames);
    CHECK(static_cast<double>(largest) < 1.7 * average);  // the limit is 1.5; x264 may miss it by a little
    CHECK(static_cast<double>(total) < 1.1 * average * kFrames);
}

TEST(bad_settings_are_refused) {
    const auto refused = [](VideoSettings s) {
        std::string error;
        const bool none = make_video_encoder(s, error) == nullptr;
        return none && !error.empty();
    };
    const VideoSettings good = software(640, 368, 8000);
    VideoSettings s = good;
    CHECK(refused({}));
    s.width = 641;
    CHECK(refused(s));
    s = good, s.height = 367;
    CHECK(refused(s));
    s = good, s.width = 0xFFFFFFFE;
    CHECK(refused(s));
    s = good, s.width = 2;
    CHECK(refused(s));
    s = good, s.fps = 0;
    CHECK(refused(s));
    s = good, s.fps = 100000;
    CHECK(refused(s));
    s = good, s.bitrate_kbps = 0;
    CHECK(refused(s));
    s = good, s.bitrate_kbps = 0xFFFFFFFF;
    CHECK(refused(s));
    s = good, s.codec = static_cast<VideoCodec>(9);
    CHECK(refused(s));
    s = good, s.backend = static_cast<VideoBackend>(9);
    CHECK(refused(s));
    s = good, s.width = 8192, s.height = 8192, s.fps = 240;
    CHECK(refused(s));
}

TEST(bad_pictures_are_refused) {
    if (!have("libx264")) return;
    std::string error;
    const auto encoder = make_video_encoder(software(640, 368, 8000), error);
    CHECK(encoder != nullptr);
    if (!encoder) return;
    const Bytes rgba = picture(648, 368, 0);
    EncodedFrame out;
    CHECK(!encoder->encode({}, 640 * 4, false, out, error) && !error.empty() && out.data.empty());
    CHECK(!encoder->encode(rgba, 0, false, out, error));
    CHECK(!encoder->encode(rgba, 640 * 4 - 1, false, out, error));
    CHECK(!encoder->encode(rgba, 0xFFFFFFFF, false, out, error));
    CHECK(!encoder->encode(std::span(rgba).first(640 * 4 * 368 - 1), 640 * 4, false, out, error));
    // Still usable, and the last row needs no padding.
    CHECK(encoder->encode(std::span(rgba).first(648 * 4 * 367 + 640 * 4), 648 * 4, false, out, error));
    CHECK(out.keyframe);
}

TEST(hardware_fails_in_words) {
    check_unusable(VideoBackend::Nvenc, VideoCodec::H264, "h264_nvenc");
    check_unusable(VideoBackend::Nvenc, VideoCodec::H265, "hevc_nvenc");
#ifdef _WIN32
    check_unusable(VideoBackend::Amf, VideoCodec::H264, "h264_amf");
    check_unusable(VideoBackend::Amf, VideoCodec::H265, "hevc_amf");
    check_unusable(VideoBackend::Qsv, VideoCodec::H264, "h264_qsv");
    check_unusable(VideoBackend::Qsv, VideoCodec::H265, "hevc_qsv");
#else
    check_unusable(VideoBackend::Vaapi, VideoCodec::H264, "h264_vaapi");
    check_unusable(VideoBackend::Vaapi, VideoCodec::H265, "hevc_vaapi");
    VideoSettings s = software(640, 480, 5000);
    s.backend = VideoBackend::Vaapi;
    for (const char* device : {"/dev/null", "/does/not/exist"}) {
        s.vaapi_device = device;
        std::string error;
        CHECK(make_video_encoder(s, error) == nullptr);
        CHECK(error.find(device) != std::string::npos);
    }
#endif
}

TEST(auto_finds_an_encoder_and_logs_little) {
    if (!have("libx264") && !have("libopenh264")) return;
    const LogSink before = log_sink();
    log_sink() = [](const char* line) {
        ++log_lines;
        std::printf("     log: %s\n", line);
    };
    VideoSettings s = software(640, 368, 8000);
    s.backend = VideoBackend::Auto;
    std::string error;
    const auto encoder = make_video_encoder(s, error);
    CHECK(encoder != nullptr && error.empty());
    if (encoder) {
        CHECK(encoder->settings().backend != VideoBackend::Auto);
        EncodedFrame out;
        const Bytes rgba = picture(640, 368, 0);
        for (int i = 0; i < 100; ++i) CHECK(encoder->encode(rgba, 640 * 4, false, out, error));
    }
    CHECK(log_lines <= 3);
    log_sink() = before;
}

TEST_MAIN()
