#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <span>
#include <string>
#include <variant>
#include <vector>

#include "ocl/hand.h"
#include "ocl/math.h"

/** OCL Protocol, version 1. docs/PROTOCOL.md is the specification; change both together. */
namespace ocl::protocol {

inline constexpr uint16_t kVersion = 1;
inline constexpr uint32_t kMagic = 0x504C434F;  // "OCLP" in memory order
inline constexpr size_t kHeaderSize = 24;
inline constexpr size_t kUsbPacket = 64;       // full speed; high speed uses 512, which is a multiple
inline constexpr size_t kMaxTransfer = 16383;   // one less than Android's 16384-byte USB buffer
inline constexpr size_t kMaxPayload = 16320;    // a full message plus PADDING still fits in one transfer
inline constexpr size_t kMaxText = 64;
inline constexpr size_t kMaxCodecConfig = 1024;
inline constexpr size_t kMaxAddresses = 8;
inline constexpr uint32_t kMaxFrameSize = 8u << 20;
/** The Galaxy Note 4's screen. Nothing larger is ever streamed. */
inline constexpr uint16_t kMaxVideoWidth = 2560, kMaxVideoHeight = 1440;

enum class Type : uint8_t {
    Hello = 0x01,
    HelloAck = 0x02,
    DeviceInfo = 0x03,
    HmdConfig = 0x04,
    ConfigUpdate = 0x05,
    ModeChange = 0x06,
    AppStatus = 0x07,
    Disconnect = 0x08,
    WifiRequest = 0x09,
    WifiOffer = 0x0A,
    WifiLogin = 0x0B,
    HeadPose = 0x10,
    ControllerPose = 0x11,
    ControllerHaptic = 0x12,
    VideoConfig = 0x20,
    VideoFrame = 0x21,
    VideoRequest = 0x22,
    VideoStats = 0x23,
    Ping = 0x30,
    Pong = 0x31,
    Padding = 0x3F,
};

struct Header {
    uint8_t version = kVersion;
    uint8_t type = 0;
    uint16_t flags = 0;       // none defined yet; receivers ignore them
    uint32_t sequence = 0;
    uint32_t payload_size = 0;
    uint64_t timestamp_ns = 0;
};

struct Hello {
    uint16_t min_version = kVersion, max_version = kVersion;
    uint32_t session = 0;
    std::string name;
};

enum class HelloStatus : uint16_t { Ok = 0, UnsupportedVersion = 1, Refused = 2 };

struct HelloAck {
    uint16_t version = kVersion;
    HelloStatus status = HelloStatus::Ok;
    uint32_t session = 0;
};

/** Tangents from the view axis to each edge, positive outwards. */
struct Fov {
    float left = 1, right = 1, top = 1, bottom = 1;
};

inline constexpr uint32_t kCodecH264 = 1u << 0;
inline constexpr uint32_t kCodecH265 = 1u << 1;

struct DeviceInfo {
    uint16_t panel_width = 0, panel_height = 0;
    uint32_t refresh_mhz = 60000;  // millihertz
    uint32_t codecs = kCodecH264;
    uint16_t max_video_width = 0, max_video_height = 0;  // in every codec it decodes
    uint16_t max_video_fps = 60;
    uint16_t h265_width = 0, h265_height = 0, h265_fps = 0;  // more than that in H.265; 0 if not
    float ipd_m = 0.063f;
    std::array<Fov, 2> fov;
    std::string model;
};

struct HmdConfig {
    uint16_t eye_width = 0, eye_height = 0;
    uint32_t refresh_mhz = 60000;
    float ipd_m = 0.063f;
    std::array<Fov, 2> fov;
};

enum class ConfigKey : uint8_t { BitrateKbps = 1, IpdMeters = 2, Recenter = 3 };

struct ConfigUpdate {
    ConfigKey key = ConfigKey::BitrateKbps;  // unknown keys are ignored
    float value = 0;
};

enum class Mode : uint8_t { Standalone = 0, Streaming = 1, Paused = 2 };

struct ModeChange {
    Mode mode = Mode::Standalone;
};

enum class AppState : uint8_t { NoSteamVr = 0, Waiting = 1, Streaming = 2, Problem = 3 };

struct AppStatus {
    AppState state = AppState::NoSteamVr;
    std::string text;
};

enum class DisconnectReason : uint8_t { Closing = 0, ProtocolError = 1, Replaced = 2, UserRequest = 3, NotPaired = 4 };

struct Disconnect {
    DisconnectReason reason = DisconnectReason::Closing;
};

/** Over the cable: the phone wants to come back without it. */
struct WifiRequest {};

using WifiKey = std::array<uint8_t, 32>;
using Sha256 = std::array<uint8_t, 32>;

enum class WifiState : uint8_t { Paired = 0, TurnedOff = 1, NoNetwork = 2 };

struct WifiOffer {
    WifiState state = WifiState::Paired;  // the rest only means something if Paired, except the text
    uint16_t port = 0;
    Sha256 certificate{};
    WifiKey key{};
    std::vector<std::array<uint8_t, 4>> addresses;  // at most kMaxAddresses
    std::string text;                               // name of the PC, or what is wrong
};

struct WifiLogin {
    WifiKey key{};
};

struct HeadPose {
    uint64_t sample_time_ns = 0;  // phone clock
    Quat orientation;
    Vec3 angular_velocity;        // rad/s, world axes
    Vec3 position;                // only if has_position
    bool tracked = false;
    bool has_position = false;    // never set by a phone that only has an IMU
};

struct ControllerPose {
    uint64_t sample_time_ns = 0;  // phone clock
    Hand hand = Hand::Left;
    bool connected = false, tracked = false;
    uint8_t battery_percent = 255;  // 255: unknown
    uint32_t buttons = 0;           // ocl::button
    float stick_x = 0, stick_y = 0, trigger = 0, grip = 0;
    Quat orientation;
    Vec3 angular_velocity;
};

struct ControllerHaptic {
    Hand hand = Hand::Left;
    uint16_t duration_ms = 0;
    float frequency_hz = 0, amplitude = 0;
};

enum class Codec : uint8_t { H264 = 1, H265 = 2 };

struct VideoConfig {
    uint32_t stream = 0;
    Codec codec = Codec::H264;
    uint16_t width = 0, height = 0;
    uint16_t fps = 60;
    uint32_t bitrate_kbps = 0;
    std::vector<uint8_t> codec_config;
};

/** One piece of an encoded frame. The render fields are only sent with the first piece (offset 0). */
struct VideoFrame {
    uint32_t stream = 0;
    uint32_t frame = 0;
    uint32_t frame_size = 0;
    uint32_t offset = 0;
    bool keyframe = false;
    uint64_t render_time_ns = 0;  // PC clock
    Quat head_orientation;        // the head pose the frame was rendered for
    std::span<const uint8_t> data;  // points into the message; copy it before reading on
};

inline constexpr size_t kFrameHeader = 20;        // in later pieces
inline constexpr size_t kFirstFrameHeader = 44;   // in the first piece

struct VideoRequest {  // asks for a keyframe
    uint32_t stream = 0;
    uint32_t last_good_frame = 0;
};

struct VideoStats {
    uint32_t stream = 0;
    uint32_t frame = 0;
    uint64_t received_ns = 0, decoded_ns = 0, displayed_ns = 0;  // phone clock; 0: did not happen
    uint32_t dropped_total = 0;
};

struct Ping {
    uint64_t sent_ns = 0;
};

struct Pong {
    uint64_t ping_sent_ns = 0;
    uint64_t received_ns = 0;
    uint64_t sent_ns = 0;
};

struct Padding {};

using Message = std::variant<Hello, HelloAck, DeviceInfo, HmdConfig, ConfigUpdate, ModeChange, AppStatus, Disconnect,
                             WifiRequest, WifiOffer, WifiLogin, HeadPose, ControllerPose, ControllerHaptic, VideoConfig, VideoFrame, VideoRequest,
                             VideoStats, Ping, Pong, Padding>;

/** Collects whole messages into one transfer, which goes to Transport::write in one piece. Reuse it; it does not shrink. */
class TransferWriter {
public:
    TransferWriter() { buffer_.reserve(kMaxTransfer); }

    /** False if the message no longer fits: send this transfer first, then add it to the next one. */
    bool add(const Message& message, uint64_t timestamp_ns);

    bool empty() const { return buffer_.empty(); }

    /** Adds PADDING if the length would be a multiple of 64. Call clear() after sending. */
    std::span<const uint8_t> finish(uint64_t timestamp_ns);

    void clear() { buffer_.clear(); }

private:
    std::vector<uint8_t> buffer_;
    uint32_t sequence_ = 0;
};

/** Largest piece of a frame that fits in one message, at that offset. */
constexpr size_t max_piece(uint32_t offset) {
    return kMaxPayload - (offset == 0 ? kFirstFrameHeader : kFrameHeader);
}

/** Splits the byte stream into messages. After garbage it goes on at the next magic value and counts what it skipped. */
class StreamReader {
public:
    void append(std::span<const uint8_t> bytes);

    struct Item {
        Header header;
        std::span<const uint8_t> payload;  // valid until the next append()
    };

    /** Next whole message, or nothing until more bytes arrive. */
    std::optional<Item> next();

    uint64_t skipped_bytes() const { return skipped_; }

private:
    std::vector<uint8_t> buffer_;
    size_t position_ = 0;
    uint64_t skipped_ = 0;
};

enum class DecodeError { None, UnknownType, Malformed };

/** Checks every length, number and enum. Extra bytes at the end are allowed, for later versions. */
std::optional<Message> decode(const Header& header, std::span<const uint8_t> payload, DecodeError& error);

/** Puts VIDEO_FRAME pieces back together, as the phone does. Used by the simulator and tests. */
class FrameAssembler {
public:
    struct Frame {
        uint32_t stream = 0, frame = 0;
        bool keyframe = false;
        uint64_t render_time_ns = 0;
        Quat head_orientation;
        std::vector<uint8_t> data;
    };
    /** The frame, once its last piece arrives. Pieces that do not continue the current frame drop it. */
    std::optional<Frame> add(const VideoFrame& piece);
    uint32_t dropped() const { return dropped_; }

private:
    Frame current_;
    uint32_t expected_size_ = 0;
    bool active_ = false;
    uint32_t dropped_ = 0;
};

}  // namespace ocl::protocol
