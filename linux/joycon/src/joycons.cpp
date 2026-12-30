#include "joycons.h"

#include <poll.h>
#include <sys/eventfd.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <cstring>
#include <mutex>
#include <optional>
#include <system_error>
#include <thread>

#include "arms.h"
#include "fusion.h"
#include "link.h"
#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::joycon {
namespace {

constexpr uint64_t kMs = 1'000'000;
constexpr uint64_t kScanNs = 1000 * kMs;
constexpr uint64_t kMaxPredictionNs = 50 * kMs;
constexpr uint64_t kStaleNs = 300 * kMs;   // after this, neither pose nor buttons are believed
constexpr uint64_t kSilentNs = 2000 * kMs; // after this, it counts as gone although the kernel still lists it

const char* name_of(size_t i) { return i == 0 ? "Left Joy-Con" : "Right Joy-Con"; }

JoyConSettings checked(JoyConSettings s) {
    const JoyConSettings d;
    const auto fix = [](float& value, float low, float high, float fallback) {
        value = std::isfinite(value) ? std::clamp(value, low, high) : fallback;
    };
    fix(s.hand_speed, 0, 5, d.hand_speed);
    fix(s.body_speed, 0, 5, d.body_speed);
    fix(s.stick_deadzone, 0, 0.9f, d.stick_deadzone);
    fix(s.pointing_pitch_deg, -90, 90, d.pointing_pitch_deg);
    return s;
}

/** Everything known about a Joy-Con while it is open. */
struct Device {
    Device(Hand hand, uint64_t now) : link(hand, now) {}
    Link link;
    ReportClock clock;
    Fusion fusion;
    float yaw = 0;             // turns the fusion's world into ours
    bool placed = false;       // yaw has been set
    uint64_t imu_time_ns = 0;  // when the newest motion sample was taken
    uint64_t imu_arrival_ns = 0;
    uint64_t input_ns = 0;     // 0: no input yet
    uint32_t buttons = 0;
    Stick stick;
    float battery = -1;
    bool charging = false;
};

class JoyConsImpl : public JoyCons {
public:
    JoyConsImpl(const JoyConSettings& settings, std::unique_ptr<Bus> bus)
        : settings_(checked(settings)),
          pitch_(from_axis_angle({1, 0, 0}, settings_.pointing_pitch_deg * kPi / 180)),
          bus_(std::move(bus)),
          arms_(settings_),
          wake_(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)) {
        problem_ = {"not found", "not found"};
        try {
            thread_ = std::thread([this] { run(); });
        } catch (const std::system_error&) {
            problem_ = {"not available, no thread could be started", "not available, no thread could be started"};
        }
    }

    ~JoyConsImpl() override {
        stop_ = true;
        const uint64_t one = 1;
        if (wake_ >= 0 && ::write(wake_, &one, sizeof one) < 0) log("Joy-Cons: could not wake the thread");
        if (thread_.joinable()) thread_.join();
        if (wake_ >= 0) ::close(wake_);
    }

    void set_head(const Pose& head) override {
        if (!finite(head.position) || !(norm(head.orientation) > 0.5f) || !std::isfinite(norm(head.orientation))) return;
        const std::lock_guard lock(mutex_);
        head_ = {normalized(head.orientation), head.position};
        if (has_head_) return;
        has_head_ = true;
        arms_.recenter_all(head_);
        for (size_t i = 0; i < 2; ++i) face_head(i);
    }

    JoyConOutput sample(uint64_t target_time_ns) override {
        const uint64_t now = now_ns();
        const std::lock_guard lock(mutex_);
        advance(now);
        JoyConOutput out;
        out.body_offset = arms_.body_offset();
        for (size_t i = 0; i < 2; ++i) out.hands[i] = hand_state(i, target_time_ns, now);
        return out;
    }

    void rumble(const Haptic& haptic) override {
        const size_t i = static_cast<size_t>(haptic.hand);
        const std::lock_guard lock(mutex_);
        if (i < 2 && devices_[i]) devices_[i]->link.rumble(haptic);
    }

    void recenter() override {
        const std::lock_guard lock(mutex_);
        arms_.recenter_all(head_);
        for (size_t i = 0; i < 2; ++i) face_head(i);
    }

    std::string status() const override {
        const uint64_t now = now_ns();
        const std::lock_guard lock(mutex_);
        if (!devices_[0] && !devices_[1] && problem_[0] == "not found" && problem_[1] == "not found") {
            return "No Joy-Con found. Pair them in the Bluetooth settings: hold the small round button on the rail "
                   "until the lights run.";
        }
        std::string text;
        for (size_t i = 0; i < 2; ++i) {
            if (i == 1) text += ". ";
            text += name_of(i);
            text += ": ";
            const auto& d = devices_[i];
            if (!d) {
                text += problem_[i];
            } else if (!heard(*d, now, kSilentNs)) {
                text += "opened, but it sends nothing";
            } else if (!usable(*d, now)) {
                text += "connected, waiting for motion data";
            } else {
                text += "connected, battery " + std::to_string(std::lround(d->battery * 100)) + " %";
                if (d->charging) text += ", charging";
            }
        }
        return text;
    }

private:
    // From here to run(): the caller holds mutex_.

    static bool heard(const Device& d, uint64_t now, uint64_t limit) {
        return d.input_ns != 0 && (now < d.input_ns || now - d.input_ns < limit);
    }

    static bool usable(const Device& d, uint64_t now) {
        return d.fusion.ready() && d.placed && (now < d.imu_arrival_ns || now - d.imu_arrival_ns < kStaleNs);
    }

    void face_head(size_t i) {
        auto& d = devices_[i];
        if (!d || !d->fusion.ready()) return;
        d->yaw = std::remainder(heading(head_.orientation) - heading(d->fusion.orientation() * pitch_), 2 * kPi);
        d->placed = true;
    }

    void advance(uint64_t now) {
        std::array<Controls, 2> controls;
        for (size_t i = 0; i < 2; ++i) {
            const auto& d = devices_[i];
            if (!d || !heard(*d, now, kStaleNs)) continue;
            const Hand hand = static_cast<Hand>(i);
            controls[i] = {d->stick, sl_held(hand, d->buttons), sr_held(hand, d->buttons)};
        }
        const float seconds = now > advanced_ns_ ? static_cast<float>(now - advanced_ns_) * 1e-9f : 0;
        advanced_ns_ = std::max(now, advanced_ns_);
        const auto recentered = arms_.step(controls, head_, seconds);
        for (size_t i = 0; i < 2; ++i) {
            if (!recentered[i]) continue;
            face_head(i);
            if (devices_[i]) devices_[i]->link.rumble({static_cast<Hand>(i), 0.12f, 160, 0.5f});
        }
    }

    HandState hand_state(size_t i, uint64_t target, uint64_t now) const {
        const Hand hand = static_cast<Hand>(i);
        HandState out;
        const auto& d = devices_[i];
        if (!d || !heard(*d, now, kSilentNs)) return out;
        out.connected = true;
        out.battery = d->battery;
        out.charging = d->charging;
        if (heard(*d, now, kStaleNs)) {
            out.buttons = map_buttons(hand, d->buttons);
            out.trigger = out.buttons & button::kTrigger ? 1.0f : 0.0f;
            out.grip = out.buttons & button::kGrip ? 1.0f : 0.0f;
            out.stick_x = arms_.stick(hand).x;
            out.stick_y = arms_.stick(hand).y;
        }
        out.tracked = usable(*d, now);
        out.sample_time_ns = d->imu_time_ns;
        const Quat world = from_yaw(d->yaw);
        Quat q = d->fusion.orientation();
        if (out.tracked) {
            const uint64_t ahead = target > d->imu_time_ns ? std::min(target - d->imu_time_ns, kMaxPredictionNs) : 0;
            const Vec3 rate = d->fusion.rate();
            out.angular_velocity = rotate(world * q, rate);
            q = q * from_angular_velocity(rate, static_cast<float>(ahead) * 1e-9f);
            out.sample_time_ns += ahead;
        }
        out.pose.orientation = normalized(world * q * pitch_);
        out.pose.position = arms_.hand_position(hand, out.pose.orientation);
        return out;
    }

    void on_report(size_t i, const uint8_t* data, size_t size, uint64_t now) {
        Device& d = *devices_[i];
        const auto report = d.link.on_report(data, size, now);
        if (!report) return;
        d.input_ns = now;
        d.buttons = report->buttons;
        d.battery = report->battery;
        d.charging = report->charging;
        // Without calibration a stick at rest can look pushed.
        if (d.link.calibrated()) {
            d.stick = convert_stick(d.link.calibration(), report->stick_x, report->stick_y, settings_.stick_deadzone);
        }
        if (report->has_imu && d.link.calibrated()) on_motion(i, *report, now);
        advance(now);
    }

    void on_motion(size_t i, const Report& report, uint64_t now) {
        Device& d = *devices_[i];
        const ReportClock::Step step = d.clock.on_report(report.timer, now);
        if (step.gap) d.fusion.after_gap();
        for (size_t k = 0; k < report.imu.size(); ++k) {
            const ImuSample s = convert_imu(static_cast<Hand>(i), d.link.calibration(), report.imu[k]);
            if (k == 0) d.fusion.bridge(s.gyro, step.lost_seconds);
            d.fusion.update(s.accel, s.gyro, step.sample_seconds);
        }
        d.imu_time_ns = step.time_ns;
        d.imu_arrival_ns = now;
        if (!d.placed) face_head(i);
    }

    // The thread. Only it touches fds_, and it holds mutex_ for no system call on a device.

    void run() {
        uint64_t next_scan = 0;
        while (!stop_) {
            const uint64_t now = now_ns();
            if (now >= next_scan) {
                if (fds_[0] < 0 || fds_[1] < 0) scan();
                next_scan = now + kScanNs;
            }
            std::array<pollfd, 3> polled{{{wake_, POLLIN, 0}, {fds_[0], POLLIN, 0}, {fds_[1], POLLIN, 0}}};
            const bool any_open = fds_[0] >= 0 || fds_[1] >= 0;
            const uint64_t later = now_ns();
            const int until_scan = next_scan > later ? static_cast<int>((next_scan - later) / kMs) + 1 : 0;
            if (poll(polled.data(), polled.size(), any_open ? std::min(until_scan, 20) : until_scan) < 0 &&
                errno != EINTR) {
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
            for (size_t i = 0; i < 2 && !stop_; ++i) {
                if (fds_[i] < 0) continue;
                if (polled[i + 1].revents != 0 && !read_all(i)) {
                    close_device(i);
                    log("%s disconnected", name_of(i));
                    continue;
                }
                write_next(i);
            }
        }
        for (size_t i = 0; i < 2; ++i) close_device(i);
    }

    void scan() {
        const auto found = bus_->scan();
        for (size_t i = 0; i < 2; ++i) {
            if (fds_[i] >= 0) continue;
            std::string problem = "not found";
            for (const FoundJoyCon& f : found) {
                if (static_cast<size_t>(f.hand) != i) continue;
                const int fd = bus_->open(f.path);
                if (fd >= 0) {
                    fds_[i] = fd;
                    const uint64_t now = now_ns();
                    {
                        const std::lock_guard lock(mutex_);
                        devices_[i].emplace(f.hand, now);
                    }
                    log("%s found", name_of(i));
                    break;
                }
                problem = fd == -EACCES || fd == -EPERM
                              ? "found, but you have no permission to use " + f.path +
                                    ". Install 71-opencardboardlink-joycon.rules in /etc/udev/rules.d, then reconnect it"
                              : "found, but " + f.path + " cannot be opened: " + std::strerror(-fd);
            }
            const std::lock_guard lock(mutex_);
            if (fds_[i] < 0 && problem != problem_[i] && problem != "not found") {
                log("%s %s", name_of(i), problem.c_str());
            }
            problem_[i] = problem;
        }
    }

    /** False if the device is gone. */
    bool read_all(size_t i) {
        // A limit, so that a device that never stops sending cannot keep the thread here.
        for (int count = 0; count < 64; ++count) {
            std::array<uint8_t, 400> data;
            const ssize_t size = ::read(fds_[i], data.data(), data.size());
            if (size < 0 && errno == EINTR) continue;
            if (size < 0) return errno == EAGAIN || errno == EWOULDBLOCK;
            if (size == 0) return false;
            const uint64_t now = now_ns();
            const std::lock_guard lock(mutex_);
            on_report(i, data.data(), static_cast<size_t>(size), now);
        }
        return true;
    }

    void write_next(size_t i) {
        std::optional<OutputReport> out;
        {
            const std::lock_guard lock(mutex_);
            out = devices_[i]->link.next_output(now_ns());
        }
        // A lost report is asked for again; a lost device shows up in read_all().
        if (out && ::write(fds_[i], out->data(), out->size()) < 0) return;
    }

    void close_device(size_t i) {
        if (fds_[i] < 0) return;
        std::optional<OutputReport> stop;
        {
            const std::lock_guard lock(mutex_);
            stop = devices_[i]->link.stop_rumble();
            devices_[i].reset();
            problem_[i] = "not found";
        }
        if (stop && ::write(fds_[i], stop->data(), stop->size()) < 0) log("%s did not take the last report", name_of(i));
        ::close(fds_[i]);
        fds_[i] = -1;
    }

    const JoyConSettings settings_;
    const Quat pitch_;
    const std::unique_ptr<Bus> bus_;  // used by the thread only
    std::array<int, 2> fds_{-1, -1};

    mutable std::mutex mutex_;  // guards everything below up to wake_
    std::array<std::optional<Device>, 2> devices_;
    std::array<std::string, 2> problem_;
    Arms arms_;
    Pose head_;
    bool has_head_ = false;
    uint64_t advanced_ns_ = 0;

    const int wake_;
    std::atomic<bool> stop_ = false;
    std::thread thread_;
};

}  // namespace

std::unique_ptr<JoyCons> make_joycons(const JoyConSettings& settings, std::unique_ptr<Bus> bus) {
    return std::make_unique<JoyConsImpl>(settings, std::move(bus));
}

}  // namespace ocl::joycon

namespace ocl {

std::unique_ptr<JoyCons> make_joycons(const JoyConSettings& settings) {
    return joycon::make_joycons(settings, joycon::make_hidraw_bus());
}

}  // namespace ocl
