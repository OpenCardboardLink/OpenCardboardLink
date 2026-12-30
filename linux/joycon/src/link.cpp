#include "link.h"

#include <algorithm>
#include <cmath>

namespace ocl::joycon {
namespace {

constexpr uint64_t kMs = 1'000'000;
// Joy-Cons drop the connection when they are sent too much. The kernel's driver waits as long between subcommands.
constexpr uint64_t kSubcommandPauseNs = 60 * kMs;
constexpr uint64_t kRumblePauseNs = 30 * kMs;
constexpr uint64_t kRumbleRefreshNs = 50 * kMs;  // a vibration dies down by itself when not repeated
constexpr uint64_t kReplyTimeoutNs = 400 * kMs;
constexpr uint64_t kQuietNs = 500 * kMs;
constexpr uint64_t kLongestWaitNs = 5000 * kMs;
constexpr uint64_t kNoImuNs = 1500 * kMs;
constexpr int kAttempts = 3;
constexpr int kStops = 3;
constexpr float kShortPulse = 0.04f, kLongestRumble = 5;

FlashBlock block_of(int step_after_rumble) {
    constexpr FlashBlock kBlocks[] = {kUserSticks, kUserImu, kFactorySticks, kFactoryImu};
    return kBlocks[step_after_rumble];
}

}  // namespace

std::optional<Report> Link::on_report(const uint8_t* data, size_t size, uint64_t now_ns) {
    last_input_ns_ = now_ns;
    auto report = parse_report(hand_, data, size);
    if (!report) return report;
    if (report->has_imu) last_imu_ns_ = now_ns;
    if (report->reply) on_reply(*report->reply, now_ns);
    return report;
}

void Link::on_reply(const Reply& reply, uint64_t now_ns) {
    if (asked_ns_ == 0) {
        last_foreign_reply_ns_ = now_ns;
        return;
    }
    switch (step_) {
        case Step::Imu:
            if (reply.ok && reply.subcommand == kEnableImu) finish_step();
            return;
        case Step::Mode:
            if (reply.ok && reply.subcommand == kSetMode) finish_step();
            return;
        case Step::Rumble:
            if (reply.ok && reply.subcommand == kEnableRumble) finish_step();
            return;
        case Step::Done:
            return;
        default:
            break;
    }
    if (!reply.ok || reply.subcommand != kReadFlash || reply.size < 5) return;
    const FlashBlock block = block_of(static_cast<int>(step_) - static_cast<int>(Step::UserSticks));
    const uint8_t* d = reply.data.data();
    const uint32_t address = static_cast<uint32_t>(d[0]) | static_cast<uint32_t>(d[1]) << 8 |
                             static_cast<uint32_t>(d[2]) << 16 | static_cast<uint32_t>(d[3]) << 24;
    if (address != block.address || d[4] != block.size) return;  // the kernel reads the flash too
    const uint8_t* bytes = d + 5;
    const size_t size = std::min<size_t>(reply.size - 5, block.size);
    if (step_ == Step::UserSticks) sticks_known_ = read_sticks(hand_, bytes, size, true, calibration_);
    if (step_ == Step::UserImu) imu_known_ = read_imu(bytes, size, true, calibration_);
    if (step_ == Step::FactorySticks) sticks_known_ = read_sticks(hand_, bytes, size, false, calibration_);
    if (step_ == Step::FactoryImu) imu_known_ = read_imu(bytes, size, false, calibration_);
    finish_step();
}

void Link::finish_step() {
    asked_ns_ = 0;
    attempts_ = 0;
    if (step_ == Step::Rumble && calibrated_) {
        step_ = Step::Done;
        return;
    }
    if (step_ != Step::Done) step_ = static_cast<Step>(static_cast<int>(step_) + 1);
    if (step_ == Step::FactorySticks && sticks_known_) step_ = Step::FactoryImu;
    if (step_ == Step::FactoryImu && imu_known_) step_ = Step::Done;
    if (step_ == Step::Done) calibrated_ = true;
}

std::optional<OutputReport> Link::next_output(uint64_t now_ns) {
    // Right after an input report, sending collides least with what the Joy-Con sends.
    const uint64_t since_input = now_ns - last_input_ns_;
    if (since_input > 2 * kMs && since_input < 50 * kMs) return std::nullopt;
    if (now_ns - last_output_ns_ < kRumblePauseNs) return std::nullopt;
    auto out = next_setup(now_ns);  // it carries the running vibration along
    if (!out) out = next_rumble(now_ns);
    if (out) last_output_ns_ = now_ns;
    return out;
}

std::optional<OutputReport> Link::next_setup(uint64_t now_ns) {
    if (now_ns - last_subcommand_ns_ < kSubcommandPauseNs) return std::nullopt;
    if (asked_ns_ != 0) {
        if (now_ns - asked_ns_ < kReplyTimeoutNs) return std::nullopt;
        asked_ns_ = 0;
        if (attempts_ >= kAttempts) finish_step();
    }
    if (step_ == Step::Done) {
        // Something switched the motion sensor or the report mode off, or never heard us.
        if (now_ns - std::max(last_imu_ns_, last_subcommand_ns_) < kNoImuNs) return std::nullopt;
        step_ = Step::Imu;
    }
    // The kernel's driver starts at the same moment as we do and takes any flash answer for its own. Let it finish.
    const uint64_t quiet_since = std::max(opened_ns_, last_foreign_reply_ns_);
    if (!calibrated_ && step_ == Step::Imu && attempts_ == 0 && now_ns - quiet_since < kQuietNs &&
        now_ns - opened_ns_ < kLongestWaitNs) {
        return std::nullopt;
    }

    asked_ns_ = last_subcommand_ns_ = now_ns;
    ++attempts_;
    const uint8_t on = 1, full_mode = 0x30;
    switch (step_) {
        case Step::Imu:
            return make_subcommand(hand_, sequence_++, rumble_, kEnableImu, &on, 1);
        case Step::Mode:
            return make_subcommand(hand_, sequence_++, rumble_, kSetMode, &full_mode, 1);
        case Step::Rumble:
            return make_subcommand(hand_, sequence_++, rumble_, kEnableRumble, &on, 1);
        default:
            break;
    }
    const FlashBlock b = block_of(static_cast<int>(step_) - static_cast<int>(Step::UserSticks));
    const uint8_t arguments[5] = {static_cast<uint8_t>(b.address), static_cast<uint8_t>(b.address >> 8),
                                  static_cast<uint8_t>(b.address >> 16), static_cast<uint8_t>(b.address >> 24),
                                  b.size};
    return make_subcommand(hand_, sequence_++, rumble_, kReadFlash, arguments, sizeof arguments);
}

void Link::rumble(const Haptic& haptic) { new_haptic_ = haptic; }

std::optional<OutputReport> Link::next_rumble(uint64_t now_ns) {
    if (new_haptic_) {
        const Haptic h = *new_haptic_;
        new_haptic_.reset();
        const RumbleBytes bytes = encode_rumble(h.frequency_hz, h.amplitude);
        if (bytes != kNoRumble) {
            const float seconds = std::isfinite(h.duration_s) ? std::clamp(h.duration_s, kShortPulse, kLongestRumble)
                                                              : kShortPulse;
            rumble_ = bytes;
            rumble_end_ns_ = now_ns + static_cast<uint64_t>(seconds * 1e9f);
            stops_to_send_ = 0;
            return make_rumble_report(hand_, sequence_++, rumble_);
        }
        rumble_end_ns_ = now_ns;
    }
    if (rumble_ != kNoRumble) {
        if (now_ns >= rumble_end_ns_) {
            rumble_ = kNoRumble;
            stops_to_send_ = kStops;  // Bluetooth may lose one, and a motor that stays on is worse than two extra reports
        } else if (now_ns - last_output_ns_ < kRumbleRefreshNs) {
            return std::nullopt;
        } else {
            return make_rumble_report(hand_, sequence_++, rumble_);
        }
    }
    if (stops_to_send_ == 0) return std::nullopt;
    --stops_to_send_;
    return make_rumble_report(hand_, sequence_++, kNoRumble);
}

std::optional<OutputReport> Link::stop_rumble() {
    if (rumble_ == kNoRumble && stops_to_send_ == 0) return std::nullopt;
    rumble_ = kNoRumble;
    stops_to_send_ = 0;
    return make_rumble_report(hand_, sequence_++, kNoRumble);
}

}  // namespace ocl::joycon
