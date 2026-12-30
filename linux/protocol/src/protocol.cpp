#include "ocl/protocol.h"

#include <algorithm>
#include <bit>
#include <cmath>
#include <cstring>

namespace ocl::protocol {
namespace {

/** Little endian, whatever the machine. */
class Writer {
public:
    explicit Writer(std::vector<uint8_t>& out) : out_(out) {}
    void u8(uint8_t v) { out_.push_back(v); }
    void u16(uint16_t v) { put(v, 2); }
    void u32(uint32_t v) { put(v, 4); }
    void u64(uint64_t v) { put(v, 8); }
    void f32(float v) { u32(std::bit_cast<uint32_t>(v)); }
    void quat(Quat q) { f32(q.x), f32(q.y), f32(q.z), f32(q.w); }
    void vec(Vec3 v) { f32(v.x), f32(v.y), f32(v.z); }
    void fov(const Fov& f) { f32(f.left), f32(f.right), f32(f.top), f32(f.bottom); }
    void bytes(std::span<const uint8_t> b) { out_.insert(out_.end(), b.begin(), b.end()); }
    void text(const std::string& s) {
        size_t size = std::min(s.size(), kMaxText);
        // Never cut a UTF-8 character in half.
        while (size > 0 && size < s.size() && (static_cast<uint8_t>(s[size]) & 0xC0) == 0x80) --size;
        u8(static_cast<uint8_t>(size));
        out_.insert(out_.end(), s.begin(), s.begin() + static_cast<std::ptrdiff_t>(size));
    }

private:
    void put(uint64_t v, int size) {
        for (int i = 0; i < size; ++i) out_.push_back(static_cast<uint8_t>(v >> (8 * i)));
    }
    std::vector<uint8_t>& out_;
};

/** Once something is wrong, ok() stays false and all further values are zero. */
class Reader {
public:
    explicit Reader(std::span<const uint8_t> in) : in_(in) {}
    uint8_t u8() { return static_cast<uint8_t>(get(1)); }
    uint16_t u16() { return static_cast<uint16_t>(get(2)); }
    uint32_t u32() { return static_cast<uint32_t>(get(4)); }
    uint64_t u64() { return get(8); }
    float f32() {
        const float v = std::bit_cast<float>(u32());
        if (!std::isfinite(v)) ok_ = false;
        return ok_ ? v : 0;
    }
    float f32(float low, float high) {
        const float v = f32();
        check(v >= low && v <= high);
        return v;
    }
    Quat quat() {
        Quat q;
        q.x = f32(), q.y = f32(), q.z = f32(), q.w = f32();
        const float n = norm(q);
        check(n > 0.9f && n < 1.1f);
        return normalized(q);
    }
    Vec3 vec(float limit) {
        Vec3 v;
        v.x = f32(-limit, limit), v.y = f32(-limit, limit), v.z = f32(-limit, limit);
        return v;
    }
    Fov fov() {
        Fov f;
        f.left = f32(-5, 5), f.right = f32(-5, 5), f.top = f32(-5, 5), f.bottom = f32(-5, 5);
        check(f.left + f.right > 0.1f && f.top + f.bottom > 0.1f);
        return f;
    }
    bool boolean() {
        const uint8_t v = u8();
        check(v <= 1);
        return v == 1;
    }
    template <class E>
    E one_of(uint32_t value, std::initializer_list<E> allowed) {
        for (E e : allowed)
            if (static_cast<uint32_t>(e) == value) return e;
        ok_ = false;
        return *allowed.begin();
    }
    size_t left() const { return in_.size() - at_; }
    std::span<const uint8_t> bytes(size_t size) {
        check(size <= in_.size() - at_);
        if (!ok_) return {};
        const auto part = in_.subspan(at_, size);
        at_ += size;
        return part;
    }
    template <size_t N>
    void copy(std::array<uint8_t, N>& out) {
        const auto b = bytes(N);
        std::copy(b.begin(), b.end(), out.begin());
    }
    std::string text() {
        const size_t size = u8();
        check(size <= kMaxText);
        const auto b = bytes(size);
        std::string s(b.begin(), b.end());
        for (char& c : s)
            if (static_cast<uint8_t>(c) < 0x20 || c == 0x7F) c = ' ';
        return s;
    }
    std::span<const uint8_t> rest() { return bytes(in_.size() - at_); }
    void check(bool condition) { ok_ = ok_ && condition; }
    bool ok() const { return ok_; }

private:
    uint64_t get(size_t size) {
        check(size <= in_.size() - at_);
        if (!ok_) return 0;
        uint64_t v = 0;
        for (size_t i = 0; i < size; ++i) v |= static_cast<uint64_t>(in_[at_ + i]) << (8 * i);
        at_ += size;
        return v;
    }
    std::span<const uint8_t> in_;
    size_t at_ = 0;
    bool ok_ = true;
};

struct Encoder {
    Writer w;

    Type operator()(const Hello& m) {
        w.u16(m.min_version), w.u16(m.max_version), w.u32(m.session), w.text(m.name);
        return Type::Hello;
    }
    Type operator()(const HelloAck& m) {
        w.u16(m.version), w.u16(static_cast<uint16_t>(m.status)), w.u32(m.session);
        return Type::HelloAck;
    }
    Type operator()(const DeviceInfo& m) {
        w.u16(m.panel_width), w.u16(m.panel_height), w.u32(m.refresh_mhz), w.u32(m.codecs);
        w.u16(m.max_video_width), w.u16(m.max_video_height), w.u16(m.max_video_fps), w.u16(0);
        w.f32(m.ipd_m), w.fov(m.fov[0]), w.fov(m.fov[1]), w.text(m.model);
        if (m.h265_width != 0) w.u16(m.h265_width), w.u16(m.h265_height), w.u16(m.h265_fps);
        return Type::DeviceInfo;
    }
    Type operator()(const HmdConfig& m) {
        w.u16(m.eye_width), w.u16(m.eye_height), w.u32(m.refresh_mhz), w.f32(m.ipd_m);
        w.fov(m.fov[0]), w.fov(m.fov[1]);
        return Type::HmdConfig;
    }
    Type operator()(const ConfigUpdate& m) {
        w.u8(static_cast<uint8_t>(m.key)), w.u8(0), w.u16(0), w.f32(m.value);
        return Type::ConfigUpdate;
    }
    Type operator()(const ModeChange& m) {
        w.u8(static_cast<uint8_t>(m.mode));
        return Type::ModeChange;
    }
    Type operator()(const AppStatus& m) {
        w.u8(static_cast<uint8_t>(m.state)), w.text(m.text);
        return Type::AppStatus;
    }
    Type operator()(const Disconnect& m) {
        w.u8(static_cast<uint8_t>(m.reason));
        return Type::Disconnect;
    }
    Type operator()(const WifiRequest&) { return Type::WifiRequest; }
    Type operator()(const WifiOffer& m) {
        const size_t count = std::min(m.addresses.size(), kMaxAddresses);
        w.u8(static_cast<uint8_t>(m.state)), w.u8(static_cast<uint8_t>(count)), w.u16(m.port);
        w.bytes(m.certificate), w.bytes(m.key);
        for (size_t i = 0; i < count; ++i) w.bytes(m.addresses[i]);
        w.text(m.text);
        return Type::WifiOffer;
    }
    Type operator()(const WifiLogin& m) {
        w.bytes(m.key);
        return Type::WifiLogin;
    }
    Type operator()(const HeadPose& m) {
        w.u64(m.sample_time_ns), w.quat(m.orientation), w.vec(m.angular_velocity), w.vec(m.position);
        w.u8(m.tracked), w.u8(m.has_position), w.u16(0);
        return Type::HeadPose;
    }
    Type operator()(const ControllerPose& m) {
        w.u64(m.sample_time_ns);
        w.u8(static_cast<uint8_t>(m.hand)), w.u8(m.connected), w.u8(m.tracked), w.u8(m.battery_percent);
        w.u32(m.buttons), w.f32(m.stick_x), w.f32(m.stick_y), w.f32(m.trigger), w.f32(m.grip);
        w.quat(m.orientation), w.vec(m.angular_velocity);
        return Type::ControllerPose;
    }
    Type operator()(const ControllerHaptic& m) {
        w.u8(static_cast<uint8_t>(m.hand)), w.u8(0), w.u16(m.duration_ms), w.f32(m.frequency_hz), w.f32(m.amplitude);
        return Type::ControllerHaptic;
    }
    Type operator()(const VideoConfig& m) {
        const auto config = std::span(m.codec_config).first(std::min(m.codec_config.size(), kMaxCodecConfig));
        w.u32(m.stream), w.u8(static_cast<uint8_t>(m.codec)), w.u8(0), w.u16(m.width), w.u16(m.height), w.u16(m.fps);
        w.u32(m.bitrate_kbps), w.u16(static_cast<uint16_t>(config.size())), w.bytes(config);
        return Type::VideoConfig;
    }
    Type operator()(const VideoFrame& m) {
        w.u32(m.stream), w.u32(m.frame), w.u32(m.frame_size), w.u32(m.offset), w.u32(m.keyframe);
        if (m.offset == 0) w.u64(m.render_time_ns), w.quat(m.head_orientation);
        w.bytes(m.data);
        return Type::VideoFrame;
    }
    Type operator()(const VideoRequest& m) {
        w.u32(m.stream), w.u32(m.last_good_frame);
        return Type::VideoRequest;
    }
    Type operator()(const VideoStats& m) {
        w.u32(m.stream), w.u32(m.frame), w.u64(m.received_ns), w.u64(m.decoded_ns), w.u64(m.displayed_ns);
        w.u32(m.dropped_total);
        return Type::VideoStats;
    }
    Type operator()(const Ping& m) {
        w.u64(m.sent_ns);
        return Type::Ping;
    }
    Type operator()(const Pong& m) {
        w.u64(m.ping_sent_ns), w.u64(m.received_ns), w.u64(m.sent_ns);
        return Type::Pong;
    }
    Type operator()(const Padding&) { return Type::Padding; }
};

void write_header(std::vector<uint8_t>& out, size_t at, const Header& h) {
    std::vector<uint8_t> bytes;
    bytes.reserve(kHeaderSize);
    Writer w(bytes);
    w.u32(kMagic), w.u8(h.version), w.u8(h.type), w.u16(h.flags), w.u32(h.sequence), w.u32(h.payload_size);
    w.u64(h.timestamp_ns);
    std::copy(bytes.begin(), bytes.end(), out.begin() + static_cast<std::ptrdiff_t>(at));
}

}  // namespace

bool TransferWriter::add(const Message& message, uint64_t timestamp_ns) {
    const size_t start = buffer_.size();
    buffer_.resize(start + kHeaderSize);
    const Type type = std::visit(Encoder{Writer(buffer_)}, message);
    const size_t payload = buffer_.size() - start - kHeaderSize;
    // Leave room for the PADDING that finish() may add.
    if (payload > kMaxPayload || buffer_.size() + kHeaderSize > kMaxTransfer) {
        buffer_.resize(start);
        return false;
    }
    write_header(buffer_, start,
                 {.type = static_cast<uint8_t>(type), .sequence = sequence_++,
                  .payload_size = static_cast<uint32_t>(payload), .timestamp_ns = timestamp_ns});
    return true;
}

std::span<const uint8_t> TransferWriter::finish(uint64_t timestamp_ns) {
    if (!buffer_.empty() && buffer_.size() % kUsbPacket == 0) {
        const size_t start = buffer_.size();
        buffer_.resize(start + kHeaderSize);
        write_header(buffer_, start,
                     {.type = static_cast<uint8_t>(Type::Padding), .sequence = sequence_++, .timestamp_ns = timestamp_ns});
    }
    return buffer_;
}

void StreamReader::append(std::span<const uint8_t> bytes) {
    buffer_.erase(buffer_.begin(), buffer_.begin() + static_cast<std::ptrdiff_t>(position_));
    position_ = 0;
    buffer_.insert(buffer_.end(), bytes.begin(), bytes.end());
}

std::optional<StreamReader::Item> StreamReader::next() {
    while (buffer_.size() - position_ >= kHeaderSize) {
        const auto rest = std::span<const uint8_t>(buffer_).subspan(position_);
        Reader r(rest);
        const uint32_t magic = r.u32();
        Header h;
        h.version = r.u8(), h.type = r.u8(), h.flags = r.u16(), h.sequence = r.u32(), h.payload_size = r.u32();
        h.timestamp_ns = r.u64();
        // Only HELLO may come with a version from outside the range that was agreed on.
        const bool usable = magic == kMagic && h.version != 0 && h.payload_size <= kMaxPayload;
        if (!usable) {
            ++position_;
            ++skipped_;
            continue;
        }
        if (rest.size() < kHeaderSize + h.payload_size) return std::nullopt;
        position_ += kHeaderSize + h.payload_size;
        return Item{h, rest.subspan(kHeaderSize, h.payload_size)};
    }
    return std::nullopt;
}

std::optional<Message> decode(const Header& header, std::span<const uint8_t> payload, DecodeError& error) {
    Reader r(payload);
    std::optional<Message> result;
    error = DecodeError::None;
    switch (static_cast<Type>(header.type)) {
        case Type::Hello: {
            Hello m;
            m.min_version = r.u16(), m.max_version = r.u16(), m.session = r.u32(), m.name = r.text();
            r.check(m.min_version >= 1 && m.min_version <= m.max_version);
            result = m;
            break;
        }
        case Type::HelloAck: {
            HelloAck m;
            m.version = r.u16();
            m.status = r.one_of(r.u16(), {HelloStatus::Ok, HelloStatus::UnsupportedVersion, HelloStatus::Refused});
            m.session = r.u32();
            result = m;
            break;
        }
        case Type::DeviceInfo: {
            DeviceInfo m;
            m.panel_width = r.u16(), m.panel_height = r.u16(), m.refresh_mhz = r.u32(), m.codecs = r.u32();
            m.max_video_width = r.u16(), m.max_video_height = r.u16(), m.max_video_fps = r.u16(), r.u16();
            m.ipd_m = r.f32(0.03f, 0.1f), m.fov[0] = r.fov(), m.fov[1] = r.fov(), m.model = r.text();
            if (r.left() >= 6) m.h265_width = r.u16(), m.h265_height = r.u16(), m.h265_fps = r.u16();
            r.check(m.panel_width >= 320 && m.panel_height >= 320);
            if (m.h265_width != 0 || m.h265_height != 0 || m.h265_fps != 0)
                r.check(m.h265_width >= 320 && m.h265_height >= 320 && m.h265_fps >= 20 && m.h265_fps <= 240);
            r.check(m.max_video_width >= 320 && m.max_video_height >= 320);
            r.check(m.refresh_mhz >= 20000 && m.refresh_mhz <= 240000 && m.max_video_fps >= 20 && m.max_video_fps <= 240);
            result = m;
            break;
        }
        case Type::HmdConfig: {
            HmdConfig m;
            m.eye_width = r.u16(), m.eye_height = r.u16(), m.refresh_mhz = r.u32(), m.ipd_m = r.f32(0.03f, 0.1f);
            m.fov[0] = r.fov(), m.fov[1] = r.fov();
            r.check(m.eye_width >= 16 && m.eye_height >= 16 && m.refresh_mhz >= 20000 && m.refresh_mhz <= 240000);
            result = m;
            break;
        }
        case Type::ConfigUpdate: {
            ConfigUpdate m;
            m.key = static_cast<ConfigKey>(r.u8());
            r.u8(), r.u16(), m.value = r.f32();
            result = m;
            break;
        }
        case Type::ModeChange:
            result = ModeChange{r.one_of(r.u8(), {Mode::Standalone, Mode::Streaming, Mode::Paused})};
            break;
        case Type::AppStatus: {
            AppStatus m;
            m.state = r.one_of(r.u8(), {AppState::NoSteamVr, AppState::Waiting, AppState::Streaming, AppState::Problem});
            m.text = r.text();
            result = m;
            break;
        }
        case Type::Disconnect: {
            const uint8_t reason = r.u8();  // a reason from a later version still disconnects
            result = Disconnect{reason <= 4 ? static_cast<DisconnectReason>(reason) : DisconnectReason::Closing};
            break;
        }
        case Type::WifiRequest:
            result = WifiRequest{};
            break;
        case Type::WifiOffer: {
            WifiOffer m;
            m.state = r.one_of(r.u8(), {WifiState::Paired, WifiState::TurnedOff, WifiState::NoNetwork});
            const size_t count = r.u8();
            r.check(count <= kMaxAddresses);
            m.port = r.u16(), r.copy(m.certificate), r.copy(m.key);
            m.addresses.resize(r.ok() ? count : 0);
            for (auto& address : m.addresses) r.copy(address);
            m.text = r.text();
            r.check(m.state != WifiState::Paired || m.port != 0);
            result = m;
            break;
        }
        case Type::WifiLogin: {
            WifiLogin m;
            r.copy(m.key);
            result = m;
            break;
        }
        case Type::HeadPose: {
            HeadPose m;
            m.sample_time_ns = r.u64(), m.orientation = r.quat(), m.angular_velocity = r.vec(100), m.position = r.vec(1000);
            m.tracked = r.boolean(), m.has_position = r.boolean(), r.u16();
            result = m;
            break;
        }
        case Type::ControllerPose: {
            ControllerPose m;
            m.sample_time_ns = r.u64(), m.hand = r.one_of(r.u8(), {Hand::Left, Hand::Right});
            m.connected = r.boolean(), m.tracked = r.boolean(), m.battery_percent = r.u8();
            r.check(m.battery_percent <= 100 || m.battery_percent == 255);
            m.buttons = r.u32() & button::kAll;
            m.stick_x = r.f32(-1, 1), m.stick_y = r.f32(-1, 1), m.trigger = r.f32(0, 1), m.grip = r.f32(0, 1);
            m.orientation = r.quat(), m.angular_velocity = r.vec(100);
            result = m;
            break;
        }
        case Type::ControllerHaptic: {
            ControllerHaptic m;
            m.hand = r.one_of(r.u8(), {Hand::Left, Hand::Right});
            r.u8(), m.duration_ms = r.u16(), m.frequency_hz = r.f32(0, 2000), m.amplitude = r.f32(0, 1);
            result = m;
            break;
        }
        case Type::VideoConfig: {
            VideoConfig m;
            m.stream = r.u32(), m.codec = r.one_of(r.u8(), {Codec::H264, Codec::H265}), r.u8();
            m.width = r.u16(), m.height = r.u16(), m.fps = r.u16(), m.bitrate_kbps = r.u32();
            r.check(m.width >= 16 && m.width <= kMaxVideoWidth && m.height >= 16 && m.height <= kMaxVideoHeight);
            r.check(m.fps >= 1 && m.fps <= 240);
            const size_t size = r.u16();
            r.check(size <= kMaxCodecConfig);
            const auto config = r.bytes(size);
            m.codec_config.assign(config.begin(), config.end());
            result = m;
            break;
        }
        case Type::VideoFrame: {
            VideoFrame m;
            m.stream = r.u32(), m.frame = r.u32(), m.frame_size = r.u32(), m.offset = r.u32();
            m.keyframe = (r.u32() & 1) != 0;
            if (m.offset == 0) m.render_time_ns = r.u64(), m.head_orientation = r.quat();
            m.data = r.rest();
            r.check(m.frame_size >= 1 && m.frame_size <= kMaxFrameSize && !m.data.empty());
            r.check(m.offset < m.frame_size && m.data.size() <= m.frame_size - m.offset);
            result = m;
            break;
        }
        case Type::VideoRequest: {
            VideoRequest m;
            m.stream = r.u32(), m.last_good_frame = r.u32();
            result = m;
            break;
        }
        case Type::VideoStats: {
            VideoStats m;
            m.stream = r.u32(), m.frame = r.u32(), m.received_ns = r.u64(), m.decoded_ns = r.u64();
            m.displayed_ns = r.u64(), m.dropped_total = r.u32();
            result = m;
            break;
        }
        case Type::Ping:
            result = Ping{r.u64()};
            break;
        case Type::Pong: {
            Pong m;
            m.ping_sent_ns = r.u64(), m.received_ns = r.u64(), m.sent_ns = r.u64();
            result = m;
            break;
        }
        case Type::Padding:
            result = Padding{};
            break;
        default:
            error = DecodeError::UnknownType;
            return std::nullopt;
    }
    if (!r.ok()) {
        error = DecodeError::Malformed;
        return std::nullopt;
    }
    return result;
}

std::optional<FrameAssembler::Frame> FrameAssembler::add(const VideoFrame& piece) {
    if (piece.offset == 0) {
        if (active_) ++dropped_;
        current_ = {piece.stream, piece.frame, piece.keyframe, piece.render_time_ns, piece.head_orientation, {}};
        current_.data.reserve(piece.frame_size);
        expected_size_ = piece.frame_size;
        active_ = true;
    } else if (!active_ || piece.stream != current_.stream || piece.frame != current_.frame ||
               piece.frame_size != expected_size_ || piece.offset != current_.data.size()) {
        if (active_) ++dropped_;
        active_ = false;
        return std::nullopt;
    }
    current_.data.insert(current_.data.end(), piece.data.begin(), piece.data.end());
    if (current_.data.size() < expected_size_) return std::nullopt;
    active_ = false;
    return std::move(current_);
}

}  // namespace ocl::protocol
