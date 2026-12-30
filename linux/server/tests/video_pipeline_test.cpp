#include "video_pipeline.h"

#include "fakes.h"
#include "ocl/test.h"
#include "test_pattern.h"

using namespace ocl;
using namespace ocl::server;
using namespace ocl::server::fakes;
using protocol::Mode;
using protocol::VideoConfig;
using protocol::VideoFrame;

namespace {

struct Bench {
    explicit Bench(uint32_t codecs = protocol::kCodecH264, const Config& config = {})
        : pipeline(fake_factory(log), config) {
        connect(codecs);
    }
    ~Bench() {
        log->slow = false;
        pipe->set_capacity(1'000'000);
        sender->finish(protocol::DisconnectReason::Closing, 0ms);
    }
    void connect(uint32_t codecs = protocol::kCodecH264) {
        if (sender) sender->finish(protocol::DisconnectReason::Closing, 0ms);
        pipe = std::make_unique<Pipe>();
        transport = pipe->pc_end();
        sender = std::make_shared<Sender>(*transport, 5s);
        pipeline.set_phone({sender, 2560, 1440, 60, codecs});
        pipeline.set_streaming(true);
    }
    void submit(uint32_t width = 640, uint32_t height = 480) {
        pixels.resize(size_t{width} * height * 4);
        ++held;
        pipeline.submit({pixels, width, height, width * 4, now_ns(), {}, std::shared_ptr<void>(nullptr, [this](void*) {
                             --held;
                         })});
    }
    /** Submits one and waits until it is on the wire. */
    std::optional<VideoFrame> round(bool answer = true) {
        submit();
        const auto frame = pipe->expect<VideoFrame>();
        if (frame && answer) pipeline.phone_stats({.stream = frame->stream, .frame = frame->frame});
        return frame;
    }

    std::shared_ptr<EncoderLog> log = std::make_shared<EncoderLog>();
    std::vector<uint8_t> pixels;
    std::atomic<int> held{0};
    std::unique_ptr<Pipe> pipe;
    std::unique_ptr<Transport> transport;
    std::shared_ptr<Sender> sender;
    VideoPipeline pipeline;
};

}  // namespace

TEST(stream_starts_with_config_and_keyframe) {
    Bench b;
    b.submit();
    const auto config = b.pipe->expect<VideoConfig>();
    CHECK(config && config->width == 640 && config->height == 480 && config->fps == 60 &&
          config->codec_config.size() == 5);
    const auto first = b.pipe->expect<VideoFrame>();
    CHECK(first && first->keyframe && first->stream == config->stream);
    CHECK(eventually([&] { return b.held == 0; }));
    b.pipeline.phone_stats({.frame = first->frame});
    const auto second = b.round();
    CHECK(second && !second->keyframe && second->frame == first->frame + 1);
}

TEST(half_the_pictures_for_half_the_rate) {
    Bench b;
    b.pipeline.set_phone({b.sender, 2560, 1440, 30, protocol::kCodecH264, 2});
    std::vector<uint8_t> pixels(640 * 480 * 4);
    uint64_t time = 1'000'000'000;
    const auto submit = [&](uint64_t later_us) {
        time += later_us * 1000;
        b.pipeline.submit({pixels, 640, 480, 640 * 4, time, {}, nullptr});
        const auto frame = b.pipe->expect<VideoFrame>(50ms);
        if (frame) b.pipeline.phone_stats({.stream = frame->stream, .frame = frame->frame});
        return frame.has_value();
    };
    CHECK(submit(0));
    for (int i = 0; i < 4; ++i) {
        CHECK(!submit(16'667 + i * 1000));  // SteamVR is not on time to the microsecond
        CHECK(submit(16'667 - i * 1000));
    }
    CHECK(submit(33'333));  // it left one out itself
}

TEST(picture_is_released_after_encoding_not_after_sending) {
    Bench b;
    b.pipe->set_capacity(0);
    b.submit();
    CHECK(eventually([&] { return b.held == 0; }));
    CHECK(b.pipe->wire->to_phone.empty());
}

TEST(frames_are_skipped_before_encoding_while_one_is_unsent) {
    Bench b;
    b.pipe->set_capacity(0);
    b.submit();
    CHECK(eventually([&] { return b.log->frames == 1 && b.held == 0; }));
    for (int i = 0; i < 10; ++i) b.submit();
    std::this_thread::sleep_for(50ms);
    CHECK(b.log->frames == 1 && b.held == 1);  // only the newest one waits
    b.pipe->set_capacity(1000);
    CHECK(eventually([&] { return b.log->frames == 2 && b.held == 0; }));
    CHECK(b.pipeline.take_measurements().skipped == 9);
}

TEST(three_unanswered_frames_stop_encoding_for_half_a_second) {
    Bench b;
    for (int i = 0; i < 3; ++i) CHECK(b.round(false));
    const uint64_t begin = now_ns();
    const auto next = b.round(false);
    CHECK(next && next->keyframe);  // the phone may have lost the others
    CHECK(now_ns() - begin > 300 * kMs);
}

TEST(pictures_the_phone_had_no_time_to_show_keep_the_bitrate) {
    for (const bool decoded : {true, false}) {
        Bench b;
        uint32_t dropped = 0;
        const uint64_t begin = now_ns();
        while (now_ns() - begin < 4500 * kMs) {
            const auto f = b.round(false);
            CHECK(f.has_value());
            if (!f) return;
            b.pipeline.phone_stats({.stream = f->stream, .frame = f->frame, .received_ns = now_ns(),
                                    .decoded_ns = decoded ? now_ns() : 0, .dropped_total = ++dropped});
            std::this_thread::sleep_for(5ms);
        }
        CHECK((b.log->made.size() == 1) == decoded);
    }
}

TEST(answers_keep_it_running) {
    Bench b;
    for (int i = 0; i < 20; ++i) {
        const auto f = b.round();
        CHECK(f && f->keyframe == (i == 0));
    }
}

TEST(keyframe_on_request_but_not_too_often) {
    Bench b;
    const auto first = b.round();
    CHECK(first.has_value());
    if (!first) return;
    const uint64_t begin = now_ns();
    b.pipeline.request_keyframe(first->stream - 1);  // about an older stream
    std::optional<VideoFrame> f;
    b.pipeline.request_keyframe(first->stream);
    for (int i = 0; i < 1000 && !(f && f->keyframe); ++i) {
        f = b.round();
        std::this_thread::sleep_for(5ms);
    }
    CHECK(f && f->keyframe && now_ns() - begin >= 200 * kMs);
    f = b.round();
    CHECK(f && !f->keyframe);
}

TEST(pause_stops_video_and_streaming_starts_a_new_stream) {
    Bench b;
    const auto first = b.round();
    b.pipeline.set_streaming(false);
    b.submit();
    CHECK(eventually([&] { return b.held == 0; }));  // the driver gets its picture back
    std::this_thread::sleep_for(20ms);
    CHECK(b.log->frames == 1);
    b.pipeline.set_streaming(true);
    b.submit();
    const auto config = b.pipe->expect<VideoConfig>();
    const auto frame = b.pipe->expect<VideoFrame>();
    CHECK(first && config && frame && config->stream != first->stream && frame->keyframe);
    CHECK(b.log->made.size() == 1);  // the encoder is still good
}

TEST(mode_change_while_a_frame_is_being_sent) {
    Bench b;
    b.pipe->set_capacity(0);
    b.submit();
    CHECK(eventually([&] { return b.log->frames == 1 && b.held == 0; }));
    b.pipeline.set_streaming(false);
    b.pipeline.set_streaming(true);
    b.submit();
    b.pipe->set_capacity(1000);
    const auto old_frame = b.pipe->expect<VideoFrame>();
    const auto config = b.pipe->expect<VideoConfig>();
    const auto frame = b.pipe->expect<VideoFrame>();
    CHECK(old_frame && config && frame && frame->keyframe && frame->stream == config->stream &&
          frame->stream != old_frame->stream);
}

TEST(next_phone_gets_a_new_stream) {
    Bench b;
    CHECK(b.round());
    b.pipeline.phone_gone();
    b.submit();
    CHECK(eventually([&] { return b.held == 0; }));
    b.connect();
    b.submit();
    CHECK(b.pipe->expect<VideoConfig>());
    const auto f = b.pipe->expect<VideoFrame>();
    CHECK(f && f->keyframe);
}

TEST(h265_only_from_hardware) {
    const uint32_t both = protocol::kCodecH264 | protocol::kCodecH265;
    {
        Bench b(both);
        b.submit();
        const auto config = b.pipe->expect<VideoConfig>();
        CHECK(config && config->codec == protocol::Codec::H264);
    }
    {
        Bench b(both);
        b.log->hardware_h265 = true;
        b.submit(2560, 1440);
        const auto config = b.pipe->expect<VideoConfig>();
        CHECK(config && config->codec == protocol::Codec::H265 && config->bitrate_kbps == 28000);
    }
    {
        Bench b(protocol::kCodecH264);
        b.log->hardware_h265 = true;
        b.submit(2560, 1440);
        const auto config = b.pipe->expect<VideoConfig>();
        CHECK(config && config->codec == protocol::Codec::H264 && config->bitrate_kbps == 40000);
    }
}

TEST(new_bitrate_means_new_stream_after_three_seconds) {
    Config config;
    config.bitrate_kbps = 20000;
    Bench b(protocol::kCodecH264, config);
    const auto first = b.round();
    b.pipeline.set_max_bitrate(8000);
    const uint64_t begin = now_ns();
    std::optional<VideoFrame> f = first;
    while (f && first && f->stream == first->stream && now_ns() - begin < 6000 * kMs) {
        f = b.round();
        std::this_thread::sleep_for(5ms);
    }
    CHECK(f && first && f->stream == first->stream + 1 && f->keyframe && now_ns() - begin >= 2900 * kMs);
    const std::lock_guard lock(b.log->mutex);
    CHECK(b.log->made.size() == 2 && b.log->made[0].bitrate_kbps == 20000 && b.log->made[1].bitrate_kbps == 8000);
    CHECK(b.log->made[1].width == 640);
}

TEST(picture_for_another_phone_is_not_sent) {
    Bench b;
    b.submit(2880, 1600);
    CHECK(eventually([&] { return b.held == 0; }));
    CHECK(b.pipeline.state().wrong_size && b.log->frames == 0);
    CHECK(b.round() && !b.pipeline.state().wrong_size);
}

TEST(no_encoder) {
    Bench b;
    b.log->broken = true;
    b.submit();
    CHECK(eventually([&] { return !b.pipeline.state().encoder_problem.empty(); }) && b.held == 0);
    b.log->broken = false;
    b.submit();
    CHECK(b.pipe->expect<VideoFrame>());  // tried again after two seconds
    CHECK(b.pipeline.state().encoder_problem.empty());
}

TEST(test_pattern_marks_the_head_direction) {
    protocol::HmdConfig hmd{.eye_width = 320, .eye_height = 320};
    std::vector<uint8_t> rgba(320 * 2 * 320 * 4);
    /** Average column of the green cross in the left eye, or -1. */
    const auto cross = [&](float yaw, float pitch, bool rows) {
        draw_test_pattern(hmd, from_yaw(yaw) * from_axis_angle({1, 0, 0}, pitch), 0, rgba);
        double sum = 0;
        int count = 0;
        for (int y = 0; y < 320; ++y) {
            for (int x = 0; x < 320; ++x) {
                const uint8_t* p = &rgba[(y * 640 + x) * 4];
                if (p[0] == 60 && p[1] == 230) sum += rows ? y : x, ++count;
            }
        }
        return count ? sum / count : -1;
    };
    CHECK_NEAR(cross(0, 0, false), 161, 4);
    CHECK(cross(0.3f, 0, false) > 190);  // looking left moves it to the right
    CHECK(cross(0, 0.3f, true) > 190);   // looking up moves it down
    CHECK(cross(2.0f, 0, false) == -1);
    CHECK(rgba[2] == 255 && rgba[320 * 4] == 255);  // blue on the left, red on the right
}

TEST(test_pattern_runs_at_the_phones_rate) {
    std::atomic<int> pictures{0};
    std::vector<Picture> kept;
    TestPattern pattern([] { return Quat{}; }, [&](Picture) { ++pictures; });
    pattern.set_hmd({.eye_width = 64, .eye_height = 64, .refresh_mhz = 100000});
    std::this_thread::sleep_for(20ms);
    CHECK(pictures == 0);
    pattern.set_running(true);
    CHECK(eventually([&] { return pictures >= 10; }));
}

TEST_MAIN()
