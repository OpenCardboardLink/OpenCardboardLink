#pragma once

#include <optional>

#include "report.h"

namespace ocl::joycon {

/**
 * The conversation with one Joy-Con: asks for calibration and motion data, and rumbles. Has no I/O and no clock of its
 * own. The kernel's hid-nintendo driver talks to the same device, so answers to its questions arrive here too.
 */
class Link {
public:
    Link(Hand hand, uint64_t now_ns) : hand_(hand), opened_ns_(now_ns) {}

    /** Empty if the bytes are not a full input report. */
    std::optional<Report> on_report(const uint8_t* data, size_t size, uint64_t now_ns);

    /** The next report to write, if it is time for one. Call after each input report and every few 10 ms. */
    std::optional<OutputReport> next_output(uint64_t now_ns);

    /** Replaces the vibration that is running. */
    void rumble(const Haptic& haptic);
    /** A report that ends a vibration at once, if there is one. For closing the device. */
    std::optional<OutputReport> stop_rumble();

    /** False until calibration is read, or known to be unavailable. Motion data is of no use before that. */
    bool calibrated() const { return calibrated_; }
    const Calibration& calibration() const { return calibration_; }

private:
    enum class Step { Imu, Mode, Rumble, UserSticks, UserImu, FactorySticks, FactoryImu, Done };

    void on_reply(const Reply& reply, uint64_t now_ns);
    std::optional<OutputReport> next_setup(uint64_t now_ns);
    std::optional<OutputReport> next_rumble(uint64_t now_ns);
    void finish_step();

    Hand hand_;
    uint64_t opened_ns_;
    uint64_t last_input_ns_ = 0, last_imu_ns_ = 0, last_output_ns_ = 0;
    uint64_t last_subcommand_ns_ = 0, last_foreign_reply_ns_ = 0;
    uint8_t sequence_ = 0;

    Step step_ = Step::Imu;
    int attempts_ = 0;
    uint64_t asked_ns_ = 0;  // 0: the current step has not been sent
    bool calibrated_ = false;
    bool sticks_known_ = false, imu_known_ = false;
    Calibration calibration_;

    RumbleBytes rumble_ = kNoRumble;  // what the Joy-Con was last told, also repeated in subcommands
    std::optional<Haptic> new_haptic_;
    uint64_t rumble_end_ns_ = 0;
    int stops_to_send_ = 0;
};

}  // namespace ocl::joycon
