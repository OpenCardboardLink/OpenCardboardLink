#include "session.h"

#include "fakes.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::protocol;
using namespace ocl::server;
using namespace ocl::server::fakes;

namespace {

/** Runs a session on its own thread and records what it reports. */
class Runner : public SessionHandler {
public:
    explicit Runner(
        SessionTiming timing = {.hello = 20ms, .silence = 2000ms, .write = 200ms, .ping_fast = 5ms, .ping_slow = 50ms})
        : transport_(pipe.pc_end()), session_(*transport_, *this, timing), thread_([this] {
              end_ = session_.run(stop, [this] { return replaced.load(); });
              done = true;
          }) {}
    ~Runner() override {
        stop = true;
        thread_.join();
    }

    /** Answers the first HELLO and sends DEVICE_INFO. */
    void connect() {
        const auto hello = pipe.expect<Hello>();
        if (!hello) return;
        pipe.send(HelloAck{kVersion, HelloStatus::Ok, hello->session});
        pipe.send(note4());
    }

    /** How it ended, once it did. */
    std::optional<SessionEnd> wait_end(std::chrono::milliseconds limit = 5s) {
        return eventually([&] { return done.load(); }, limit) ? std::optional(end_) : std::nullopt;
    }

    Pipe pipe;
    std::atomic<bool> stop{false}, done{false}, replaced{false};
    std::atomic<int> ready{0}, gone{0}, poses{0}, hands{0}, requests{0}, updates{0};
    std::atomic<int> mode{-1};
    std::atomic<uint64_t> pose_time{0}, decoded_time{0};
    Session& session() { return session_; }

private:
    void phone_ready(const DeviceInfo&, const std::shared_ptr<Sender>& sender) override {
        ++ready;
        sender->send(HmdConfig{1280, 1440});
    }
    void mode_changed(Mode m) override { mode = static_cast<int>(m); }
    void head_pose(const HeadPose&, uint64_t sampled_at) override {
        pose_time = sampled_at;
        ++poses;
    }
    void controller_pose(const ControllerPose&, uint64_t, uint64_t) override { ++hands; }
    void config_update(const ConfigUpdate&) override { ++updates; }
    void video_request(const VideoRequest&) override { ++requests; }
    void video_stats(const VideoStats& s) override { decoded_time = s.decoded_ns; }
    void wifi_request() override {}
    void phone_gone() override { ++gone; }

    std::unique_ptr<Transport> transport_;
    Session session_;
    SessionEnd end_{};
    std::thread thread_;
};

}  // namespace

TEST(handshake) {
    Runner r;
    r.connect();
    CHECK(r.pipe.expect<HmdConfig>());
    CHECK(r.ready == 1);
    r.pipe.send(ModeChange{Mode::Streaming});
    r.pipe.send(ControllerPose{});
    r.pipe.send(VideoRequest{});
    r.pipe.send(ConfigUpdate{});
    CHECK(eventually([&] { return r.updates == 1; }));
    CHECK(r.mode == 1 && r.hands == 1 && r.requests == 1);
    r.stop = true;
    const auto bye = r.pipe.expect<Disconnect>();
    CHECK(bye && bye->reason == DisconnectReason::Closing);
    CHECK(r.wait_end() == SessionEnd::Stopped && r.gone == 1);
}

TEST(another_phone_takes_over) {
    Runner r;
    r.connect();
    CHECK(r.pipe.expect<HmdConfig>());
    r.replaced = true;
    const auto bye = r.pipe.expect<Disconnect>();
    CHECK(bye && bye->reason == DisconnectReason::Replaced);
    CHECK(r.wait_end() == SessionEnd::Replaced && r.gone == 1);

    Runner unanswered;  // the app is not open on the phone at the cable
    CHECK(unanswered.pipe.expect<Hello>());
    unanswered.replaced = true;
    CHECK(unanswered.wait_end() == SessionEnd::Replaced && unanswered.gone == 0);
}

TEST(hello_is_repeated_with_the_same_number) {
    Runner r;
    const auto first = r.pipe.expect<Hello>(), second = r.pipe.expect<Hello>();
    CHECK(first && second && first->session == second->session);
}

TEST(leftovers_of_an_old_session_are_ignored) {
    Runner r;
    const auto hello = r.pipe.expect<Hello>();
    CHECK(hello.has_value());
    r.pipe.send(std::vector<uint8_t>{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12});  // the end of a message
    r.pipe.send(HeadPose{});
    r.pipe.send(note4());
    r.pipe.send(Disconnect{});
    r.pipe.send(HelloAck{kVersion, HelloStatus::Ok, hello->session + 1});
    r.pipe.send(HelloAck{kVersion, HelloStatus::Refused, hello->session + 1});
    CHECK(r.pipe.expect<Hello>() && r.pipe.expect<Hello>() && r.pipe.expect<Hello>());
    CHECK(r.ready == 0 && r.poses == 0 && !r.done);
    r.pipe.send(HelloAck{kVersion, HelloStatus::Ok, hello->session});
    r.pipe.send(HelloAck{kVersion, HelloStatus::Ok, hello->session});  // answers the second HELLO
    r.pipe.send(note4());
    CHECK(r.pipe.expect<HmdConfig>() && !r.done);
}

TEST(refusals) {
    for (const auto& [status, version, end] : {std::tuple{HelloStatus::Refused, 1, SessionEnd::Refused},
                                               std::tuple{HelloStatus::UnsupportedVersion, 1, SessionEnd::OtherVersion},
                                               std::tuple{HelloStatus::Ok, 2, SessionEnd::OtherVersion}}) {
        Runner r;
        const auto hello = r.pipe.expect<Hello>();
        r.pipe.send(HelloAck{static_cast<uint16_t>(version), status, hello ? hello->session : 0});
        CHECK(r.wait_end() == end && r.gone == 0);
    }
}

TEST(app_that_is_not_open_yet) {
    Runner r;
    r.pipe.set_capacity(0);
    CHECK(r.wait_end() == SessionEnd::NotOpen && r.pipe.closed());
}

TEST(garbage_ends_the_session) {
    Runner r;
    r.connect();
    CHECK(r.pipe.expect<HmdConfig>());
    r.pipe.send(std::vector<uint8_t>(100, 0x11));
    const auto bye = r.pipe.expect<Disconnect>();
    CHECK(bye && bye->reason == DisconnectReason::ProtocolError);
    CHECK(r.wait_end() == SessionEnd::ProtocolError && r.gone == 1);
}

TEST(malformed_message_ends_the_session_but_an_unknown_one_does_not) {
    Runner r;
    r.connect();
    CHECK(r.pipe.expect<HmdConfig>());
    TransferWriter writer;
    writer.add(HeadPose{}, 0);
    auto bytes = writer.finish(0);
    std::vector<uint8_t> message(bytes.begin(), bytes.end());
    message[5] = 0x7E;  // type
    r.pipe.send(message);
    r.pipe.send(HeadPose{});
    CHECK(eventually([&] { return r.poses == 1; }) && !r.done);
    message[5] = static_cast<uint8_t>(Type::DeviceInfo);  // which is longer
    r.pipe.send(message);
    CHECK(r.wait_end() == SessionEnd::ProtocolError);
}

TEST(silence_ends_the_session) {
    Runner r({.hello = 20ms, .silence = 150ms, .write = 200ms, .ping_fast = 5ms, .ping_slow = 50ms, .flush = 50ms});
    r.connect();
    CHECK(r.pipe.expect<HmdConfig>());
    CHECK(r.wait_end() == SessionEnd::Silent && r.gone == 1);
}

TEST(phone_leaves) {
    Runner r;
    r.connect();
    CHECK(r.pipe.expect<HmdConfig>());
    r.pipe.send(Disconnect{DisconnectReason::UserRequest});
    CHECK(r.wait_end() == SessionEnd::PhoneLeft && r.session().phone_reason() == DisconnectReason::UserRequest);
}

TEST(cable_is_pulled) {
    Runner r;
    r.connect();
    CHECK(r.pipe.expect<HmdConfig>());
    r.pipe.close();
    CHECK(r.wait_end() == SessionEnd::Closed && r.gone == 1);
}

TEST(ping_is_answered) {
    Runner r;
    r.connect();
    r.pipe.send(Ping{12345});
    const auto pong = r.pipe.expect<Pong>();
    CHECK(pong && pong->ping_sent_ns == 12345 && pong->received_ns <= pong->sent_ns && pong->sent_ns <= now_ns());
}

TEST(phone_times_become_pc_times) {
    Runner r;
    r.connect();
    const uint64_t offset = 777'000'000 * kMs;
    r.pipe.send(HeadPose{.sample_time_ns = 5});  // no clock yet: now
    CHECK(eventually([&] { return r.poses == 1; }) && now_ns() - r.pose_time < 2000 * kMs);
    for (int i = 0; i < 5; ++i) {
        const auto ping = r.pipe.expect<Ping>();
        CHECK(ping.has_value());
        if (!ping) return;
        const uint64_t t = now_ns() + offset;
        r.pipe.send(Pong{ping->sent_ns, t, t});
    }
    const uint64_t sampled = now_ns();
    r.pipe.send(HeadPose{.sample_time_ns = sampled + offset - 10 * kMs});
    r.pipe.send(VideoStats{.decoded_ns = sampled + offset});
    CHECK(eventually([&] { return r.decoded_time != 0; }));
    CHECK_NEAR(double(int64_t(r.pose_time - sampled)) / 1e6, -10, 5);
    CHECK_NEAR(double(int64_t(r.decoded_time - sampled)) / 1e6, 0, 5);
}

TEST_MAIN()
