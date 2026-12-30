#pragma once

#include <libusb.h>

#include <cstdint>
#include <functional>
#include <memory>
#include <string>
#include <vector>

#include "android_usb.h"

/**
 * Replaces libusb in the test program: the same functions, with pretend devices behind them. Mistakes that would crash
 * or leak with the real one (freeing a transfer in flight, closing a device too early) are counted.
 */
namespace fake {

struct Phone {
    ocl::usb::Device info;
    int open_error = 0;
    int claim_error = 0;
    int protocol = LIBUSB_ERROR_PIPE;   // answer to request 51: the version, or an error
    std::function<void()> on_start;     // request 53
    std::function<void()> on_reset;
    int speed = LIBUSB_SPEED_HIGH;

    bool app_reads = true;              // the app has the accessory open

    // Seen by the device
    int questions = 0, opens = 0, resets = 0, clear_halts = 0;
    std::vector<std::string> strings;   // with the zero at the end
    std::vector<std::vector<uint8_t>> received;
};
using PhonePtr = std::shared_ptr<Phone>;

void plug_in(PhonePtr phone);
void unplug(const PhonePtr& phone);
void unplug_all();

/** Runs with the lock held, for looking at or changing a phone while a connection is open. */
void locked(const std::function<void()>& action);
/** Waits until the condition holds, checked with the lock held. False after two seconds. */
bool eventually(const std::function<bool()>& condition);

/** The phone's app writes one transfer. */
void send(const PhonePtr& phone, std::vector<uint8_t> bytes);
/** Every OUT or IN transfer in flight ends with this status. */
void break_transfers(const PhonePtr& phone, libusb_transfer_status status);

int transfers_in_flight(uint8_t direction);
int max_out_in_flight();
int violations();
int open_handles();

}  // namespace fake
