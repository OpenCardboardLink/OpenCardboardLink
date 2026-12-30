#pragma once

#include <array>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <mutex>
#include <thread>

#include "ocl/ipc.h"
#include "ocl/joycon.h"
#include "ocl/protocol.h"

namespace ocl::server {

/**
 * Joins the phone's head pose with the hands, and passes both on: at once after each head pose, and at least every 4
 * ms. All methods may be called from any thread.
 */
class Tracker {
public:
    using Output = std::function<void(const ipc::Tracking&)>;

    /** `joycons` may be null. `output` is called on the tracker's thread, without any lock held. */
    Tracker(JoyCons* joycons, float eye_height_m, Output output);
    ~Tracker();

    void head_pose(const protocol::HeadPose& pose, uint64_t sampled_at, uint64_t now);
    void controller_pose(const protocol::ControllerPose& pose, uint64_t sampled_at, uint64_t now);
    void phone_gone();

    /** Whether haptics for that hand go to a Joy-Con and not to the phone. */
    bool hand_is_joycon(Hand hand) const;
    HeadState head() const;

    /** Everything as of `now`. For the thread and for tests. */
    ipc::Tracking sample(uint64_t now);

private:
    struct PhoneHand {
        HandState state;  // without a position
        uint64_t received_at = 0;
    };
    void run();

    JoyCons* const joycons_;
    const float eye_height_;
    const Output output_;

    mutable std::mutex mutex_;  // guards everything below
    std::condition_variable changed_;
    bool stopping_ = false;
    bool new_pose_ = false;
    HeadState head_;  // without body_offset
    uint64_t head_received_at_ = 0;
    std::array<PhoneHand, 2> phone_hands_;
    std::array<bool, 2> joycon_connected_{};

    std::thread thread_;
};

}  // namespace ocl::server
