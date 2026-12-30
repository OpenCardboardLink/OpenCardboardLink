#include "link.h"

#include <cmath>
#include <vector>

#include "fake_joycon.h"
#ifndef _WIN32
#include "hidraw.h"
#endif
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::joycon;

namespace {

constexpr uint64_t kMs = 1'000'000;

struct Sent {
    uint64_t at;
    OutputReport report;
};

/** A Joy-Con that answers everything, 15 ms after 15 ms. */
struct Session {
    uint64_t now = 1000 * kMs;
    Link link{Hand::Left, now};
    std::vector<Sent> sent;
    bool answers = true, motion = true;
    bool kernel_busy = false;
    bool calibrated_flash = false;

    void run(uint64_t milliseconds) {
        for (const uint64_t end = now + milliseconds * kMs; now < end; now += 15 * kMs) {
            fake::Input in;
            if (!motion) in.accel = {};
            const auto input = fake::input_report(Hand::Left, in);
            link.on_report(input.data(), input.size(), now);
            if (kernel_busy) {
                // The kernel reads other places of the flash, and gets its answers with ours.
                OutputReport question{};
                question[10] = kReadFlash;
                question[11] = 0x10;
                question[12] = 0x80;
                question[15] = 2;
                const auto r = fake::reply_to(Hand::Left, {}, question);
                link.on_report(r.data(), r.size(), now);
            }
            if (const auto out = link.next_output(now)) {
                sent.push_back({now, *out});
                if (answers && (*out)[0] == 0x01) {
                    const auto r = fake::reply_to(Hand::Left, {}, *out, [this](uint32_t address, auto& bytes) {
                        if (!calibrated_flash || address != kFactoryImu.address) return;
                        bytes = {0, 0, 0, 0, 0, 0, 0, 0x40, 0, 0x40, 0, 0x40, 100, 0, 0, 0, 0, 0, 0x3B, 0x34, 0x3B, 0x34, 0x3B, 0x34};
                    });
                    link.on_report(r.data(), r.size(), now);
                }
            }
        }
    }
    int count(uint8_t subcommand) const {
        int n = 0;
        for (const Sent& s : sent) n += s.report[0] == 0x01 && s.report[10] == subcommand;
        return n;
    }
};

}  // namespace

TEST(sets_up_and_reads_calibration) {
    Session s;
    s.calibrated_flash = true;
    s.run(400);
    CHECK(s.sent.empty());  // leaves the kernel's driver time
    s.run(1500);
    CHECK(s.link.calibrated());
    CHECK(s.count(kEnableImu) == 1 && s.count(kSetMode) == 1 && s.count(kEnableRumble) == 1);
    CHECK(s.count(kReadFlash) == 4);
    CHECK_NEAR(s.link.calibration().gyro_offset[0], 100, 0);
    CHECK(s.link.calibration().stick_x.center == 2000);  // erased flash: the default stays
    for (size_t i = 0; i < s.sent.size(); ++i) {
        if (i > 0) CHECK(s.sent[i].at - s.sent[i - 1].at >= 60 * kMs);
        CHECK(s.sent[i].report[1] == (i & 0x0F));
        CHECK(std::equal(kNoRumble.begin(), kNoRumble.end(), s.sent[i].report.begin() + 2));
        CHECK(std::equal(kNoRumble.begin(), kNoRumble.end(), s.sent[i].report.begin() + 6));
    }
    const size_t before = s.sent.size();
    s.run(20000);
    CHECK(s.sent.size() == before);
}

TEST(copes_with_a_talkative_kernel) {
    Session s;
    s.kernel_busy = true;
    s.run(4000);
    CHECK(s.sent.empty());
    s.run(4000);
    CHECK(s.link.calibrated());
    CHECK(s.count(kReadFlash) == 4);
}

TEST(gives_up_on_silence_and_uses_defaults) {
    Session s;
    s.answers = false;
    s.run(15000);
    CHECK(s.link.calibrated());
    CHECK(s.count(kReadFlash) == 12);
    CHECK_NEAR(s.link.calibration().gyro_scale[0], 0.07, 1e-4);
}

TEST(turns_the_sensor_on_again) {
    Session s;
    s.run(3000);
    const int reads = s.count(kReadFlash);
    s.motion = false;
    s.run(2000);
    CHECK(s.count(kEnableImu) == 2 && s.count(kSetMode) == 2);
    CHECK(s.count(kReadFlash) == reads);
    CHECK(s.link.calibrated());
}

TEST(sends_even_without_input_reports) {
    Link link(Hand::Right, 1000 * kMs);
    CHECK(!link.next_output(1100 * kMs));
    CHECK(link.next_output(1600 * kMs).has_value());
}

TEST(rumble_is_refreshed_and_stopped) {
    Session s;
    s.run(3000);
    s.sent.clear();
    const uint64_t start = s.now;
    s.link.rumble({Hand::Left, 0.3f, 160, 1});
    s.run(1000);
    size_t on = 0;
    for (const Sent& e : s.sent) {
        CHECK(e.report[0] == 0x10);
        const bool neutral = std::equal(kNoRumble.begin(), kNoRumble.end(), e.report.begin() + 2);
        CHECK(neutral == (e.at >= start + 300 * kMs));
        on += !neutral;
    }
    CHECK(on >= 5 && on <= 7);
    CHECK(s.sent.size() == on + 3);
    for (size_t i = 1; i < s.sent.size(); ++i) CHECK(s.sent[i].at - s.sent[i - 1].at >= 30 * kMs);
    CHECK(!s.link.stop_rumble());
}

TEST(rumble_oddities) {
    Session s;
    s.run(3000);
    s.sent.clear();
    s.link.rumble({Hand::Left, 0, 0, 1});
    s.run(300);
    CHECK(s.sent.size() == 4);  // a short pulse, and its end
    s.sent.clear();
    s.link.rumble({Hand::Left, NAN, NAN, NAN});
    s.link.rumble({Hand::Left, -1, 100, 0});
    s.run(300);
    CHECK(s.sent.empty());
    s.link.rumble({Hand::Left, 1e30f, 100, 1});
    s.run(100);
    s.link.rumble({Hand::Left, 0, 0, 0});  // stops it
    s.sent.clear();
    s.run(300);
    CHECK(s.sent.size() == 3);
    s.link.rumble({Hand::Left, 1, 100, 1});
    s.run(100);
    CHECK(s.link.stop_rumble().has_value());
    for (int i = 0; i < 100000; ++i) s.link.rumble({Hand::Left, 1, 100, 1});
    s.sent.clear();
    s.run(30);
    CHECK(s.sent.size() == 1);
}

TEST(setup_continues_while_rumbling) {
    Session s;
    s.link.rumble({Hand::Left, 5, 160, 1});
    s.run(3000);
    CHECK(s.link.calibrated());
}

#ifndef _WIN32
TEST(recognizes_joycons) {
    Hand hand = Hand::Right;
    CHECK(is_joycon("DRIVER=nintendo\nHID_ID=0005:0000057E:00002006\nHID_NAME=Joy-Con (L)\n", hand));
    CHECK(hand == Hand::Left);
    CHECK(is_joycon("HID_ID=0005:0000057E:00002007\n", hand));
    CHECK(hand == Hand::Right);
    CHECK(!is_joycon("HID_ID=0005:0000057E:00002009\n", hand));
    CHECK(!is_joycon("HID_ID=0003:0000057E:00002006\n", hand));
    CHECK(!is_joycon("HID_ID=garbage", hand));
    CHECK(!is_joycon("", hand));
}
#endif

TEST_MAIN()
