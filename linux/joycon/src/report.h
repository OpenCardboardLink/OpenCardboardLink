#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>

#include "ocl/hand.h"

/** The bytes a Joy-Con sends and receives. No state, no I/O. */
namespace ocl::joycon {

/** Bits of Report::buttons: the three button bytes of a report, first byte lowest. */
namespace raw {
inline constexpr uint32_t kY = 1u << 0, kX = 1u << 1, kB = 1u << 2, kA = 1u << 3;
inline constexpr uint32_t kRightSr = 1u << 4, kRightSl = 1u << 5, kR = 1u << 6, kZr = 1u << 7;
inline constexpr uint32_t kMinus = 1u << 8, kPlus = 1u << 9, kRightStick = 1u << 10, kLeftStick = 1u << 11;
inline constexpr uint32_t kHome = 1u << 12, kCapture = 1u << 13;
inline constexpr uint32_t kDown = 1u << 16, kUp = 1u << 17, kRight = 1u << 18, kLeft = 1u << 19;
inline constexpr uint32_t kLeftSr = 1u << 20, kLeftSl = 1u << 21, kL = 1u << 22, kZl = 1u << 23;
}  // namespace raw

struct RawImu {
    std::array<int16_t, 3> accel{}, gyro{};
};

/** Answer to a subcommand. Other programs and the kernel send subcommands too, so it may not be ours. */
struct Reply {
    bool ok = false;
    uint8_t subcommand = 0;
    std::array<uint8_t, 35> data{};
    size_t size = 0;
};

struct Report {
    uint8_t timer = 0;
    uint32_t buttons = 0;
    uint16_t stick_x = 0, stick_y = 0;  // 12 bits, not calibrated
    float battery = 0;                  // 0..1
    bool charging = false;
    bool has_imu = false;               // false too if the motion sensor is off, which gives zeros
    std::array<RawImu, 3> imu;          // oldest first
    std::optional<Reply> reply;
};

/** Empty if this is not a full input report. */
std::optional<Report> parse_report(Hand hand, const uint8_t* data, size_t size);

uint32_t map_buttons(Hand hand, uint32_t raw_buttons);
bool sl_held(Hand hand, uint32_t raw_buttons);
bool sr_held(Hand hand, uint32_t raw_buttons);

struct StickAxis {
    int center = 2000, below = 1500, above = 1500;
};

struct Calibration {
    StickAxis stick_x, stick_y;
    std::array<float, 3> accel_scale{4.0f / 16384, 4.0f / 16384, 4.0f / 16384};  // g per step
    std::array<float, 3> gyro_offset{};                                          // steps
    std::array<float, 3> gyro_scale{936.0f / 13371, 936.0f / 13371, 936.0f / 13371};  // degrees/s per step
};

/** Where calibration lies in the flash memory. The user blocks begin with a mark that says whether they are filled. */
struct FlashBlock {
    uint32_t address;
    uint8_t size;
};
inline constexpr FlashBlock kUserSticks{0x8010, 22};
inline constexpr FlashBlock kUserImu{0x8026, 26};
inline constexpr FlashBlock kFactoryImu{0x6020, 24};
inline constexpr FlashBlock kFactorySticks{0x603D, 18};

/** Each returns false, and leaves the calibration alone, if the bytes are missing or make no sense. */
bool read_sticks(Hand hand, const uint8_t* data, size_t size, bool user, Calibration& out);
bool read_imu(const uint8_t* data, size_t size, bool user, Calibration& out);

struct ImuSample {
    Vec3 accel;  // g; points up at rest
    Vec3 gyro;   // rad/s
};

/** In our axes: +x right, +y out of the buttons, -z towards the triggers. */
ImuSample convert_imu(Hand hand, const Calibration& calibration, const RawImu& imu);

struct Stick {
    float x = 0, y = 0;
};

/** -1..1 with a round deadzone; the edge of the deadzone is 0. */
Stick convert_stick(const Calibration& calibration, uint16_t x, uint16_t y, float deadzone);

using RumbleBytes = std::array<uint8_t, 4>;
inline constexpr RumbleBytes kNoRumble{0x00, 0x01, 0x40, 0x40};
RumbleBytes encode_rumble(float frequency_hz, float amplitude);

using OutputReport = std::array<uint8_t, 49>;
inline constexpr uint8_t kReadFlash = 0x10, kSetMode = 0x03, kEnableImu = 0x40, kEnableRumble = 0x48;

OutputReport make_rumble_report(Hand hand, uint8_t sequence, const RumbleBytes& rumble);
OutputReport make_subcommand(Hand hand, uint8_t sequence, const RumbleBytes& rumble, uint8_t subcommand,
                             const uint8_t* arguments, size_t size);

}  // namespace ocl::joycon
