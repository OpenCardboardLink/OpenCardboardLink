#pragma once

#include <cstdint>

#include "ocl/math.h"

namespace ocl {

enum class Hand : uint8_t { Left = 0, Right = 1 };

/** Buttons of a VR controller, whatever device they come from. Same bits in the OCL Protocol. */
namespace button {
inline constexpr uint32_t kA = 1u << 0;       // lower face button
inline constexpr uint32_t kB = 1u << 1;       // upper face button
inline constexpr uint32_t kSystem = 1u << 2;  // opens the SteamVR menu
inline constexpr uint32_t kMenu = 1u << 3;    // application menu
inline constexpr uint32_t kStick = 1u << 4;   // stick pressed
inline constexpr uint32_t kTrigger = 1u << 5;
inline constexpr uint32_t kGrip = 1u << 6;
inline constexpr uint32_t kAll = (1u << 7) - 1;
}  // namespace button

struct HandState {
    bool connected = false;
    bool tracked = false;             // orientation is usable
    Pose pose;                        // -z points where the controller points
    Vec3 angular_velocity;            // rad/s, world axes
    uint32_t buttons = 0;
    float stick_x = 0, stick_y = 0;   // -1..1, up and right positive
    float trigger = 0, grip = 0;      // 0..1
    float battery = -1;               // 0..1, negative if unknown
    bool charging = false;
    uint64_t sample_time_ns = 0;      // now_ns() clock
};

struct HeadState {
    bool tracked = false;
    Pose pose;
    Vec3 angular_velocity;            // rad/s, world axes
    uint64_t sample_time_ns = 0;      // now_ns() clock
};

struct Haptic {
    Hand hand = Hand::Left;
    float duration_s = 0;             // 0: one short pulse
    float frequency_hz = 0;           // 0: whatever suits the device
    float amplitude = 0;              // 0..1
};

}  // namespace ocl
