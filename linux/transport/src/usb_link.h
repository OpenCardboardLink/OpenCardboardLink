#pragma once

#include <libusb.h>

#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <memory>
#include <mutex>
#include <thread>

#include "android_usb.h"
#include "ocl/transport.h"

namespace ocl::usb {

using Context = std::shared_ptr<libusb_context>;

struct CloseHandle {
    void operator()(libusb_device_handle* handle) const { libusb_close(handle); }
};
using Handle = std::unique_ptr<libusb_device_handle, CloseHandle>;

/** What the connector still wants to know after it gave the connection away. */
struct LinkState {
    std::atomic<bool> released{false};      // the device is closed and can be opened again
    std::atomic<bool> phone_active{false};  // the phone took or sent at least one byte
};

/**
 * The bulk endpoints of an accessory.
 *
 * Writing: write() copies the transfer into one of three buffers and hands it to the USB stack. It returns as soon as
 * that is done, so Ok means "queued behind at most two others", not "on the phone". The next transfer is therefore
 * always ready when one ends, and nothing waits longer than about 1.2 ms at 40 MB/s. write() only blocks while all
 * three are in flight. If the phone does not take one of them until the timeout, it returns Timeout. An app that
 * is not open yet thus shows up as three writes that succeed and then a Timeout, or as nothing to read.
 *
 * Reading: four buffers always wait for the phone. Each read() returns what the phone sent as one transfer.
 *
 * An own thread runs libusb's events and closes the device at the end. close() returns at once; transfers that were
 * already written still get a moment to arrive.
 */
class UsbLink : public Transport {
public:
    static constexpr size_t kBufferSize = 16384;  // the largest request Android's accessory driver uses
    static constexpr int kReads = 4, kWrites = 3;
    static constexpr std::chrono::milliseconds kLinger{50};

    /** The interface must be claimed. Null if the first transfers cannot be started. */
    static std::unique_ptr<UsbLink> start(Context context, Handle handle, const Interface& interface,
                                          std::shared_ptr<LinkState> state);
    ~UsbLink() override;

    ReadResult read(std::span<uint8_t> buffer, std::chrono::milliseconds timeout) override;
    Status write(std::span<const uint8_t> transfer, std::chrono::milliseconds timeout) override;
    void close() override;

private:
    using Clock = std::chrono::steady_clock;

    struct Slot {
        UsbLink* link = nullptr;
        libusb_transfer* transfer = nullptr;
        bool in_flight = false, cancelled = false;
        uint64_t order = 0;
        std::array<uint8_t, kBufferSize> buffer;
    };

    UsbLink(Context context, Handle handle, const Interface& interface, std::shared_ptr<LinkState> state);
    bool begin();
    void run();
    void wake_event_thread() { libusb_interrupt_event_handler(context_.get()); }
    static void LIBUSB_CALL on_done(libusb_transfer* transfer);

    // These need mutex_.
    bool submit(Slot& slot);
    void finished(Slot& slot);
    void fail(const char* reason);
    bool writes_in_flight() const;
    bool cancel_all(bool also_writes);

    const Context context_;
    Handle handle_;  // the event thread closes it
    const Interface interface_;
    const std::shared_ptr<LinkState> state_;

    std::mutex mutex_;
    std::condition_variable readable_, writable_;
    std::array<Slot, kReads> reads_;
    std::array<Slot, kWrites> writes_;
    Slot flush_;
    std::deque<Slot*> received_;  // at most kReads
    uint64_t submitted_ = 0;
    size_t read_offset_ = 0;      // in received_.front()
    bool closed_ = false;         // close() was called
    bool failed_ = false;         // unplugged or broken
    bool stuck_ = false;          // the phone stopped taking data
    Clock::time_point linger_until_{};
    std::thread events_;  // last, because it uses everything above
};

}  // namespace ocl::usb
