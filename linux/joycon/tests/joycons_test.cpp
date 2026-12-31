#include "joycons.h"

#include <sys/socket.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <chrono>
#include <functional>
#include <map>
#include <mutex>
#include <thread>

#include "arms.h"
#include "fake_joycon.h"
#include "fd_bus.h"
#include "ocl/clock.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::joycon;
using namespace std::chrono_literals;

namespace {

/** Both Joy-Cons, played by a thread at the other end of a socket. */
class FakeBus : public FdBus {
public:
    explicit FakeBus(std::shared_ptr<struct World> world) : world_(std::move(world)) {}
    std::vector<FoundJoyCon> scan() override;
    int open_fd(const std::string& path) override;

private:
    std::shared_ptr<struct World> world_;
};

struct World {
    std::mutex mutex;
    std::array<bool, 2> present{true, true};
    std::array<fake::Input, 2> input;
    std::array<int, 2> fds{-1, -1};
    int open_error = 0;
    std::array<int, 2> shaking{}, calm{};  // rumble reports with and without vibration
    std::atomic<bool> stop = false;
    std::thread thread{[this] { run(); }};

    World() {
        input[1].accel = {0, 0, -4096};  // the right sensor is mounted upside down
    }
    ~World() {
        stop = true;
        thread.join();
        for (const int fd : fds) {
            if (fd >= 0) ::close(fd);
        }
    }

    void run() {
        for (int tick = 0; !stop; ++tick) {
            {
                const std::lock_guard lock(mutex);
                for (size_t i = 0; i < 2; ++i) play(i, tick);
            }
            std::this_thread::sleep_for(15ms);
        }
    }

    void play(size_t i, int tick) {
        if (fds[i] < 0) return;
        if (!present[i]) {
            ::close(fds[i]);
            fds[i] = -1;
            return;
        }
        const Hand hand = static_cast<Hand>(i);
        input[i].timer = static_cast<uint8_t>(tick * 3);
        const auto report = fake::input_report(hand, input[i]);
        (void)!::send(fds[i], report.data(), report.size(), MSG_DONTWAIT | MSG_NOSIGNAL);
        OutputReport out;
        while (::recv(fds[i], out.data(), out.size(), MSG_DONTWAIT) == static_cast<ssize_t>(out.size())) {
            if (out[0] == 0x01) {
                const auto reply = fake::reply_to(hand, input[i], out);
                (void)!::send(fds[i], reply.data(), reply.size(), MSG_DONTWAIT | MSG_NOSIGNAL);
            } else {
                const bool neutral = std::equal(kNoRumble.begin(), kNoRumble.end(), out.begin() + (i == 0 ? 2 : 6));
                ++(neutral ? calm : shaking)[i];
            }
        }
    }

    void change(const std::function<void(World&)>& f) {
        const std::lock_guard lock(mutex);
        f(*this);
    }
};

std::vector<FoundJoyCon> FakeBus::scan() {
    const std::lock_guard lock(world_->mutex);
    std::vector<FoundJoyCon> found;
    if (world_->present[0]) found.push_back({"/dev/left", Hand::Left});
    if (world_->present[1]) found.push_back({"/dev/right", Hand::Right});
    return found;
}

int FakeBus::open_fd(const std::string& path) {
    const std::lock_guard lock(world_->mutex);
    if (world_->open_error != 0) return -world_->open_error;
    int pair[2];
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_NONBLOCK | SOCK_CLOEXEC, 0, pair) != 0) return -errno;
    world_->fds[path == "/dev/left" ? 0 : 1] = pair[1];
    return pair[0];
}

/** Waits generously, so that a slow machine does not fail the test. */
bool eventually(const std::function<bool()>& condition) {
    for (int i = 0; i < 1000; ++i) {
        if (condition()) return true;
        std::this_thread::sleep_for(10ms);
    }
    return false;
}

struct Fixture {
    std::shared_ptr<World> world = std::make_shared<World>();
    std::unique_ptr<JoyCons> joycons;
    explicit Fixture(const std::function<void(World&)>& prepare = [](World&) {}) {
        world->change(prepare);
        joycons = joycon::make_joycons(JoyConSettings{}, std::make_unique<FakeBus>(world));
    }
    HandState hand(size_t i) { return joycons->sample(now_ns()).hands[i]; }
    bool both_tracked() { return hand(0).tracked && hand(1).tracked; }
};

bool contains(const std::string& text, const char* part) { return text.find(part) != std::string::npos; }

}  // namespace

TEST(tracks_both_and_faces_where_the_head_looks) {
    Fixture f;
    f.joycons->set_head({from_yaw(1), {0, 1.6f, 0}});
    CHECK(eventually([&] { return f.both_tracked(); }));
    for (size_t i = 0; i < 2; ++i) {
        const HandState h = f.hand(i);
        CHECK(h.connected);
        CHECK_NEAR(yaw_of(h.pose.orientation), 1, 0.01);
        CHECK_NEAR(rotate(h.pose.orientation, {0, 1, 0}).y, 1, 1e-3);
        CHECK_NEAR(h.battery, 1, 1e-6);
        CHECK(h.pose.position.y < 1.4f && h.pose.position.y > 0.5f);
        CHECK(h.buttons == 0 && h.stick_x == 0);
        CHECK(h.sample_time_ns > now_ns() - 200'000'000);
    }
    CHECK(contains(f.joycons->status(), "Left Joy-Con: connected, battery 100 %"));
    CHECK(contains(f.joycons->status(), "Right Joy-Con: connected, battery 100 %"));

    f.joycons->set_head({{NAN, 0, 0, 1}, {}});
    f.joycons->set_head({{}, {INFINITY, 0, 0}});
    f.joycons->set_head({from_yaw(-1), {0, 1.6f, 0}});
    f.joycons->recenter();
    CHECK_NEAR(yaw_of(f.hand(0).pose.orientation), -1, 0.01);
}

TEST(predicts_at_most_50_ms) {
    Fixture f([](World& w) { w.input[0].gyro = {0, 0, 1000}; });  // 70 degrees/s to the left
    CHECK(eventually([&] { return f.both_tracked(); }));
    CHECK(eventually([&] { return f.hand(0).angular_velocity.y > 1.2f; }));
    // Two calls so close together that no report comes between them in at least one of the attempts.
    bool seen = false;
    for (int i = 0; i < 50 && !seen; ++i) {
        const HandState now = f.joycons->sample(0).hands[0];
        const HandState later = f.joycons->sample(now.sample_time_ns + 10'000'000'000).hands[0];
        if (later.sample_time_ns != now.sample_time_ns + 50'000'000) continue;
        const float turned = std::remainder(yaw_of(later.pose.orientation) - yaw_of(now.pose.orientation), 2 * kPi);
        CHECK_NEAR(turned, 70 * kPi / 180 * 0.05, 0.002);
        seen = true;
    }
    CHECK(seen);
}

TEST(buttons_and_modifiers) {
    Fixture f;
    CHECK(eventually([&] { return f.both_tracked(); }));
    f.world->change([](World& w) {
        w.input[1].buttons = raw::kZr | raw::kA;
        w.input[1].stick_y = 3500;
    });
    CHECK(eventually([&] { return f.hand(1).trigger == 1.0f; }));
    HandState h = f.hand(1);
    CHECK(h.buttons == (button::kTrigger | button::kA));
    CHECK_NEAR(h.stick_y, 1, 1e-4);
    CHECK(h.grip == 0);
    f.world->change([](World& w) {
        w.input[1].buttons = raw::kRightSl;
        w.input[0].buttons = raw::kLeftSl;
        w.input[1].stick_y = 500;
    });
    CHECK(eventually([&] { return f.joycons->sample(now_ns()).body_offset.y < -0.1f; }));
    h = f.hand(1);
    CHECK(h.buttons == 0 && h.stick_y == 0);
    f.world->change([](World& w) {
        w.input[1].stick_y = 2000;
        w.input[0].buttons = raw::kLeftSl | raw::kLeftSr;
        w.input[1].buttons = raw::kRightSl | raw::kRightSr;
    });
    CHECK(eventually([&] { return f.joycons->sample(now_ns()).body_offset.y == 0; }));
    // Both confirm with a vibration that ends.
    CHECK(eventually([&] {
        const std::lock_guard lock(f.world->mutex);
        return f.world->shaking[0] > 0 && f.world->shaking[1] > 0 && f.world->calm[0] == 3 && f.world->calm[1] == 3;
    }));
}

TEST(reconnects) {
    Fixture f([](World& w) { w.present[1] = false; });
    CHECK(eventually([&] { return f.hand(0).tracked; }));
    CHECK(!f.hand(1).connected);
    CHECK(contains(f.joycons->status(), "Right Joy-Con: not found"));
    f.world->change([](World& w) { w.present = {false, true}; });
    CHECK(eventually([&] { return !f.hand(0).connected && f.hand(1).tracked; }));
    f.world->change([](World& w) { w.present = {false, false}; });
    CHECK(eventually([&] { return contains(f.joycons->status(), "No Joy-Con found"); }));
    f.world->change([](World& w) { w.present = {true, true}; });
    CHECK(eventually([&] { return f.both_tracked(); }));
}

TEST(says_what_is_wrong) {
    Fixture f([](World& w) { w.open_error = EACCES; });
    CHECK(eventually([&] { return contains(f.joycons->status(), "no permission"); }));
    CHECK(contains(f.joycons->status(), "71-opencardboardlink-joycon.rules"));
    CHECK(!f.hand(0).connected);
    f.world->change([](World& w) { w.open_error = 0; });
    CHECK(eventually([&] { return f.both_tracked(); }));
}

TEST(ending_stops_rumble_and_is_quick) {
    Fixture f;
    CHECK(eventually([&] { return f.both_tracked(); }));
    f.joycons->rumble({Hand::Left, 5, 160, 1});
    f.joycons->rumble({static_cast<Hand>(7), 5, 160, 1});
    CHECK(eventually([&] {
        const std::lock_guard lock(f.world->mutex);
        return f.world->shaking[0] > 2;
    }));
    const uint64_t before = now_ns();
    f.joycons.reset();
    CHECK(now_ns() - before < 500'000'000);
    CHECK(eventually([&] {
        const std::lock_guard lock(f.world->mutex);
        return f.world->calm[0] == 1;
    }));
}

TEST(many_threads) {
    Fixture f;
    std::atomic<bool> stop = false;
    std::vector<std::thread> threads;
    threads.emplace_back([&] {
        for (float yaw = 0; !stop; yaw += 0.01f) f.joycons->set_head({from_yaw(yaw), {0, 1.6f, 0}});
    });
    threads.emplace_back([&] {
        while (!stop) {
            const JoyConOutput out = f.joycons->sample(now_ns() + 20'000'000);
            for (const HandState& h : out.hands) CHECK(finite(h.pose.position));
        }
    });
    threads.emplace_back([&] {
        while (!stop) {
            f.joycons->rumble({Hand::Right, 0.01f, 200, 0.5f});
            f.joycons->recenter();
            CHECK(!f.joycons->status().empty());
        }
    });
    for (int i = 0; i < 6; ++i) {
        std::this_thread::sleep_for(400ms);
        f.world->change([&](World& w) { w.present[0] = i % 2 != 0; });
    }
    stop = true;
    for (std::thread& t : threads) t.join();
}

TEST(real_bus_without_devices) {
    const auto joycons = ocl::make_joycons(JoyConSettings{});
    CHECK(!joycons->status().empty());
    CHECK(finite(joycons->sample(now_ns()).hands[0].pose.position));
}

TEST_MAIN()
