#pragma once

#include <array>
#include <cstdint>
#include <vector>

#include "report.h"

/** Builds the reports a Joy-Con sends. */
namespace ocl::joycon::fake {

struct Input {
    uint8_t timer = 0;
    uint8_t battery = 0x8E;  // full, not charging
    uint32_t buttons = 0;
    uint16_t stick_x = 2000, stick_y = 2000;
    std::array<int16_t, 3> accel{0, 0, 4096}, gyro{};
};

inline std::array<uint8_t, 49> input_report(Hand hand, const Input& in) {
    std::array<uint8_t, 49> r{};
    r[0] = 0x30;
    r[1] = in.timer;
    r[2] = in.battery;
    for (size_t i = 0; i < 3; ++i) r[3 + i] = static_cast<uint8_t>(in.buttons >> (8 * i));
    const size_t stick = hand == Hand::Left ? 6 : 9;
    r[stick] = static_cast<uint8_t>(in.stick_x);
    r[stick + 1] = static_cast<uint8_t>((in.stick_x >> 8 & 0x0F) | in.stick_y << 4);
    r[stick + 2] = static_cast<uint8_t>(in.stick_y >> 4);
    size_t at = 13;
    for (int sample = 0; sample < 3; ++sample) {
        for (const auto* values : {&in.accel, &in.gyro}) {
            for (const int16_t v : *values) {
                r[at++] = static_cast<uint8_t>(v);
                r[at++] = static_cast<uint8_t>(static_cast<uint16_t>(v) >> 8);
            }
        }
    }
    return r;
}

/** The answer to a subcommand. The flash is erased, except for what `flash` returns true for. */
template <class Flash>
std::array<uint8_t, 49> reply_to(Hand hand, const Input& in, const OutputReport& request, Flash flash) {
    auto r = input_report(hand, in);
    r[0] = 0x21;
    std::fill(r.begin() + 13, r.end(), uint8_t{0});
    r[13] = 0x80;
    r[14] = request[10];
    if (request[10] == kReadFlash) {
        r[13] = 0x90;
        std::copy_n(request.begin() + 11, 5, r.begin() + 15);
        const uint32_t address = static_cast<uint32_t>(request[11]) | static_cast<uint32_t>(request[12]) << 8;
        std::vector<uint8_t> bytes(request[15], 0xFF);
        flash(address, bytes);
        for (size_t i = 0; i < bytes.size() && 20 + i < r.size(); ++i) r[20 + i] = bytes[i];
    }
    return r;
}

inline std::array<uint8_t, 49> reply_to(Hand hand, const Input& in, const OutputReport& request) {
    return reply_to(hand, in, request, [](uint32_t, std::vector<uint8_t>&) {});
}

}  // namespace ocl::joycon::fake
