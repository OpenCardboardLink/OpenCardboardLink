#include "ocl/protocol.h"

#include <fstream>
#include <random>
#include <sstream>

#include "ocl/test.h"

using namespace ocl;
using namespace ocl::protocol;

namespace {

template <class T>
std::optional<T> round_trip(const T& message) {
    TransferWriter writer;
    CHECK(writer.add(message, 42));
    StreamReader reader;
    reader.append(writer.finish(42));
    const auto item = reader.next();
    if (!item) return std::nullopt;
    CHECK(item->header.timestamp_ns == 42);
    DecodeError error;
    auto decoded = decode(item->header, item->payload, error);
    if (!decoded || !std::holds_alternative<T>(*decoded)) return std::nullopt;
    return std::get<T>(*decoded);
}

std::vector<Message> one_of_each() {
    static const std::vector<uint8_t> data(100, 7);
    HeadPose head;
    head.tracked = true;
    DeviceInfo info;
    info.panel_width = info.max_video_width = 2560, info.panel_height = info.max_video_height = 1440;
    info.model = "Phone";
    VideoConfig video{1, Codec::H264, 2560, 1440, 60, 40000, {0, 0, 0, 1, 0x67}};
    VideoFrame frame{1, 2, 100, 0, true, 9, {}, data};
    return {Hello{1, 1, 5, "PC"}, HelloAck{}, info, HmdConfig{1280, 1440, 60000, 0.063f, {}}, ConfigUpdate{},
            ModeChange{}, AppStatus{AppState::Waiting, "Start SteamVR"}, Disconnect{}, WifiRequest{},
            WifiOffer{WifiState::Paired, 47810, {1}, {2}, {{192, 168, 1, 2}}, "PC"}, WifiLogin{}, head, ControllerPose{},
            ControllerHaptic{}, video, frame, VideoRequest{}, VideoStats{}, Ping{}, Pong{}, Padding{}};
}

}  // namespace

TEST(header_bytes_match_the_document) {
    TransferWriter writer;
    writer.add(Ping{0x0102030405060708}, 0x1112131415161718);
    const auto b = writer.finish(0);
    const std::vector<uint8_t> expected = {'O', 'C', 'L', 'P', 1, 0x30, 0, 0, 0, 0, 0, 0, 8, 0, 0, 0,
                                           0x18, 0x17, 0x16, 0x15, 0x14, 0x13, 0x12, 0x11, 8, 7, 6, 5, 4, 3, 2, 1};
    CHECK(std::equal(b.begin(), b.end(), expected.begin(), expected.end()));
}

TEST(values_survive) {
    HeadPose head;
    head.sample_time_ns = 123456789012345, head.orientation = from_yaw(1), head.angular_velocity = {1, -2, 3};
    head.tracked = true;
    const auto h = round_trip(head);
    CHECK(h && h->sample_time_ns == head.sample_time_ns && h->tracked && !h->has_position);
    CHECK_NEAR(h->orientation.y, head.orientation.y, 1e-6);
    CHECK_NEAR(h->angular_velocity.y, -2, 0);

    ControllerPose hand;
    hand.hand = Hand::Right, hand.connected = true, hand.battery_percent = 80, hand.buttons = button::kA | button::kGrip;
    hand.stick_y = -0.5f;
    const auto c = round_trip(hand);
    CHECK(c && c->hand == Hand::Right && c->battery_percent == 80 && c->buttons == hand.buttons);
    CHECK_NEAR(c->stick_y, -0.5, 0);

    const auto hello = round_trip(Hello{1, 3, 77, "Desk PC"});
    CHECK(hello && hello->max_version == 3 && hello->session == 77 && hello->name == "Desk PC");
}

TEST(h265_limit_is_optional) {
    DeviceInfo info;
    info.panel_width = 2560, info.panel_height = 1440, info.max_video_width = 1920, info.max_video_height = 1080;
    auto got = round_trip(info);
    CHECK(got && got->h265_width == 0 && got->h265_height == 0 && got->h265_fps == 0);
    info.h265_width = 2560, info.h265_height = 1440, info.h265_fps = 60;
    got = round_trip(info);
    CHECK(got && got->h265_width == 2560 && got->h265_height == 1440 && got->h265_fps == 60);
    info.h265_fps = 5;
    CHECK(!round_trip(info));
}

TEST(payload_sizes_match_the_document) {
    const size_t expected[] = {11, 8, 62, 44, 8, 1, 15, 1, 0, 75, 32, 52, 60, 12, 23, 144, 8, 36, 8, 24, 0};
    const auto messages = one_of_each();
    CHECK(messages.size() == std::size(expected));
    for (size_t i = 0; i < messages.size(); ++i) {
        TransferWriter writer;
        writer.add(messages[i], 0);
        CHECK_NEAR(writer.finish(0).size() - kHeaderSize, expected[i], 0);
    }
}

TEST(every_shortened_message_is_refused) {
    for (const auto& message : one_of_each()) {
        TransferWriter writer;
        writer.add(message, 0);
        const auto bytes = writer.finish(0);
        const auto payload = bytes.subspan(kHeaderSize);
        const uint8_t type = bytes[5];
        for (size_t size = 0; size < payload.size(); ++size) {
            DecodeError error;
            const auto m = decode({.type = type}, payload.first(size), error);
            // A video frame says its own size, so a shorter last piece is only an unfinished frame.
            if (type != static_cast<uint8_t>(Type::VideoFrame)) CHECK(!m && error == DecodeError::Malformed);
        }
        std::vector<uint8_t> longer(payload.begin(), payload.end());
        longer.insert(longer.end(), 4, 0xEE);
        DecodeError error;
        if (type != static_cast<uint8_t>(Type::VideoFrame)) CHECK(decode({.type = type}, longer, error).has_value());
    }
}

TEST(random_bytes_never_break_anything) {
    std::mt19937 random(1);
    for (int round = 0; round < 20000; ++round) {
        std::vector<uint8_t> payload(random() % 80);
        for (auto& b : payload) b = static_cast<uint8_t>(random());
        DecodeError error;
        const auto m = decode({.type = static_cast<uint8_t>(random() % 0x40)}, payload, error);
        CHECK(m.has_value() == (error == DecodeError::None));
        if (m)
            if (const auto* head = std::get_if<HeadPose>(&*m)) CHECK(finite(head->position));
    }
}

TEST(refuses_numbers_that_would_spread) {
    HeadPose head;
    head.angular_velocity.x = NAN;
    CHECK(!round_trip(head));
    head = {};
    head.orientation = {0, 0, 0, 0};
    CHECK(!round_trip(head));
    VideoConfig large{1, Codec::H264, 3840, 2160, 60, 1, {}};
    CHECK(!round_trip(large));
}

TEST(shared_test_data) {
    std::ifstream file(OCL_VECTORS);
    int seen = 0;
    for (std::string line; std::getline(file, line);) {
        if (line.empty() || line[0] == '#') continue;
        std::istringstream words(line);
        std::string result, name, hex;
        words >> result >> name >> hex;
        std::vector<uint8_t> bytes;
        for (size_t i = 0; i + 1 < hex.size(); i += 2)
            bytes.push_back(static_cast<uint8_t>(std::stoul(hex.substr(i, 2), nullptr, 16)));
        StreamReader reader;
        reader.append(bytes);
        const auto item = reader.next();
        DecodeError error = DecodeError::None;
        const auto message = item ? decode(item->header, item->payload, error) : std::nullopt;
        bool right = item && reader.skipped_bytes() == 0;
        if (result == "ok") {
            // What was read must also be written like this.
            TransferWriter writer;
            right = right && message && writer.add(*message, item->header.timestamp_ns);
            const auto again = writer.finish(0);
            right = right && again.size() >= bytes.size() && std::equal(bytes.begin(), bytes.end(), again.begin());
        } else {
            right = right && !message && error == DecodeError::Malformed;
        }
        if (!right) ocl::test::fail(OCL_VECTORS, 0, name);
        ++seen;
    }
    CHECK(seen == 34);
}

TEST(messages_split_anywhere_come_out_whole) {
    std::vector<uint8_t> stream;
    TransferWriter writer;
    for (int i = 0; i < 50; ++i) {
        writer.add(Ping{static_cast<uint64_t>(i)}, 0);
        const auto b = writer.finish(0);
        stream.insert(stream.end(), b.begin(), b.end());
        writer.clear();
    }
    StreamReader reader;
    int seen = 0;
    for (size_t at = 0; at < stream.size(); at += 7) {
        reader.append(std::span(stream).subspan(at, std::min<size_t>(7, stream.size() - at)));
        while (const auto item = reader.next()) {
            CHECK(item->header.sequence == static_cast<uint32_t>(seen));
            ++seen;
        }
    }
    CHECK(seen == 50 && reader.skipped_bytes() == 0);
}

TEST(finds_the_next_message_after_garbage) {
    std::vector<uint8_t> stream = {1, 2, 'O', 'C', 'L', 'P', 1, 0x30, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0xFF};
    const size_t garbage = stream.size();
    TransferWriter writer;
    writer.add(Ping{5}, 0);
    const auto b = writer.finish(0);
    stream.insert(stream.end(), b.begin(), b.end());
    StreamReader reader;
    reader.append(stream);
    const auto item = reader.next();
    CHECK(item && item->header.type == static_cast<uint8_t>(Type::Ping));
    CHECK(reader.skipped_bytes() == garbage);
}

TEST(transfers_end_with_a_short_packet) {
    for (size_t size = 1; size <= max_piece(0); size += 1) {
        const std::vector<uint8_t> data(size, 1);
        TransferWriter writer;
        CHECK(writer.add(VideoFrame{1, 1, static_cast<uint32_t>(size), 0, false, 0, {}, data}, 0));
        const auto b = writer.finish(0);
        CHECK(b.size() % kUsbPacket != 0 && b.size() <= kMaxTransfer);
    }
}

TEST(a_full_transfer_takes_nothing_more) {
    const std::vector<uint8_t> data(max_piece(0) + 1, 1);
    TransferWriter writer;
    CHECK(!writer.add(VideoFrame{1, 1, 99999, 0, false, 0, {}, data}, 0) && writer.empty());
    CHECK(writer.add(VideoFrame{1, 1, 99999, 0, false, 0, {}, std::span(data).first(max_piece(0))}, 0));
    CHECK(!writer.add(Ping{}, 0));
}

TEST(frames_are_put_back_together) {
    std::vector<uint8_t> data(100'000);
    for (size_t i = 0; i < data.size(); ++i) data[i] = static_cast<uint8_t>(i * 31);
    FrameAssembler assembler;
    size_t overhead = 0;
    for (uint32_t offset = 0; offset < data.size();) {
        const auto piece = std::span(data).subspan(offset, std::min(max_piece(offset), data.size() - offset));
        const auto m = round_trip(VideoFrame{1, 7, 100'000, offset, true, 55, from_yaw(1), piece});
        CHECK(m && m->data.empty() == false);
        // round_trip's reader is gone, so give the assembler the original bytes.
        const auto frame = assembler.add({1, 7, 100'000, offset, true, 55, from_yaw(1), piece});
        offset += static_cast<uint32_t>(piece.size());
        overhead += kHeaderSize + (offset == piece.size() ? kFirstFrameHeader : kFrameHeader);
        CHECK(frame.has_value() == (offset == data.size()));
        if (frame) CHECK(frame->data == data && frame->keyframe && frame->render_time_ns == 55);
    }
    CHECK(static_cast<double>(overhead) / static_cast<double>(data.size()) < 0.005);
    CHECK(!assembler.add({1, 8, 100'000, 500, true, 0, {}, std::span(data).first(10)}));
}

TEST_MAIN()
