#include "report.h"

#include <cmath>
#include <vector>

#include "fake_joycon.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::joycon;

TEST(parses_input) {
    fake::Input in;
    in.buttons = raw::kA | raw::kPlus | raw::kZl;
    in.stick_x = 0xABC;
    in.stick_y = 0x123;
    in.timer = 77;
    in.battery = 0x7E;  // medium, charging
    in.accel = {1, -2, 3};
    in.gyro = {-4, 5, -6};
    for (const Hand hand : {Hand::Left, Hand::Right}) {
        const auto bytes = fake::input_report(hand, in);
        const auto r = parse_report(hand, bytes.data(), bytes.size());
        CHECK(r.has_value());
        CHECK(r->buttons == in.buttons);
        CHECK(r->stick_x == 0xABC && r->stick_y == 0x123);
        CHECK(r->timer == 77);
        CHECK_NEAR(r->battery, 0.75, 1e-6);
        CHECK(r->charging);
        CHECK(r->has_imu);
        CHECK(r->imu[2].accel[1] == -2 && r->imu[0].gyro[2] == -6);
        CHECK(!r->reply);
    }
}

TEST(rejects_short_and_foreign_reports) {
    auto bytes = fake::input_report(Hand::Left, {});
    for (size_t size = 0; size <= bytes.size(); ++size) {
        const std::vector<uint8_t> exact(bytes.begin(), bytes.begin() + static_cast<long>(size));
        const auto r = parse_report(Hand::Left, exact.data(), exact.size());
        CHECK(r.has_value() == (size >= 13));
        CHECK(!r || r->has_imu == (size >= 49));
        std::vector<uint8_t> reply = exact;
        if (!reply.empty()) reply[0] = 0x21;
        const auto s = parse_report(Hand::Left, reply.data(), reply.size());
        CHECK(!s || s->reply.has_value() == (size >= 15));
    }
    bytes[0] = 0x3F;
    CHECK(!parse_report(Hand::Left, bytes.data(), bytes.size()));
}

TEST(sensor_that_is_off_gives_no_motion) {
    fake::Input in;
    in.accel = {};
    const auto bytes = fake::input_report(Hand::Left, in);
    CHECK(!parse_report(Hand::Left, bytes.data(), bytes.size())->has_imu);
}

TEST(every_button_is_reachable) {
    for (const Hand hand : {Hand::Left, Hand::Right}) {
        uint32_t all = 0;
        for (uint32_t bit = 1; bit < 1u << 24; bit <<= 1) {
            const uint32_t mapped = map_buttons(hand, bit);
            CHECK((mapped & (mapped - 1)) == 0);
            all |= mapped;
        }
        CHECK(all == button::kAll);
    }
    CHECK(map_buttons(Hand::Right, raw::kA) == button::kA);
    CHECK(map_buttons(Hand::Left, raw::kDown) == button::kA);
    CHECK(map_buttons(Hand::Left, raw::kLeftSl | raw::kLeftSr) == 0);
    CHECK(map_buttons(Hand::Right, raw::kRightSl | raw::kRightSr) == 0);
    CHECK(sl_held(Hand::Left, raw::kLeftSl) && !sl_held(Hand::Left, raw::kRightSl | raw::kLeftSr));
    CHECK(sr_held(Hand::Right, raw::kRightSr) && !sr_held(Hand::Right, raw::kLeftSr | raw::kRightSl));
}

TEST(stick_calibration) {
    // The sample values of the flash notes: center 79F/8A0, below 510/479, above 4F7/424.
    const std::vector<uint8_t> left{0xF7, 0x44, 0x42, 0x9F, 0x07, 0x8A, 0x10, 0x95, 0x47};
    const std::vector<uint8_t> right{0x9F, 0x07, 0x8A, 0x10, 0x95, 0x47, 0xF7, 0x44, 0x42};
    std::vector<uint8_t> factory = left;
    factory.insert(factory.end(), right.begin(), right.end());
    std::vector<uint8_t> user{0xB2, 0xA1};
    user.insert(user.end(), left.begin(), left.end());
    user.insert(user.end(), {0xB2, 0xA1});
    user.insert(user.end(), right.begin(), right.end());
    for (const Hand hand : {Hand::Left, Hand::Right}) {
        for (const bool from_user : {false, true}) {
            const auto& bytes = from_user ? user : factory;
            Calibration c;
            CHECK(read_sticks(hand, bytes.data(), bytes.size(), from_user, c));
            CHECK(c.stick_x.center == 0x79F && c.stick_x.below == 0x510 && c.stick_x.above == 0x4F7);
            CHECK(c.stick_y.center == 0x8A0 && c.stick_y.below == 0x479 && c.stick_y.above == 0x424);
            CHECK(!read_sticks(hand, bytes.data(), bytes.size() - 1, from_user, c));
            const Stick s = convert_stick(c, 0x79F + 0x4F7, 0x8A0, 0.12f);
            CHECK_NEAR(s.x, 1, 1e-5);
            CHECK_NEAR(s.y, 0, 1e-5);
            CHECK_NEAR(convert_stick(c, 0x79F, 0x8A0 - 0x479, 0.12f).y, -1, 1e-5);
        }
    }
    for (const uint8_t fill : std::vector<uint8_t>{0x00, 0xFF, 0x5A}) {
        const std::vector<uint8_t> garbage(26, fill);
        Calibration c;
        CHECK(!read_sticks(Hand::Left, garbage.data(), garbage.size(), false, c));
        CHECK(!read_sticks(Hand::Right, garbage.data(), garbage.size(), true, c));
        CHECK(!read_imu(garbage.data(), garbage.size(), false, c));
        CHECK(!read_imu(garbage.data(), garbage.size(), true, c));
        CHECK(c.stick_x.center == 2000);
        CHECK_NEAR(c.gyro_scale[0], 0.07, 1e-4);
    }
}

TEST(imu_calibration) {
    // From the flash notes, in the order it is stored.
    const std::vector<uint8_t> bytes{0xB0, 0xFF, 0xB9, 0xFE, 0xE0, 0x00, 0x00, 0x40, 0x00, 0x40, 0x00, 0x40,
                                     0x0E, 0x00, 0xDF, 0xFF, 0xD0, 0xFF, 0x3B, 0x34, 0x3B, 0x34, 0x3B, 0x34};
    Calibration c;
    CHECK(read_imu(bytes.data(), bytes.size(), false, c));
    CHECK_NEAR(c.gyro_offset[0], 14, 0);
    CHECK_NEAR(c.gyro_offset[1], -33, 0);
    CHECK_NEAR(c.gyro_scale[2], 936.0 / (13371 + 48), 1e-7);
    CHECK_NEAR(c.accel_scale[0], 4.0 / (16384 + 80), 1e-9);
    CHECK(!read_imu(bytes.data(), bytes.size() - 1, false, c));
    // The offset is what the sensor gives at rest.
    RawImu rest;
    rest.gyro = {14, -33, -48};
    CHECK_NEAR(length(convert_imu(Hand::Left, c, rest).gyro), 0, 1e-6);
}

TEST(imu_axes) {
    const Calibration c;
    // Lying flat with the buttons up: the notes give z = +4081 for the left and -4081 for the right one.
    for (const Hand hand : {Hand::Left, Hand::Right}) {
        const int16_t s = hand == Hand::Left ? 1 : -1;
        RawImu flat;
        flat.accel = {0, 0, static_cast<int16_t>(4096 * s)};
        const Vec3 up = convert_imu(hand, c, flat).accel;
        CHECK_NEAR(up.y, 1, 1e-3);
        CHECK_NEAR(up.x, 0, 1e-6);
        CHECK_NEAR(up.z, 0, 1e-6);

        // Triggers up: the force that holds it points to the triggers, which is -z.
        RawImu upright;
        upright.accel = {4096, 0, 0};
        CHECK_NEAR(convert_imu(hand, c, upright).accel.z, -1, 1e-3);

        const float rate = 1000 * 0.07f * kPi / 180;
        const auto turned = [&](std::array<int16_t, 3> gyro) {
            RawImu imu;
            imu.gyro = gyro;
            return convert_imu(hand, c, imu).gyro;
        };
        // Around the trigger axis: right side goes down for positive x, which is a negative turn around our z.
        CHECK_NEAR(turned({1000, 0, 0}).z, -rate, 2e-3);
        // Around the axis to the left: the triggers go down.
        CHECK_NEAR(turned({0, static_cast<int16_t>(1000 * s), 0}).x, -rate, 2e-3);
        // Around the axis out of the buttons: the triggers go left.
        CHECK_NEAR(turned({0, 0, static_cast<int16_t>(1000 * s)}).y, rate, 2e-3);
    }
}

TEST(stick_deadzone) {
    const Calibration c;
    CHECK(convert_stick(c, 2000, 2000, 0.12f).x == 0);
    CHECK(convert_stick(c, 2100, 1900, 0.12f).x == 0);
    const Stick edge = convert_stick(c, 2000 + 195, 2000, 0.12f);
    CHECK(edge.x > 0 && edge.x < 0.02f);
    const Stick corner = convert_stick(c, 4095, 4095, 0.12f);
    CHECK_NEAR(std::hypot(corner.x, corner.y), 1, 1e-5);
    CHECK_NEAR(convert_stick(c, 0, 2000, 0).x, -1, 1e-6);
    CHECK(convert_stick(c, 2000, 2000, 0).x == 0);
}

TEST(rumble_encoding) {
    // Entries of the published table.
    CHECK((encode_rumble(320, 1) == RumbleBytes{0x00, 0xC9, 0x60, 0x72}));
    CHECK((encode_rumble(160, 1) == RumbleBytes{0x80, 0xC8, 0x40, 0x72}));
    CHECK((encode_rumble(160, 0.0332f) == RumbleBytes{0x80, 0x10, 0x40, 0x44}));
    CHECK((encode_rumble(160, 0.118f) == RumbleBytes{0x80, 0x20, 0x40, 0x48}));
    CHECK((encode_rumble(160, 0.235f) == RumbleBytes{0x80, 0x42, 0xC0, 0x50}));
    CHECK(encode_rumble(160, 0) == kNoRumble);
    CHECK(encode_rumble(160, NAN) == kNoRumble);
    CHECK(encode_rumble(0, 1) == encode_rumble(160, 1));
    CHECK(encode_rumble(NAN, 1) == encode_rumble(160, 1));
    CHECK(encode_rumble(1e9f, 5) == encode_rumble(1252, 1));
    for (float f = 1; f < 3000; f *= 1.07f) {
        for (float a = 0.001f; a < 2; a *= 1.1f) {
            const RumbleBytes b = encode_rumble(f, a);
            CHECK((b[1] & 0xFE) <= 0xC8 && b[3] >= 0x40 && b[3] <= 0x72 && (b[0] & 3) == 0 && (b[2] & 0x7F) != 0);
        }
    }
}

TEST(output_reports) {
    const RumbleBytes shake = encode_rumble(160, 1);
    const uint8_t on = 1;
    const OutputReport left = make_subcommand(Hand::Left, 0x1F, shake, kEnableImu, &on, 1);
    CHECK(left[0] == 0x01 && left[1] == 0x0F && left[10] == 0x40 && left[11] == 1);
    CHECK(std::equal(shake.begin(), shake.end(), left.begin() + 2));
    CHECK(std::equal(kNoRumble.begin(), kNoRumble.end(), left.begin() + 6));
    const OutputReport right = make_rumble_report(Hand::Right, 0, shake);
    CHECK(right[0] == 0x10);
    CHECK(std::equal(kNoRumble.begin(), kNoRumble.end(), right.begin() + 2));
    CHECK(std::equal(shake.begin(), shake.end(), right.begin() + 6));
}

TEST_MAIN()
