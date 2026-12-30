#include "report.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace ocl::joycon {
namespace {

constexpr size_t kInputSize = 13;            // id, timer, battery, buttons, sticks, rumble state
constexpr size_t kImuEnd = kInputSize + 36;  // three samples of six int16

int16_t read_i16(const uint8_t* p) { return static_cast<int16_t>(static_cast<uint16_t>(p[0] | p[1] << 8)); }

/** Two 12 bit numbers in three bytes. */
std::array<uint16_t, 2> read_pair(const uint8_t* p) {
    return {static_cast<uint16_t>(p[0] | (p[1] & 0x0F) << 8), static_cast<uint16_t>(p[1] >> 4 | p[2] << 4)};
}

bool has_mark(const uint8_t* p) { return p[0] == 0xB2 && p[1] == 0xA1; }

bool sensible(const StickAxis& a) {
    // A Joy-Con stick travels far more than 400 steps each way. Erased flash gives 4095 for all three.
    return a.below >= 400 && a.above >= 400 && a.center - a.below >= 0 && a.center + a.above <= 4095;
}

bool near(int value, int expected) { return std::abs(value - expected) <= expected / 5; }

float map_axis(const StickAxis& axis, uint16_t value) {
    const int d = value - axis.center;
    return std::clamp(static_cast<float>(d) / static_cast<float>(d < 0 ? axis.below : axis.above), -1.0f, 1.0f);
}

}  // namespace

std::optional<Report> parse_report(Hand hand, const uint8_t* data, size_t size) {
    if (size < kInputSize) return std::nullopt;
    const uint8_t id = data[0];
    if (id != 0x21 && (id < 0x30 || id > 0x33)) return std::nullopt;

    Report r;
    r.timer = data[1];
    r.battery = std::min(static_cast<float>(data[2] >> 5) / 4, 1.0f);
    r.charging = (data[2] & 0x10) != 0;
    r.buttons = static_cast<uint32_t>(data[3]) | static_cast<uint32_t>(data[4]) << 8 |
                static_cast<uint32_t>(data[5]) << 16;
    const auto stick = read_pair(data + (hand == Hand::Left ? 6 : 9));
    r.stick_x = stick[0];
    r.stick_y = stick[1];

    if (id == 0x21) {
        if (size < kInputSize + 2) return r;
        Reply reply;
        reply.ok = (data[13] & 0x80) != 0;
        reply.subcommand = data[14];
        reply.size = std::min(size - 15, reply.data.size());
        std::memcpy(reply.data.data(), data + 15, reply.size);
        r.reply = reply;
    } else if (size >= kImuEnd) {
        r.has_imu = std::any_of(data + kInputSize, data + kImuEnd, [](uint8_t b) { return b != 0; });
        const uint8_t* p = data + kInputSize;
        for (RawImu& sample : r.imu) {
            for (int16_t& v : sample.accel) v = read_i16(p), p += 2;
            for (int16_t& v : sample.gyro) v = read_i16(p), p += 2;
        }
    }
    return r;
}

uint32_t map_buttons(Hand hand, uint32_t b) {
    struct Mapping {
        uint32_t from, to;
    };
    static constexpr Mapping kLeftMap[] = {
        {raw::kDown, button::kA},       {raw::kUp, button::kB},
        {raw::kLeft, button::kMenu},    {raw::kMinus | raw::kCapture, button::kSystem},
        {raw::kLeftStick, button::kStick}, {raw::kZl, button::kTrigger},
        {raw::kL, button::kGrip},
    };
    static constexpr Mapping kRightMap[] = {
        {raw::kA, button::kA},          {raw::kB, button::kB},
        {raw::kX, button::kMenu},       {raw::kPlus | raw::kHome, button::kSystem},
        {raw::kRightStick, button::kStick}, {raw::kZr, button::kTrigger},
        {raw::kR, button::kGrip},
    };
    uint32_t out = 0;
    for (const Mapping& m : hand == Hand::Left ? kLeftMap : kRightMap) {
        if (b & m.from) out |= m.to;
    }
    return out;
}

bool sl_held(Hand hand, uint32_t b) { return (b & (hand == Hand::Left ? raw::kLeftSl : raw::kRightSl)) != 0; }
bool sr_held(Hand hand, uint32_t b) { return (b & (hand == Hand::Left ? raw::kLeftSr : raw::kRightSr)) != 0; }

bool read_sticks(Hand hand, const uint8_t* data, size_t size, bool user, Calibration& out) {
    if (size < (user ? kUserSticks : kFactorySticks).size) return false;
    const uint8_t* p = data;
    if (user) {
        if (hand == Hand::Right) p += 11;
        if (!has_mark(p)) return false;
        p += 2;
    } else if (hand == Hand::Right) {
        p += 9;
    }
    // The two sticks store the same three pairs in a different order.
    const bool left = hand == Hand::Left;
    const auto above = read_pair(p + (left ? 0 : 6));
    const auto center = read_pair(p + (left ? 3 : 0));
    const auto below = read_pair(p + (left ? 6 : 3));
    const StickAxis x{center[0], below[0], above[0]};
    const StickAxis y{center[1], below[1], above[1]};
    if (!sensible(x) || !sensible(y)) return false;
    out.stick_x = x;
    out.stick_y = y;
    return true;
}

bool read_imu(const uint8_t* data, size_t size, bool user, Calibration& out) {
    if (size < (user ? kUserImu : kFactoryImu).size) return false;
    if (user && !has_mark(data)) return false;
    const uint8_t* p = user ? data + 2 : data;
    Calibration c = out;
    for (size_t i = 0; i < 3; ++i) {
        const int accel_origin = read_i16(p + 2 * i), accel_full = read_i16(p + 6 + 2 * i);
        const int gyro_offset = read_i16(p + 12 + 2 * i), gyro_full = read_i16(p + 18 + 2 * i);
        if (!near(accel_full - accel_origin, 16384) || !near(gyro_full - gyro_offset, 13371)) return false;
        c.accel_scale[i] = 4.0f / static_cast<float>(accel_full - accel_origin);
        c.gyro_offset[i] = static_cast<float>(gyro_offset);
        c.gyro_scale[i] = 936.0f / static_cast<float>(gyro_full - gyro_offset);
    }
    out = c;
    return true;
}

ImuSample convert_imu(Hand hand, const Calibration& c, const RawImu& imu) {
    std::array<float, 3> a{}, g{};
    for (size_t i = 0; i < 3; ++i) {
        // The sensor chip is mounted the other way round in the right Joy-Con.
        const float sign = hand == Hand::Right && i > 0 ? -1.0f : 1.0f;
        a[i] = sign * static_cast<float>(imu.accel[i]) * c.accel_scale[i];
        g[i] = sign * (static_cast<float>(imu.gyro[i]) - c.gyro_offset[i]) * c.gyro_scale[i] * kPi / 180;
    }
    // Now x points to the triggers, y left, z out of the buttons.
    return {{-a[1], a[2], -a[0]}, {-g[1], g[2], -g[0]}};
}

Stick convert_stick(const Calibration& c, uint16_t x, uint16_t y, float deadzone) {
    const Stick s{map_axis(c.stick_x, x), map_axis(c.stick_y, y)};
    const float size = std::hypot(s.x, s.y);
    if (size <= deadzone || size <= 0) return {};
    const float scale = (std::min(size, 1.0f) - deadzone) / (1 - deadzone) / size;
    return {s.x * scale, s.y * scale};
}

RumbleBytes encode_rumble(float frequency_hz, float amplitude) {
    if (!(amplitude > 0)) return kNoRumble;
    // The amplitude scale has three logarithmic parts. 100 is the most the console itself uses; more can damage the
    // actuators.
    const float a = std::min(amplitude, 1.0f);
    const float level = a > 0.23f    ? std::log2(a * 8.7f) * 32
                        : a > 0.117f ? std::log2(a * 17) * 16
                                     : std::log2(a / 0.0084f) * 4;
    const int amp = std::clamp(static_cast<int>(std::lround(level)), 1, 100);

    const float f = std::isfinite(frequency_hz) && frequency_hz > 0 ? frequency_hz : 160.0f;
    const auto code = [f](float low, float high) {
        return static_cast<int>(std::lround(std::log2(std::clamp(f, low, high) / 10) * 32));
    };
    const int high_band = (code(82, 1252) - 0x60) * 4;
    const int low_band = code(41, 626) - 0x40;
    return {static_cast<uint8_t>(high_band & 0xFF), static_cast<uint8_t>((high_band >> 8) + amp * 2),
            static_cast<uint8_t>(low_band | (amp & 1 ? 0x80 : 0)), static_cast<uint8_t>(0x40 + amp / 2)};
}

OutputReport make_rumble_report(Hand hand, uint8_t sequence, const RumbleBytes& rumble) {
    OutputReport out{};
    out[0] = 0x10;
    out[1] = sequence & 0x0F;
    const RumbleBytes& left = hand == Hand::Left ? rumble : kNoRumble;
    const RumbleBytes& right = hand == Hand::Right ? rumble : kNoRumble;
    std::copy(left.begin(), left.end(), out.begin() + 2);
    std::copy(right.begin(), right.end(), out.begin() + 6);
    return out;
}

OutputReport make_subcommand(Hand hand, uint8_t sequence, const RumbleBytes& rumble, uint8_t subcommand,
                             const uint8_t* arguments, size_t size) {
    OutputReport out = make_rumble_report(hand, sequence, rumble);
    out[0] = 0x01;
    out[10] = subcommand;
    std::copy_n(arguments, std::min(size, out.size() - 11), out.begin() + 11);
    return out;
}

}  // namespace ocl::joycon
