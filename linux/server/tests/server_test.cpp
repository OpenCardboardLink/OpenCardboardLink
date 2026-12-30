/** The whole program with a fake phone, encoder and Joy-Cons, and the real socket to a pretend SteamVR driver. */
#include "server.h"

#include <unistd.h>

#include "fakes.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::protocol;
using namespace ocl::server;
using namespace ocl::server::fakes;

namespace {

/** Phones the test plugs in. */
class Port : public Connector {
public:
    std::shared_ptr<Pipe> plug_in() {
        auto pipe = std::make_shared<Pipe>();
        const std::lock_guard lock(mutex_);
        waiting_.push_back(pipe);
        return pipe;
    }
    std::unique_ptr<Transport> try_connect(std::string&) override {
        const std::lock_guard lock(mutex_);
        if (waiting_.empty()) return nullptr;
        auto pipe = std::move(waiting_.front());
        waiting_.pop_front();
        return pipe->pc_end();
    }

private:
    std::mutex mutex_;
    std::deque<std::shared_ptr<Pipe>> waiting_;
};

struct FakeWifi : WirelessHost {
    std::mutex mutex;
    std::shared_ptr<Pipe> arrived;
    std::string paired;
    bool waiting() const override { return const_cast<FakeWifi*>(this)->peek(); }
    bool peek() {
        const std::lock_guard lock(mutex);
        return arrived != nullptr;
    }
    std::unique_ptr<Transport> take() override {
        const std::lock_guard lock(mutex);
        return arrived ? std::exchange(arrived, nullptr)->pc_end() : nullptr;
    }
    WifiOffer pair(const std::string& phone) override {
        const std::lock_guard lock(mutex);
        paired = phone;
        return {.port = 5, .key = {7}, .text = "PC"};
    }
};

struct FakeJoyCons : JoyCons {
    std::atomic<bool> left_connected{false};
    std::atomic<int> rumbles{0}, recenters{0}, heads{0};
    void set_head(const Pose&) override { ++heads; }
    JoyConOutput sample(uint64_t) override {
        JoyConOutput out;
        out.hands[0].connected = left_connected;
        out.hands[0].buttons = button::kMenu;
        out.body_offset = {0, 0, left_connected ? -1.0f : 0.0f};
        return out;
    }
    void rumble(const Haptic&) override { ++rumbles; }
    void recenter() override { ++recenters; }
    std::string status() const override { return "fake"; }
};

struct World {
    explicit World(bool test_pattern = false, bool with_wifi = true) {
        static int count = 0;
        name = "ocl-server-test." + std::to_string(getpid()) + "." + std::to_string(count++);
        auto connector = std::make_unique<Port>();
        port = connector.get();
        auto fake_joycons = std::make_unique<FakeJoyCons>();
        joycons = fake_joycons.get();
        Server::Parts parts;
        parts.connector = std::move(connector);
        parts.joycons = std::move(fake_joycons);
        if (with_wifi) {
            auto fake_wifi = std::make_unique<FakeWifi>();
            wifi = fake_wifi.get();
            parts.wifi = std::move(fake_wifi);
        }
        parts.make_encoder = fake_factory(encoders);
        std::string error;
        if (!test_pattern) parts.listener = ipc::Listener::open(error, name);
        server = std::make_unique<Server>(std::move(parts), Config{}, Server::Extras{.verbose = true});
        thread = std::thread([this] { server->run(stop); });
    }
    ~World() { shut_down(); }
    void shut_down() {
        stop = true;
        if (thread.joinable()) thread.join();
        server.reset();
    }

    /** Plugs in a phone and does the handshake. */
    std::shared_ptr<Pipe> phone(bool streaming = true) { return greet(port->plug_in(), streaming); }

    std::shared_ptr<Pipe> phone_over_wifi() {
        auto pipe = std::make_shared<Pipe>();
        {
            const std::lock_guard lock(wifi->mutex);
            wifi->arrived = pipe;
        }
        return greet(pipe, true);
    }

    std::shared_ptr<Pipe> greet(std::shared_ptr<Pipe> pipe, bool streaming, const DeviceInfo& info = note4(),
                                uint16_t eye_width = 1280, uint16_t eye_height = 1440) {
        const auto hello = pipe->expect<Hello>();
        CHECK(hello.has_value());
        if (!hello) return pipe;
        pipe->send(HelloAck{kVersion, HelloStatus::Ok, hello->session});
        pipe->send(info);
        if (streaming) pipe->send(ModeChange{Mode::Streaming});
        const auto hmd = pipe->expect<HmdConfig>();
        CHECK(hmd && hmd->eye_width == eye_width && hmd->eye_height == eye_height);
        // Its answer means that MODE_CHANGE was handled too. A single picture sent earlier would be dropped.
        pipe->send(Ping{});
        CHECK(pipe->expect<Pong>());
        return pipe;
    }

    std::string name;
    std::shared_ptr<EncoderLog> encoders = std::make_shared<EncoderLog>();
    Port* port = nullptr;
    FakeWifi* wifi = nullptr;
    FakeJoyCons* joycons = nullptr;
    std::atomic<bool> stop{false};
    std::unique_ptr<Server> server;
    std::thread thread;
};

/** SteamVR's side. */
struct Driver {
    explicit Driver(const std::string& name) {
        eventually([&] { return (channel = ipc::connect(name)) != nullptr; });
        CHECK(channel != nullptr);
    }
    /** The next message of that type for which the condition holds. */
    template <class T>
    std::optional<T> expect(const std::function<bool(const T&)>& condition = [](const T&) { return true; }) {
        const uint64_t end = now_ns() + 5000 * kMs;
        while (channel && now_ns() < end) {
            ipc::ToDriver message;
            ipc::Fd fd;
            if (channel->receive(message, fd, 100ms) == ipc::Status::Closed) break;
            if (const auto* m = std::get_if<T>(&message); m && condition(*m)) return *m;
        }
        return std::nullopt;
    }
    void share(uint32_t width, uint32_t height) {
        memory = ipc::FrameMemory::create(width, height);
        channel->send(memory->layout(), memory->fd());
    }
    std::unique_ptr<ipc::DriverEnd> channel;
    std::unique_ptr<ipc::FrameMemory> memory;
};

}  // namespace

TEST(steamvr_first_then_the_phone) {
    World w;
    Driver d(w.name);
    CHECK(!d.expect<ipc::Tracking>()->head.tracked);
    const auto phone = w.phone();
    const auto hmd = d.expect<ipc::HmdConfig>();
    CHECK(hmd && hmd->eye_width == 1280 && hmd->eye_height == 1440 && hmd->refresh_hz == 60);
    d.share(2560, 1440);
    d.channel->send(ipc::FrameReady{2, 1, now_ns(), from_yaw(0.5f)});
    const auto frame = phone->expect<VideoFrame>();
    CHECK(frame && frame->keyframe);
    if (frame) CHECK_NEAR(yaw_of(frame->head_orientation), 0.5, 1e-3);
    const auto done = d.expect<ipc::FrameDone>();
    CHECK(done && done->slot == 2);
}

TEST(phone_first_then_steamvr) {
    World w;
    const auto phone = w.phone();
    auto status = phone->expect<AppStatus>();
    CHECK(status && status->state == AppState::NoSteamVr);
    {
        Driver d(w.name);
        CHECK(d.expect<ipc::HmdConfig>());
        status = phone->expect<AppStatus>();
        CHECK(status && status->state == AppState::Waiting);
    }
    status = phone->expect<AppStatus>();  // SteamVR was closed
    CHECK(status && status->state == AppState::NoSteamVr);
    Driver again(w.name);
    CHECK(again.expect<ipc::HmdConfig>());
}

TEST(larger_picture_in_h265_if_the_pc_can) {
    auto info = note4();
    info.codecs = kCodecH264 | kCodecH265;
    info.max_video_width = 1920, info.max_video_height = 1080;
    info.h265_width = 2560, info.h265_height = 1440, info.h265_fps = 60;
    for (const bool hardware : {false, true}) {
        World w(true);
        w.encoders->hardware_h265 = hardware;
        const auto phone = hardware ? w.greet(w.port->plug_in(), true, info)
                                    : w.greet(w.port->plug_in(), true, info, 960, 1080);
        const auto config = phone->expect<VideoConfig>();
        CHECK(config && config->width == (hardware ? 2560 : 1920) && config->height == (hardware ? 1440 : 1080));
        CHECK(config && config->codec == (hardware ? Codec::H265 : Codec::H264));
    }
}

TEST(phone_comes_back) {
    World w;
    Driver d(w.name);
    d.share(2560, 1440);
    uint64_t id = 0;
    for (int i = 0; i < 3; ++i) {
        const auto phone = w.phone();
        d.channel->send(ipc::FrameReady{0, ++id, now_ns(), {}});
        CHECK(phone->expect<VideoConfig>());
        const auto frame = phone->expect<VideoFrame>();
        CHECK(frame && frame->keyframe);
        CHECK(d.expect<ipc::FrameDone>());
        phone->close();
    }
}

TEST(phone_is_paired_by_cable_and_comes_back_over_wifi) {
    World w;
    const auto cable = w.phone();
    cable->send(WifiRequest{});
    const auto offer = cable->expect<WifiOffer>();
    CHECK(offer && offer->state == WifiState::Paired && offer->key == WifiKey{7});
    CHECK(w.wifi->paired == "Test phone");

    const auto radio = w.phone_over_wifi();  // the phone at the cable has to go
    const auto bye = cable->expect<Disconnect>();
    CHECK(bye && bye->reason == DisconnectReason::Replaced);
    radio->send(WifiRequest{});  // never answered over the air
    CHECK(!radio->expect<WifiOffer>(200ms));

    const auto again = w.phone_over_wifi();
    const auto second_bye = radio->expect<Disconnect>();
    CHECK(second_bye && second_bye->reason == DisconnectReason::Replaced);
}

TEST(says_so_if_wifi_is_off) {
    World w(false, false);
    const auto phone = w.phone();
    phone->send(WifiRequest{});
    const auto offer = phone->expect<WifiOffer>();
    CHECK(offer && offer->state == WifiState::TurnedOff && !offer->text.empty() && offer->key == WifiKey{});
}

TEST(pictures_are_released_without_a_phone) {
    World w;
    Driver d(w.name);
    d.share(2560, 1440);
    for (uint32_t i = 0; i < 9; ++i) {
        d.channel->send(ipc::FrameReady{i % 3, i, now_ns(), {}});
        const auto done = d.expect<ipc::FrameDone>();
        CHECK(done && done->slot == i % 3);
    }
}

TEST(newer_picture_releases_the_waiting_one) {
    World w;
    Driver d(w.name);
    const auto phone = w.phone();
    d.share(2560, 1440);
    w.encoders->slow = true;
    d.channel->send(ipc::FrameReady{0, 1, now_ns(), {}});
    CHECK(eventually([&] { return w.encoders->frames == 1; }));
    d.channel->send(ipc::FrameReady{1, 2, now_ns(), {}});
    d.channel->send(ipc::FrameReady{2, 3, now_ns(), {}});
    auto done = d.expect<ipc::FrameDone>();
    CHECK(done && done->slot == 1);  // 0 is being encoded, 2 is next
    w.encoders->slow = false;
    done = d.expect<ipc::FrameDone>();
    CHECK(done && done->slot == 0);
}

TEST(head_and_hands_reach_steamvr) {
    World w;
    Driver d(w.name);
    const auto phone = w.phone();
    phone->send(HeadPose{.orientation = from_yaw(1), .tracked = true});
    auto t = d.expect<ipc::Tracking>([](const auto& m) { return m.head.tracked; });
    CHECK(t.has_value());
    if (!t) return;
    CHECK_NEAR(yaw_of(t->head.pose.orientation), 1, 1e-3);
    CHECK_NEAR(t->head.pose.position.y, 1.65, 1e-3);
    CHECK(!t->hands[0].connected && !t->hands[1].connected);

    // Hands of the phone, until a Joy-Con takes over one of them. The body moves with the Joy-Con.
    const auto send_hands = [&] {
        for (const Hand h : {Hand::Left, Hand::Right}) {
            phone->send(ControllerPose{.hand = h, .connected = true, .tracked = true, .buttons = button::kA});
        }
    };
    send_hands();
    t = d.expect<ipc::Tracking>([](const auto& m) { return m.hands[0].connected && m.hands[1].connected; });
    CHECK(t && t->hands[0].buttons == button::kA && length(t->hands[0].pose.position - t->head.pose.position) < 1);
    w.joycons->left_connected = true;
    send_hands();
    t = d.expect<ipc::Tracking>(
        [](const auto& m) { return m.hands[0].buttons == button::kMenu && m.hands[1].connected; });
    CHECK(t && t->hands[1].buttons == button::kA);
    if (t) CHECK_NEAR(t->head.pose.position.z, -1, 1e-3);
    t = d.expect<ipc::Tracking>([](const auto& m) { return !m.hands[1].connected; });  // 500 ms without a message
    CHECK(t && t->hands[0].connected);

    d.channel->send(Haptic{Hand::Left, 0.1f, 100, 1});
    d.channel->send(Haptic{Hand::Right, 100.0f, 1e9f, 5});
    const auto pulse = phone->expect<ControllerHaptic>();
    CHECK(pulse && pulse->hand == Hand::Right && pulse->duration_ms == 5000 && pulse->amplitude == 1);
    CHECK(w.joycons->rumbles == 1 && w.joycons->heads > 0);

    phone->send(ConfigUpdate{ConfigKey::Recenter});
    phone->send(ConfigUpdate{ConfigKey::IpdMeters, 0.07f});
    const auto hmd = phone->expect<HmdConfig>();
    CHECK(hmd && w.joycons->recenters == 1);
    if (hmd) CHECK_NEAR(hmd->ipd_m, 0.07, 1e-6);
    phone->close();
    CHECK(d.expect<ipc::Tracking>([](const auto& m) { return !m.head.tracked; }));
}

TEST(test_pattern_needs_no_steamvr) {
    World w(true);
    const auto phone = w.phone();
    for (int i = 0; i < 5; ++i) {
        const auto f = phone->expect<VideoFrame>();
        CHECK(f && f->keyframe == (i == 0));
        if (f) phone->send(VideoStats{.stream = f->stream, .frame = f->frame});
    }
    phone->send(ModeChange{Mode::Paused});
    w.stop = true;
    const auto bye = phone->expect<Disconnect>();
    CHECK(bye && bye->reason == DisconnectReason::Closing);
}

TEST(everything_ends_at_any_time) {
    for (int i = 0; i < 5; ++i) {
        World w;
        Driver d(w.name);
        const auto phone = w.phone();
        d.share(2560, 1440);
        w.encoders->frame_size = 300'000;
        phone->set_capacity(static_cast<size_t>(i));
        d.channel->send(ipc::FrameReady{0, 1, now_ns(), {}});
        std::this_thread::sleep_for(std::chrono::milliseconds(i * 5));
        const uint64_t begin = now_ns();
        w.shut_down();
        CHECK(now_ns() - begin < 3000 * kMs);
    }
}

TEST_MAIN()
