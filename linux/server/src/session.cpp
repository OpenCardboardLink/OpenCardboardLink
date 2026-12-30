#include "session.h"

#include <random>
#include <vector>

#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::server {

using namespace protocol;

namespace {

uint64_t ns(std::chrono::milliseconds t) { return static_cast<uint64_t>(t.count()) * kMs; }

}  // namespace

Session::Session(Transport& transport, SessionHandler& handler, SessionTiming timing)
    : transport_(transport), handler_(handler), timing_(timing), id_(std::random_device{}()) {}

SessionEnd Session::run(const std::atomic<bool>& stop, const std::function<bool()>& replaced) {
    sender_ = std::make_shared<Sender>(transport_, timing_.write);
    const SessionEnd end = loop(stop, replaced).value_or(SessionEnd::Stopped);
    if (ready_) handler_.phone_gone();
    // Without a handshake the phone would not know what the DISCONNECT is about, and may not even read it.
    const bool say_goodbye =
        greeted_ && (end == SessionEnd::Stopped || end == SessionEnd::Replaced || end == SessionEnd::ProtocolError || end == SessionEnd::Silent);
    sender_->finish(end == SessionEnd::ProtocolError ? DisconnectReason::ProtocolError
                    : end == SessionEnd::Replaced    ? DisconnectReason::Replaced
                                                     : DisconnectReason::Closing,
                    say_goodbye ? timing_.flush : std::chrono::milliseconds(0));
    return end;
}

std::optional<SessionEnd> Session::loop(const std::atomic<bool>& stop, const std::function<bool()>& replaced) {
    std::vector<uint8_t> buffer(16384);
    uint64_t next_hello = 0, next_ping = 0, heard_at = 0;
    int pings = 0;
    while (!stop) {
        if (replaced && replaced()) return SessionEnd::Replaced;
        const uint64_t now = now_ns();
        if (const auto failure = sender_->failure()) {
            if (*failure == Transport::Status::Closed) return SessionEnd::Closed;
            return greeted_ ? SessionEnd::Silent : SessionEnd::NotOpen;
        }
        if (!greeted_) {
            if (now >= next_hello) {
                sender_->send(Hello{.session = id_, .name = "OpenCardboardLink"});
                next_hello = now + ns(timing_.hello);
            }
        } else {
            if (heard_at == 0) heard_at = greeted_at_;
            if (now - heard_at > ns(timing_.silence)) return SessionEnd::Silent;
            if (!ready_ && now - greeted_at_ > ns(timing_.silence)) {
                log("The phone did not send its DEVICE_INFO");
                return SessionEnd::ProtocolError;
            }
            if (now >= next_ping) {
                sender_->send(Ping{});
                next_ping = now + ns(++pings < 10 ? timing_.ping_fast : timing_.ping_slow);
            }
        }

        const auto result = transport_.read(buffer, std::chrono::milliseconds(20));
        if (result.status == Transport::Status::Closed) return SessionEnd::Closed;
        if (result.status == Transport::Status::Timeout) continue;
        const uint64_t arrived = now_ns();
        heard_at = arrived;
        reader_.append(std::span(buffer).first(std::min(result.size, buffer.size())));
        while (const auto item = reader_.next()) {
            if (greeted_ && reader_.skipped_bytes() != skipped_before_) break;
            if (const auto end = handle(*item, arrived)) return end;
        }
        if (greeted_ && reader_.skipped_bytes() != skipped_before_) {
            log("The phone sent bytes that are not OCL Protocol");
            return SessionEnd::ProtocolError;
        }
    }
    return std::nullopt;
}

std::optional<SessionEnd> Session::handle(const StreamReader::Item& item, uint64_t now) {
    DecodeError error{};
    if (!greeted_) {
        // Whatever else comes now is left over from an earlier session.
        if (item.header.type != static_cast<uint8_t>(Type::HelloAck)) return std::nullopt;
        const auto message = decode(item.header, item.payload, error);
        if (!message) return std::nullopt;
        const auto& ack = std::get<HelloAck>(*message);
        if (ack.session != id_) return std::nullopt;
        if (ack.status == HelloStatus::Refused) return SessionEnd::Refused;
        if (ack.status != HelloStatus::Ok || ack.version != kVersion) return SessionEnd::OtherVersion;
        greeted_ = true;
        greeted_at_ = now;
        skipped_before_ = reader_.skipped_bytes();
        return std::nullopt;
    }
    if (item.header.version != kVersion) {
        log("The phone changed its protocol version");
        return SessionEnd::ProtocolError;
    }
    const auto message = decode(item.header, item.payload, error);
    if (error == DecodeError::UnknownType) return std::nullopt;
    if (!message) {
        log("The phone sent a malformed message of type 0x%02x", item.header.type);
        return SessionEnd::ProtocolError;
    }
    return handle_connected(*message, now);
}

std::optional<SessionEnd> Session::handle_connected(const Message& message, uint64_t now) {
    if (const auto* m = std::get_if<Ping>(&message)) {
        sender_->send(Pong{.ping_sent_ns = m->sent_ns, .received_ns = now});
    } else if (const auto* pong = std::get_if<Pong>(&message)) {
        clock_.add(pong->ping_sent_ns, pong->received_ns, pong->sent_ns, now);
    } else if (const auto* leave = std::get_if<Disconnect>(&message)) {
        phone_reason_ = leave->reason;
        return SessionEnd::PhoneLeft;
    } else if (const auto* info = std::get_if<DeviceInfo>(&message)) {
        ready_ = true;
        handler_.phone_ready(*info, sender_);
    } else if (!ready_) {
        return std::nullopt;  // DEVICE_INFO comes first; the rest means nothing without it
    } else if (const auto* head = std::get_if<HeadPose>(&message)) {
        handler_.head_pose(*head, clock_.to_pc(head->sample_time_ns, now));
    } else if (const auto* hand = std::get_if<ControllerPose>(&message)) {
        handler_.controller_pose(*hand, clock_.to_pc(hand->sample_time_ns, now), now);
    } else if (const auto* mode = std::get_if<ModeChange>(&message)) {
        handler_.mode_changed(mode->mode);
    } else if (const auto* update = std::get_if<ConfigUpdate>(&message)) {
        handler_.config_update(*update);
    } else if (const auto* request = std::get_if<VideoRequest>(&message)) {
        handler_.video_request(*request);
    } else if (std::holds_alternative<WifiRequest>(message)) {
        handler_.wifi_request();
    } else if (const auto* stats = std::get_if<VideoStats>(&message)) {
        VideoStats s = *stats;
        for (uint64_t* t : {&s.received_ns, &s.decoded_ns, &s.displayed_ns}) {
            if (*t != 0) *t = clock_.to_pc_unchecked(*t);
        }
        handler_.video_stats(s);
    }
    return std::nullopt;  // the other types only go from the PC to the phone
}

}  // namespace ocl::server
