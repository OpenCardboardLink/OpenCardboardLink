#include "decisions.h"

#include "ocl/test.h"

using namespace ocl;
using namespace ocl::server;

namespace {

protocol::DeviceInfo phone(uint16_t width, uint16_t height, uint16_t max_width, uint16_t max_height) {
    protocol::DeviceInfo p;
    p.panel_width = width, p.panel_height = height, p.max_video_width = max_width, p.max_video_height = max_height;
    return p;
}

/** One second of 60 frames that each took `send_ms`, from `t`. Returns whether a change was due at the end. */
bool second(BitrateController& b, uint64_t& t, double send_ms, int skipped = 0) {
    for (int i = 0; i < 60 - skipped; ++i) b.frame_sent(static_cast<uint64_t>(send_ms * 1e6), 16'666'667);
    for (int i = 0; i < skipped; ++i) b.frame_skipped();
    t += 1000 * kMs;
    return b.change_due(t);
}

}  // namespace

TEST(note_4_gets_its_full_resolution) {
    const auto plan = plan_video(phone(2560, 1440, 4096, 2304));
    CHECK(plan.eye_width == 1280 && plan.eye_height == 1440 && plan.fps == 60);
}

TEST(never_larger_than_the_note_4) {
    const auto plan = plan_video(phone(3840, 2160, 4096, 2304));
    CHECK(plan.eye_width == 1280 && plan.eye_height == 1440);
}

TEST(decoder_limit_keeps_the_shape) {
    const auto plan = plan_video(phone(2560, 1440, 1920, 1088));
    CHECK(plan.eye_width == 960 && plan.eye_height == 1080);
}

TEST(wide_panel_is_limited_by_its_width) {
    const auto plan = plan_video(phone(2960, 1440, 4096, 2304));
    CHECK(plan.eye_width == 1280 && plan.eye_height == 1244);  // 2560 * 1440 / 2960, rounded down to even
    CHECK(plan_video(phone(1334, 750, 4096, 2304)).eye_width == 656);
}

TEST(rate_is_what_panel_and_decoder_both_do) {
    auto p = phone(2560, 1440, 2560, 1440);
    p.refresh_mhz = 120000, p.max_video_fps = 72;
    CHECK(plan_video(p).refresh_mhz == 72000 && plan_video(p).fps == 72);
    p.refresh_mhz = 59940;
    CHECK(plan_video(p).refresh_mhz == 59940 && plan_video(p).fps == 60);
    p.max_video_fps = 30;  // half the rate, as over Wi-Fi: the headset stays at the phone's
    CHECK(plan_video(p).refresh_mhz == 59940 && plan_video(p).fps == 30);
    p.refresh_mhz = 90000;
    CHECK(plan_video(p).refresh_mhz == 60000 && plan_video(p).fps == 30);
}

TEST(h265_is_worth_it_only_for_a_larger_picture) {
    auto p = phone(2560, 1440, 1920, 1080);  // the Galaxy Note 4
    p.codecs = protocol::kCodecH264 | protocol::kCodecH265;
    CHECK(!plan_h265(p));  // an app that does not tell
    p.h265_width = 2560, p.h265_height = 1440, p.h265_fps = 60;
    const auto plan = plan_h265(p);
    CHECK(plan && plan->eye_width == 1280 && plan->eye_height == 1440 && plan->fps == 60);
    CHECK(plan && plan->codecs == protocol::kCodecH265);  // H.264 would be too large for the phone
    CHECK(plan_video(p).eye_width == 960 && plan_video(p).codecs == p.codecs);
    p.h265_fps = 30;
    CHECK(!plan_h265(p));
    p.h265_width = 1920, p.h265_height = 1080, p.h265_fps = 60;
    CHECK(!plan_h265(p));
}

TEST(default_bitrate) {
    CHECK(default_bitrate_kbps(2560, 1440, 60, VideoCodec::H264) == 40000);
    CHECK(default_bitrate_kbps(2560, 1440, 60, VideoCodec::H265) == 28000);
    CHECK(default_bitrate_kbps(1280, 720, 60, VideoCodec::H264) == 10000);
    CHECK(default_bitrate_kbps(320, 320, 20, VideoCodec::H264) == 2000);
}

TEST(clock_offset_comes_from_the_fastest_ping) {
    ClockSync c;
    const uint64_t offset = 5'000'000 * kMs;
    CHECK(c.to_pc(123, 1000 * kMs) == 1000 * kMs);  // nothing known yet
    // 10 ms each way is measured right; a reply that waited 40 ms on its way back is off by 20 ms and is not used.
    c.add(100 * kMs, offset + 110 * kMs, offset + 111 * kMs, 121 * kMs);
    c.add(200 * kMs, offset + 201 * kMs, offset + 201 * kMs, 242 * kMs);
    CHECK(c.to_pc(offset + 290 * kMs, 300 * kMs) == 290 * kMs);
    CHECK(c.round_trip_ns() == 20 * kMs);
}

TEST(clock_offset_may_be_negative) {
    ClockSync c;
    c.add(900'000 * kMs, 50 * kMs, 50 * kMs, 900'002 * kMs);
    CHECK(c.to_pc(49 * kMs, 900'002 * kMs) == 900'000 * kMs);
}

TEST(impossible_times_count_as_now) {
    ClockSync c;
    c.add(1000 * kMs, 1000 * kMs, 1000 * kMs, 1000 * kMs);
    CHECK(c.to_pc(2001 * kMs, 2000 * kMs) == 2000 * kMs);  // from the future
    CHECK(c.to_pc(1899 * kMs, 2000 * kMs) == 2000 * kMs);  // too old
    CHECK(c.to_pc(1900 * kMs, 2000 * kMs) == 1900 * kMs);
    CHECK(c.to_pc(UINT64_MAX, 2000 * kMs) == 2000 * kMs);
}

TEST(impossible_pongs_are_ignored) {
    ClockSync c;
    c.add(100, 50, 40, 200);         // sent before it was received
    c.add(300, 50, 60, 200);         // answered before it was asked
    c.add(100, 0, UINT64_MAX, 200);  // the phone took longer than everything together
    CHECK(c.to_pc(7, 1000) == 1000 && c.round_trip_ns() == 0);
}

TEST(old_pings_are_forgotten) {
    ClockSync c;
    c.add(0, 1000 * kMs, 1000 * kMs, 0);  // perfect, but the clocks drift
    for (uint64_t i = 1; i <= 16; ++i)
        c.add(i * 1000 * kMs, (i * 1000 + 1010) * kMs, (i * 1000 + 1010) * kMs, (i * 1000 + 2) * kMs);
    CHECK(c.to_pc(21009 * kMs, 20000 * kMs) == 20000 * kMs);
}

TEST(gate_waits_for_sending_and_answers) {
    FrameGate g;
    CHECK(g.open(0));
    g.encoding();
    CHECK(!g.open(0));
    g.sent(1, 111, 0);
    CHECK(g.open(0));
    g.encoding(), g.sent(2, 222, 0), g.encoding(), g.sent(3, 333, 0);
    CHECK(!g.open(0));
    CHECK(g.answered(2) == 222);  // also settles frame 1
    CHECK(g.open(0) && !g.take_keyframe());
    CHECK(!g.answered(2) && !g.answered(1));
}

TEST(gate_gives_up_on_answers_and_wants_a_keyframe) {
    FrameGate g;
    for (uint32_t i = 1; i <= 3; ++i) g.encoding(), g.sent(i, 0, 10 * kMs);
    CHECK(!g.open(510 * kMs) && !g.take_keyframe());
    CHECK(g.open(511 * kMs));
    CHECK(g.take_keyframe() && !g.take_keyframe());
}

namespace {

/** A phone that shows a picture only after `held` more went in, at 60 Hz. Returns how many it shows in `seconds`. */
int play(FrameGate& g, uint64_t& t, uint32_t& frame, uint32_t held, int seconds, int slowness = 1) {
    static uint32_t answered = 0;
    if (frame == 0) answered = 0;
    int shown = 0;
    for (int i = 0; i < seconds * 60; ++i, t += 16'666'667) {
        if (i % slowness == 0 && frame - answered > held) g.answered(++answered), ++shown;
        if (g.open(t)) g.encoding(), g.sent(++frame, t, t);
        else g.frame_skipped();
    }
    return shown;
}

}  // namespace

TEST(gate_finds_out_how_many_frames_a_decoder_holds_back) {
    for (uint32_t held = 0; held <= 6; ++held) {
        FrameGate g;
        uint64_t t = 1;
        uint32_t frame = 0;
        play(g, t, frame, held, 6);
        CHECK(play(g, t, frame, held, 5) >= 297);
        CHECK(g.limit() <= std::max<size_t>(held + 2, 3));
        g.reset();
        CHECK(g.limit() >= std::min<size_t>(held + 1, 8));  // the same phone does not start again from three
    }
}

TEST(gate_does_not_fill_the_queue_of_a_slow_phone) {
    FrameGate g;
    uint64_t t = 1;
    uint32_t frame = 0;
    int high = 0;
    for (int i = 0; i < 60; ++i) {
        CHECK(play(g, t, frame, 0, 1, 3) >= 19);
        high += g.limit() > 3;
    }
    CHECK(high <= 20 && g.limit() <= 4);
}

TEST(gate_numbers_may_wrap) {
    FrameGate g;
    g.encoding(), g.sent(UINT32_MAX, 1, 0), g.encoding(), g.sent(0, 2, 0);
    CHECK(g.answered(0) == 2 && g.open(0));
}

TEST(keyframes_are_limited) {
    KeyframeLimiter k;
    CHECK(!k.due(1000 * kMs));
    k.request();
    CHECK(k.due(1000 * kMs));
    k.made(1000 * kMs);
    CHECK(!k.due(2000 * kMs));
    k.request();
    CHECK(!k.due(1249 * kMs) && k.due(1250 * kMs));  // late, but not forgotten
}

TEST(good_link_keeps_its_bitrate) {
    BitrateController b(40000);
    uint64_t t = 1;
    b.started(t, 40000);
    for (int i = 0; i < 60; ++i) CHECK(!second(b, t, 3));
}

TEST(one_burst_changes_nothing) {
    BitrateController b(40000);
    uint64_t t = 1;
    b.started(t, 40000);
    for (int i = 0; i < 10; ++i) {
        b.frame_sent(60 * kMs, 16 * kMs);  // a keyframe
        CHECK(!second(b, t, 3));
    }
}

TEST(slow_link_lowers_the_bitrate_but_not_often) {
    BitrateController b(40000);
    uint64_t t = 1;
    b.started(t, 40000);
    CHECK(!second(b, t, 12) && !second(b, t, 12));  // within 3 s of the last change
    CHECK(second(b, t, 12));
    CHECK(b.wanted() < 26000 && b.wanted() >= 20000);  // 12 ms of 16.7 ms should become less than half
    b.started(t, b.wanted());
    CHECK(!second(b, t, 12));
}

TEST(skipped_and_dropped_frames_lower_it_too) {
    BitrateController b(40000);
    uint64_t t = 1;
    b.started(t, 40000);
    second(b, t, 3), second(b, t, 3);
    CHECK(second(b, t, 3, 20) && b.wanted() == 30000);

    BitrateController d(40000);
    t = 1;
    d.started(t, 40000);
    second(d, t, 3), second(d, t, 3);
    d.phone_dropped();
    CHECK(!second(d, t, 3));
    for (int i = 0; i < 10; ++i) d.phone_dropped();
    CHECK(second(d, t, 3) && d.wanted() == 30000);
}

TEST(bitrate_has_a_floor) {
    BitrateController b(40000);
    uint64_t t = 1;
    b.started(t, 40000);
    for (int i = 0; i < 200; ++i) {
        if (second(b, t, 100)) b.started(t, b.wanted());
    }
    CHECK(b.wanted() == 5000);
}

TEST(bitrate_returns_slowly_and_learns) {
    BitrateController b(40000);
    uint64_t t = 1;
    b.started(t, 20000);
    int seconds = 0;
    const auto until_change = [&](double ms) {
        for (seconds = 1; seconds < 500; ++seconds) {
            if (second(b, t, ms)) {
                b.started(t, b.wanted());
                return;
            }
        }
    };
    until_change(3);
    CHECK(seconds == 10 && b.wanted() == 25000);
    until_change(14);  // that was too much
    CHECK(seconds == 3 && b.wanted() < 25000);
    until_change(3);
    CHECK(seconds == 20);  // waits twice as long now
    for (int i = 0; i < 10; ++i) until_change(3);
    CHECK(b.wanted() == 40000);
}

TEST(new_maximum) {
    BitrateController b(40000);
    uint64_t t = 1;
    b.started(t, 40000);
    b.set_max(10000);
    CHECK(!b.change_due(t + 2999 * kMs) && b.change_due(t + 3000 * kMs) && b.wanted() == 10000);
    b.started(t, 10000);
    b.set_max(10500);  // too small a step for a new encoder
    CHECK(!b.change_due(t + 5000 * kMs));
}

TEST(status_for_the_phone) {
    using protocol::AppState;
    CHECK(app_status({}).state == AppState::NoSteamVr && app_status({}).text == "Start SteamVR on the PC");
    CHECK(app_status({.driver = true}).state == AppState::Waiting);
    CHECK(app_status({.driver = true, .wants_video = true}).state == AppState::Waiting);
    CHECK(app_status({.driver = true, .wants_video = true, .video_flows = true}).state == AppState::Streaming);
    CHECK(app_status({.driver = true, .encoder_problem = true}).state == AppState::Problem);
    for (int i = 0; i < 64; ++i) {
        const auto s = app_status({bool(i & 1), bool(i & 2), bool(i & 4), bool(i & 8), bool(i & 16), bool(i & 32)});
        CHECK(s.text.size() <= protocol::kMaxText);
    }
}

TEST_MAIN()
