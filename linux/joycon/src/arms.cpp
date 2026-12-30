#include "arms.h"

#include <algorithm>
#include <cmath>

namespace ocl::joycon {
namespace {

// Meters from the eyes of a standing adult, in the body's axes, for the right side.
constexpr Vec3 kShoulder{0.18f, -0.22f, 0.02f};
constexpr Vec3 kElbow{0.21f, -0.48f, -0.02f};
constexpr float kForearm = 0.25f;     // elbow to wrist
constexpr float kPalm = 0.08f;        // wrist to the middle of the Joy-Con
constexpr float kReach = 0.72f;       // shoulder to hand
constexpr float kForearmShare = 0.7f; // how much of a turn comes from the forearm; the wrist does the rest

constexpr float kTurnSeconds = 0.4f;  // the body follows the head's yaw this slowly
constexpr float kRecenterSeconds = 0.5f;

constexpr float kBodySide = 2, kBodyDown = -1.2f, kBodyUp = 0.5f;

Vec3 mirrored(Vec3 v, Hand hand) { return hand == Hand::Left ? Vec3{-v.x, v.y, v.z} : v; }

Vec3 within_reach(Vec3 hand_position, Hand hand) {
    const Vec3 shoulder = mirrored(kShoulder, hand);
    const Vec3 arm = hand_position - shoulder;
    const float size = length(arm);
    return size > kReach ? shoulder + arm * (kReach / size) : hand_position;
}

Vec3 resting_hand(Hand hand) { return mirrored(kElbow, hand) + Vec3{0, 0, -(kForearm + kPalm)}; }

}  // namespace

float heading(Quat q) {
    const Vec3 forward = rotate(q, {0, 0, -1});
    if (std::hypot(forward.x, forward.z) > 0.3f) return std::atan2(-forward.x, -forward.z);
    const Vec3 up = rotate(q, {0, 1, 0});
    return forward.y > 0 ? std::atan2(up.x, up.z) : std::atan2(-up.x, -up.z);
}

Arms::Arms(const JoyConSettings& settings) : settings_(settings) {}

Arms::Mode Arms::mode_of(const Controls& mine, const Controls& other) {
    if (mine.sl && mine.sr) return Mode::Off;
    if (mine.sr) return Mode::HandUp;
    if (mine.sl) return other.sl && !other.sr ? Mode::Body : Mode::HandLevel;
    return Mode::Game;
}

std::array<bool, 2> Arms::step(const std::array<Controls, 2>& controls, const Pose& head, float seconds) {
    seconds = std::isfinite(seconds) ? std::clamp(seconds, 0.0f, 0.1f) : 0;
    head_ = head;
    const float head_yaw = heading(head.orientation);
    if (!has_head_) body_yaw_ = head_yaw;
    has_head_ = true;
    const float behind = std::remainder(head_yaw - body_yaw_, 2 * kPi);
    body_yaw_ = std::remainder(body_yaw_ + behind * (1 - std::exp(-seconds / kTurnSeconds)), 2 * kPi);

    std::array<bool, 2> recentered{};
    for (size_t i = 0; i < 2; ++i) {
        const Hand hand = static_cast<Hand>(i);
        const Controls& c = controls[i];
        Side& side = hands_[i];

        const Mode mode = mode_of(c, controls[1 - i]);
        const bool centered = c.stick.x == 0 && c.stick.y == 0;
        // A stick that is still pushed when the modifier is let go must not suddenly steer the game or the hand.
        if (mode != side.mode && (mode == Mode::Game || side.mode == Mode::Body)) side.wait_for_center = true;
        if (centered) side.wait_for_center = false;
        side.mode = mode;
        const Stick stick = side.wait_for_center ? Stick{} : c.stick;
        side.stick = mode == Mode::Game ? stick : Stick{};

        const float hand_step = settings_.hand_speed * seconds, body_step = settings_.body_speed * seconds;
        if (mode == Mode::HandLevel || mode == Mode::HandUp) {
            const Vec3 move = mode == Mode::HandLevel ? Vec3{stick.x, 0, -stick.y} : Vec3{stick.x, stick.y, 0};
            const Vec3 rest = resting_hand(hand);
            const Vec3 moved = side.offset + rotate(from_yaw(head_yaw - body_yaw_), move * hand_step);
            side.offset = within_reach(rest + moved, hand) - rest;
        } else if (mode == Mode::Body) {
            const Vec3 move = hand == Hand::Left ? rotate(from_yaw(head_yaw), Vec3{stick.x, 0, -stick.y})
                                                 : Vec3{0, stick.y, 0};
            body_ = body_ + move * body_step;
            body_.x = std::clamp(body_.x, -kBodySide, kBodySide);
            body_.y = std::clamp(body_.y, kBodyDown, kBodyUp);
            body_.z = std::clamp(body_.z, -kBodySide, kBodySide);
        }

        const float before = side.both_held;
        side.both_held = c.sl && c.sr ? before + seconds : 0;
        recentered[i] = before < kRecenterSeconds && side.both_held >= kRecenterSeconds;
    }
    for (size_t i = 0; i < 2; ++i) {
        if (!recentered[i]) continue;
        recenter_hand(static_cast<Hand>(i));
        if (hands_[1 - i].both_held >= kRecenterSeconds) body_ = {};
    }
    return recentered;
}

void Arms::recenter_hand(Hand hand) { hands_[static_cast<size_t>(hand)].offset = {}; }

void Arms::recenter_all(const Pose& head) {
    recenter_hand(Hand::Left);
    recenter_hand(Hand::Right);
    body_ = {};
    head_ = head;
    body_yaw_ = heading(head.orientation);
    has_head_ = true;
}

Vec3 Arms::hand_position(Hand hand, Quat orientation) const {
    const Side& side = hands_[static_cast<size_t>(hand)];
    const Quat body = from_yaw(body_yaw_);
    Vec3 local = resting_hand(hand);
    if (settings_.arm_model) {
        const Vec3 ahead{0, 0, -1};
        const Vec3 pointing = rotate(conjugate(body) * orientation, ahead);
        // With a share above one half this cannot become zero, not even when pointing backwards.
        const Vec3 forearm = ahead * (1 - kForearmShare) + pointing * kForearmShare;
        local = mirrored(kElbow, hand) + forearm * (kForearm / length(forearm)) + pointing * kPalm;
    }
    return head_.position + body_ + rotate(body, within_reach(local + side.offset, hand));
}

}  // namespace ocl::joycon
