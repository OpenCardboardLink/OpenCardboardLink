#pragma once

#include <array>

#include "ocl/hand.h"
#include "ocl/joycon.h"
#include "report.h"

namespace ocl::joycon {

/** Like yaw_of(), but also right when looking or pointing straight up or down. */
float heading(Quat q);

/** What the made-up position needs from one Joy-Con. */
struct Controls {
    Stick stick;
    bool sl = false, sr = false;
};

/** The made-up positions of hands and body: an arm model, and the sticks while SL or SR is held. */
class Arms {
public:
    explicit Arms(const JoyConSettings& settings);

    /** Which Joy-Cons were just recentered with SL and SR; the caller turns their yaw. */
    std::array<bool, 2> step(const std::array<Controls, 2>& controls, const Pose& head, float seconds);

    void recenter_hand(Hand hand);
    void recenter_all(const Pose& head);

    /** World position of a hand, with the body's movement. */
    Vec3 hand_position(Hand hand, Quat orientation) const;
    Vec3 body_offset() const { return body_; }
    /** The stick as the game sees it. */
    Stick stick(Hand hand) const { return hands_[static_cast<size_t>(hand)].stick; }

private:
    enum class Mode { Game, HandLevel, HandUp, Body, Off };
    struct Side {
        Vec3 offset;         // in the body's axes, so that it turns with the user
        Stick stick;
        Mode mode = Mode::Game;
        bool wait_for_center = false;
        float both_held = 0;  // seconds SL and SR have been held together
    };
    static Mode mode_of(const Controls& mine, const Controls& other);

    JoyConSettings settings_;
    std::array<Side, 2> hands_;
    Vec3 body_;
    Pose head_;
    float body_yaw_ = 0;
    bool has_head_ = false;
};

}  // namespace ocl::joycon
