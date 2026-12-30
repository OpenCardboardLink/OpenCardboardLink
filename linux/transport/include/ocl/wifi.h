#pragma once

#include <cstdint>
#include <memory>
#include <string>

#include "ocl/protocol.h"
#include "ocl/transport.h"

namespace ocl {

/** Lets phones in that were paired by cable. See "Wi-Fi" in docs/PROTOCOL.md. All methods may be called from any thread. */
class WirelessHost {
public:
    virtual ~WirelessHost() = default;

    /** Whether take() would return a phone. */
    virtual bool waiting() const = 0;

    /** The connection of the phone that logged in last, or null. Its next bytes are the answer to HELLO. */
    virtual std::unique_ptr<Transport> take() = 0;

    /** Makes a key for the phone on the cable, and opens the port. Takes up to about a second. */
    virtual protocol::WifiOffer pair(const std::string& phone) = 0;
};

struct WifiSettings {
    std::string directory;  // for the certificate and the list of phones; made if needed
    uint16_t port = 47810;  // TCP and UDP
    bool loopback = false;  // offer 127.0.0.1 too, for a phone that is simulated on this PC
};

/**
 * Listens while at least one phone is paired. The process must ignore SIGPIPE, because OpenSSL writes to sockets without
 * MSG_NOSIGNAL.
 */
std::unique_ptr<WirelessHost> make_wifi_host(WifiSettings settings);

/** How many phones are paired. */
size_t paired_phones(const std::string& directory);

/** Works while the PC client runs, too: it closes the port within a second or so. False if the file cannot be removed. */
bool forget_phones(const std::string& directory);

}  // namespace ocl
