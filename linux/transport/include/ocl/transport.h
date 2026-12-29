#pragma once

#include <chrono>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <span>
#include <string>

namespace ocl {

/**
 * A reliable, ordered byte connection to one phone. One thread may read while another writes; close() may be called
 * from any thread and wakes both.
 *
 * Writers pass whole OCL Protocol transfers (see "Transfers" in docs/PROTOCOL.md): at most 16383 bytes and never a
 * multiple of 512, so that a USB transfer ends with a short packet.
 */
class Transport {
public:
    enum class Status { Ok, Timeout, Closed };

    struct ReadResult {
        Status status = Status::Closed;
        size_t size = 0;
    };

    virtual ~Transport() = default;

    /** Waits for some bytes. The buffer must hold at least 16384. */
    virtual ReadResult read(std::span<uint8_t> buffer, std::chrono::milliseconds timeout) = 0;

    /** Sends everything or fails. After Timeout, part of it may have been sent, so the caller must close. */
    virtual Status write(std::span<const uint8_t> transfer, std::chrono::milliseconds timeout) = 0;

    virtual void close() = 0;
};

/** Finds a phone. Called again and again from one thread until it returns a connection. */
class Connector {
public:
    virtual ~Connector() = default;

    /**
     * Tries once, for at most about a second. Null if there is no phone yet; then `problem` says why in words for the
     * user ("Cannot open the phone: permission denied. Install the udev rules, see linux/README.md"), or is empty if
     * nothing is plugged in.
     */
    virtual std::unique_ptr<Transport> try_connect(std::string& problem) = 0;
};

/** Android Open Accessory over USB. */
std::unique_ptr<Connector> make_usb_connector();

/** Connects out to 127.0.0.1, for the phone simulator and for `adb forward`. It never listens. */
std::unique_ptr<Connector> make_loopback_connector(uint16_t port);

}  // namespace ocl
