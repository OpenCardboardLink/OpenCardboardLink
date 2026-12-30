#pragma once

#include <array>
#include <memory>
#include <string>

#include "ocl/hand.h"

namespace ocl {

/**
 * Settings of the simulated position. A Joy-Con only measures rotation (3DoF). Its position is made up: an arm model
 * moves the hand when the Joy-Con turns, and while a modifier is held the stick moves the hand or body instead.
 */
struct JoyConSettings {
    float hand_speed = 0.6f;          // m/s at full stick
    float body_speed = 0.8f;          // m/s at full stick
    float stick_deadzone = 0.12f;     // fraction of the travel
    float pointing_pitch_deg = 0;     // added to the controller's pitch, for a comfortable grip
    bool arm_model = true;
};

struct JoyConOutput {
    std::array<HandState, 2> hands;   // indexed by Hand
    Vec3 body_offset;                 // simulated movement of the head, in world axes; the caller adds it to the head
                                      // position. The hands already include it.
};

/**
 * Both Joy-Cons over Bluetooth. Finds them, reconnects them, and keeps reading on its own thread.
 * All methods may be called from any thread.
 */
class JoyCons {
public:
    virtual ~JoyCons() = default;

    /** Tells the arm model where the head is. `position` is without body_offset. Call for each head pose; cheap. */
    virtual void set_head(const Pose& head) = 0;

    /** The latest state, predicted to `target_time_ns` (now_ns() clock) by at most 50 ms. Never blocks on Bluetooth. */
    virtual JoyConOutput sample(uint64_t target_time_ns) = 0;

    virtual void rumble(const Haptic& haptic) = 0;

    /** Makes both point where the head looks, and moves hands and body back. The user can also do this on the Joy-Cons. */
    virtual void recenter() = 0;

    /** One line for the user: what is connected, or why it is not, such as missing permissions. */
    virtual std::string status() const = 0;
};

std::unique_ptr<JoyCons> make_joycons(const JoyConSettings& settings);

}  // namespace ocl
