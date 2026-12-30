#include "sender.h"

#include "fakes.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::protocol;
using namespace ocl::server;
using namespace ocl::server::fakes;

namespace {

/** Types of the messages in one transfer. */
std::vector<Type> types(const std::vector<uint8_t>& transfer) {
    StreamReader reader;
    reader.append(transfer);
    std::vector<Type> out;
    while (const auto item = reader.next()) out.push_back(static_cast<Type>(item->header.type));
    return out;
}

Sender::Frame frame(size_t size) {
    Sender::Frame f;
    f.stream = 1, f.frame = 7, f.keyframe = true, f.render_time_ns = 99;
    f.data.resize(size);
    for (size_t i = 0; i < size; ++i) f.data[i] = static_cast<uint8_t>(i * 7);
    return f;
}

}  // namespace

TEST(frame_arrives_in_pieces_after_its_config) {
    Pipe pipe;
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 1s);
    auto f = frame(100'000);
    const auto data = f.data;
    f.config = VideoConfig{.stream = 1, .width = 640, .height = 480};
    std::atomic<bool> sent{false};
    f.on_sent = [&](uint64_t) { sent = true; };
    CHECK(sender.send_frame(std::move(f)));
    CHECK(eventually([&] { return sent.load(); }));
    CHECK((types(*pipe.next_transfer()) == std::vector{Type::VideoConfig}));
    FrameAssembler assembler;
    std::optional<FrameAssembler::Frame> got;
    int transfers = 0;
    while (!got) {
        const auto transfer = pipe.next_transfer();
        CHECK(transfer && transfer->size() <= kMaxTransfer && transfer->size() % kUsbPacket != 0);
        if (!transfer) return;
        ++transfers;
        StreamReader reader;
        reader.append(*transfer);
        const auto item = reader.next();
        DecodeError error{};
        got = assembler.add(std::get<VideoFrame>(*decode(item->header, item->payload, error)));
    }
    CHECK(transfers == 7 && got->data == data && got->frame == 7 && got->render_time_ns == 99);
}

TEST(control_goes_before_the_rest_of_a_frame) {
    Pipe pipe;
    pipe.set_capacity(1);
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 5s);
    CHECK(sender.send_frame(frame(200'000)));
    // Wait until the first piece is on the wire and the second one waits in write().
    CHECK(eventually([&] {
        const std::lock_guard lock(pipe.wire->mutex);
        return !pipe.wire->to_phone.empty();
    }));
    std::this_thread::sleep_for(20ms);
    CHECK(sender.send(Pong{1, 2, 0}) && sender.send(ControllerHaptic{}) && sender.send(HmdConfig{1280, 1440}));
    int video_before = 0;
    for (;;) {
        const auto t = types(*pipe.next_transfer());
        if (t[0] == Type::VideoFrame) {
            ++video_before;
            continue;
        }
        CHECK(t.size() >= 3 && t[0] == Type::Pong && t[1] == Type::ControllerHaptic &&
              t[2] == Type::HmdConfig);  // in one transfer
        break;
    }
    CHECK(video_before <= 3);  // of 13
    CHECK(types(*pipe.next_transfer())[0] == Type::VideoFrame);
}

TEST(one_frame_at_a_time) {
    Pipe pipe;
    pipe.set_capacity(0);
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 5s);
    CHECK(sender.send_frame(frame(10)));
    CHECK(!sender.send_frame(frame(10)));
}

TEST(times_are_those_of_sending) {
    Pipe pipe;
    pipe.set_capacity(0);
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 5s);
    sender.send(HmdConfig{1280, 1440});  // is stuck in write()
    std::this_thread::sleep_for(10ms);
    sender.send(Ping{});
    std::this_thread::sleep_for(30ms);
    const uint64_t released = now_ns();
    pipe.set_capacity(100);
    const auto ping = pipe.expect<Ping>();
    CHECK(ping && ping->sent_ns >= released);
}

TEST(queue_is_bounded) {
    Pipe pipe;
    pipe.set_capacity(0);
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 5s);
    size_t accepted = 0;
    // More than fit in the queue means that the sender thread took the first ones, and is now stuck in write(). Before that it
    // could still empty the queue at any moment.
    CHECK(eventually([&] {
        accepted += sender.send(Pong{});
        return accepted > Sender::kMaxControl;
    }));
    for (int i = 0; i < 1000; ++i) accepted += sender.send(Pong{});
    CHECK(accepted <= Sender::kMaxControl * 3 && !sender.failure());  // at most what is being written, too
    CHECK(!sender.send(AppStatus{}) && sender.failure());             // this one may not get lost
}

TEST(write_failures_are_reported) {
    Pipe pipe;
    pipe.set_capacity(0);
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 30ms);
    sender.send(Ping{});
    CHECK(eventually([&] { return sender.failure().has_value(); }));
    CHECK(sender.failure() == Transport::Status::Timeout && !sender.send(Ping{}));
}

TEST(finish_says_goodbye_and_closes) {
    Pipe pipe;
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 1s);
    sender.send(AppStatus{AppState::Waiting, "x"});
    sender.finish(DisconnectReason::ProtocolError, 1s);
    CHECK(pipe.closed() && !sender.send(Ping{}));
    CHECK(pipe.expect<AppStatus>());
    const auto bye = pipe.expect<Disconnect>();
    CHECK(bye && bye->reason == DisconnectReason::ProtocolError);
}

TEST(finish_does_not_wait_for_a_stuck_phone) {
    Pipe pipe;
    pipe.set_capacity(0);
    const auto transport = pipe.pc_end();
    Sender sender(*transport, 60s);
    sender.send_frame(frame(100));
    const uint64_t begin = now_ns();
    sender.finish(DisconnectReason::Closing, 50ms);
    CHECK(now_ns() - begin < 5'000 * kMs);
}

TEST_MAIN()
