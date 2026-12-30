#include "tracker.h"

#include <chrono>

#include "decisions.h"
#include "ocl/clock.h"

namespace ocl::server {

namespace {

constexpr uint64_t kGoneAfter = 500 * kMs;

/** Where a hand is assumed to be, seen from the head and turned with its yaw only. */
constexpr Vec3 kHandOffset{0.2f, -0.4f, -0.35f};

}  // namespace

Tracker::Tracker(JoyCons* joycons, float eye_height_m, Output output)
    : joycons_(joycons), eye_height_(eye_height_m), output_(std::move(output)) {
    head_.pose.position = {0, eye_height_, 0};
    thread_ = std::thread([this] { run(); });
}

Tracker::~Tracker() {
    {
        const std::lock_guard lock(mutex_);
        stopping_ = true;
        changed_.notify_all();
    }
    thread_.join();
}

void Tracker::head_pose(const protocol::HeadPose& pose, uint64_t sampled_at, uint64_t now) {
    Pose head;
    {
        const std::lock_guard lock(mutex_);
        head_.tracked = pose.tracked;
        head_.pose.orientation = pose.orientation;
        head_.pose.position = {0, eye_height_, 0};
        if (pose.has_position) head_.pose.position = head_.pose.position + pose.position;
        head_.angular_velocity = pose.angular_velocity;
        head_.sample_time_ns = sampled_at;
        head_received_at_ = now;
        new_pose_ = true;
        head = head_.pose;
        changed_.notify_all();
    }
    if (joycons_) joycons_->set_head(head);
}

void Tracker::controller_pose(const protocol::ControllerPose& pose, uint64_t sampled_at, uint64_t now) {
    HandState s;
    s.connected = pose.connected;
    s.tracked = pose.tracked;
    s.pose.orientation = pose.orientation;
    s.angular_velocity = pose.angular_velocity;
    s.buttons = pose.buttons;
    s.stick_x = pose.stick_x;
    s.stick_y = pose.stick_y;
    s.trigger = pose.trigger;
    s.grip = pose.grip;
    s.battery = pose.battery_percent <= 100 ? static_cast<float>(pose.battery_percent) / 100.0f : -1.0f;
    s.sample_time_ns = sampled_at;
    const std::lock_guard lock(mutex_);
    phone_hands_[static_cast<size_t>(pose.hand)] = {s, now};
}

void Tracker::phone_gone() {
    const std::lock_guard lock(mutex_);
    head_.tracked = false;
    head_.angular_velocity = {};
    phone_hands_ = {};
}

bool Tracker::hand_is_joycon(Hand hand) const {
    const std::lock_guard lock(mutex_);
    return joycon_connected_[static_cast<size_t>(hand)];
}

HeadState Tracker::head() const {
    const std::lock_guard lock(mutex_);
    return head_;
}

ipc::Tracking Tracker::sample(uint64_t now) {
    JoyConOutput joycon;
    if (joycons_) joycon = joycons_->sample(now);

    const std::lock_guard lock(mutex_);
    ipc::Tracking t;
    t.head = head_;
    // A connection can stall for seconds before it counts as lost. Do not let the view drift on meanwhile.
    if (head_received_at_ == 0 || now - head_received_at_ > kGoneAfter) {
        t.head.tracked = false;
        t.head.angular_velocity = {};
    }
    t.head.pose.position = t.head.pose.position + joycon.body_offset;
    const Quat yaw = from_yaw(yaw_of(t.head.pose.orientation));
    for (size_t i = 0; i < 2; ++i) {
        joycon_connected_[i] = joycon.hands[i].connected;
        if (joycon.hands[i].connected) {
            t.hands[i] = joycon.hands[i];
        } else if (phone_hands_[i].received_at != 0 && now - phone_hands_[i].received_at <= kGoneAfter) {
            t.hands[i] = phone_hands_[i].state;
            Vec3 offset = kHandOffset;
            if (i == static_cast<size_t>(Hand::Left)) offset.x = -offset.x;
            t.hands[i].pose.position = t.head.pose.position + rotate(yaw, offset);
        }
    }
    return t;
}

void Tracker::run() {
    std::unique_lock lock(mutex_);
    while (!stopping_) {
        changed_.wait_for(lock, std::chrono::milliseconds(4), [&] { return stopping_ || new_pose_; });
        if (stopping_) return;
        new_pose_ = false;
        lock.unlock();
        output_(sample(now_ns()));
        lock.lock();
    }
}

}  // namespace ocl::server
