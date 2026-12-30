#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <functional>
#include <memory>

#include "decisions.h"
#include "ocl/protocol.h"
#include "ocl/transport.h"
#include "sender.h"

namespace ocl::server {

/** What a session tells the rest of the program. Called on the thread that runs the session. Must not block. */
class SessionHandler {
public:
    virtual ~SessionHandler() = default;
    /** After the handshake, and again if the phone changes, e.g. its viewer. */
    virtual void phone_ready(const protocol::DeviceInfo& phone, const std::shared_ptr<Sender>& sender) = 0;
    virtual void mode_changed(protocol::Mode mode) = 0;
    /** `sampled_at` is on this PC's clock. */
    virtual void head_pose(const protocol::HeadPose& pose, uint64_t sampled_at) = 0;
    virtual void controller_pose(const protocol::ControllerPose& pose, uint64_t sampled_at, uint64_t now) = 0;
    virtual void config_update(const protocol::ConfigUpdate& update) = 0;
    virtual void video_request(const protocol::VideoRequest& request) = 0;
    /** The times are on this PC's clock, unchecked, 0 if unknown. */
    virtual void video_stats(const protocol::VideoStats& stats) = 0;
    /** The phone wants to come back over Wi-Fi. */
    virtual void wifi_request() = 0;
    /** Comes once after phone_ready(), before the sender stops working. */
    virtual void phone_gone() = 0;
};

struct SessionTiming {
    std::chrono::milliseconds hello{500}, silence{3000}, write{1000}, ping_fast{100}, ping_slow{1000}, flush{300};
};

enum class SessionEnd {
    Stopped,         // by us
    NotOpen,         // the phone does not take data: its app has not opened the USB accessory yet
    Closed,          // cable, or the app closed the connection
    Silent,          // connected, but nothing came or could be sent for too long
    OtherVersion,
    Refused,
    ProtocolError,
    PhoneLeft,       // DISCONNECT from the phone
    Replaced,        // another phone, or the same one, connected over Wi-Fi
};

/**
 * One connection to a phone, from HELLO to DISCONNECT.
 *
 * Threads of the whole program and what each one owns:
 * - Phone thread (Server::phone_loop): the Connector, and one Session at a time with its Transport. It alone reads the
 *   transport, answers PING and keeps the clock offset. It passes messages on through SessionHandler.
 * - Sender thread (Sender, one per session): alone writes to the transport.
 * - Encode thread (VideoPipeline): owns the VideoEncoder. Reads the shared picture and releases it after encoding.
 * - Driver thread (DriverLink): the socket to the SteamVR driver, and the mapping of its pictures.
 * - Tracking thread (Tracker): sends head and hands to the driver.
 * - Test pattern thread (TestPattern), in place of the driver thread.
 * - The JoyCons object has its own thread and may be called from any.
 * Each class guards its state with its own mutex. Locks are only ever nested in this order: Server, then VideoPipeline,
 * then Sender. No lock is held during encoding, USB transfers or callbacks from the Sender.
 */
class Session {
public:
    Session(Transport& transport, SessionHandler& handler, SessionTiming timing = {});

    /** Returns when the connection is over, soon after `stop` or `replaced` becomes true. The transport is closed then. */
    SessionEnd run(const std::atomic<bool>& stop, const std::function<bool()>& replaced = {});

    protocol::DisconnectReason phone_reason() const { return phone_reason_; }

private:
    /** Something if the session ends here. */
    std::optional<SessionEnd> handle(const protocol::StreamReader::Item& item, uint64_t now);
    std::optional<SessionEnd> handle_connected(const protocol::Message& message, uint64_t now);
    std::optional<SessionEnd> loop(const std::atomic<bool>& stop, const std::function<bool()>& replaced);

    Transport& transport_;
    SessionHandler& handler_;
    const SessionTiming timing_;
    const uint32_t id_;
    std::shared_ptr<Sender> sender_;
    protocol::StreamReader reader_;
    ClockSync clock_;
    bool greeted_ = false;  // HELLO_ACK came
    bool ready_ = false;    // DEVICE_INFO came
    uint64_t skipped_before_ = 0;
    uint64_t greeted_at_ = 0;
    protocol::DisconnectReason phone_reason_ = protocol::DisconnectReason::Closing;
};

}  // namespace ocl::server
