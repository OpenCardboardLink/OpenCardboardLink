#include <libusb.h>

#include <algorithm>
#include <cstdio>
#include <optional>
#include <string_view>
#include <thread>

#include "android_usb.h"
#include "ocl/log.h"
#include "usb_link.h"

namespace ocl {
namespace {

using namespace usb;
using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;

// Android Open Accessory requests, all to the device on endpoint 0.
constexpr uint8_t kGetProtocol = 51, kSendString = 52, kStart = 53;
constexpr uint8_t kToPhone = int{LIBUSB_ENDPOINT_OUT} | int{LIBUSB_REQUEST_TYPE_VENDOR};
constexpr uint8_t kFromPhone = int{LIBUSB_ENDPOINT_IN} | int{LIBUSB_REQUEST_TYPE_VENDOR};

/** Manufacturer, model, description, version, URI, serial. Android opens the app whose accessory filter matches. */
constexpr std::string_view kStrings[] = {
    "OpenCardboardLink", "OpenCardboardLink PC", "Streams PC VR to this phone", "1",
    "https://github.com/OpenCardboardLink/OpenCardboardLink", "",
};

constexpr unsigned kControlTimeoutMs = 300;
constexpr auto kTryFor = 900ms, kPause = 50ms;
constexpr auto kSwitchTime = 5s;  // from the start request until the phone is back on the bus
constexpr int kMaxTries = 3;

#ifdef _WIN32
constexpr const char* kDenied =
    "Windows has no fitting driver for the phone. Give it the WinUSB driver with Zadig, see windows/README.md";
/** libusb finds the device, but only opens those that have the WinUSB driver. */
bool is_denied(int error) {
    return error == LIBUSB_ERROR_ACCESS || error == LIBUSB_ERROR_NOT_SUPPORTED || error == LIBUSB_ERROR_NOT_FOUND;
}
#else
bool is_denied(int error) { return error == LIBUSB_ERROR_ACCESS; }
constexpr const char* kDenied =
    "Cannot open the phone: permission denied. Install the udev rules, see linux/README.md, "
    "then plug the phone in again";
#endif
constexpr const char* kBusy = "Another program is using the phone's USB connection. Close it";
constexpr const char* kNoAccessory = "This phone does not support USB accessories, so it cannot be used over USB";
constexpr const char* kNoSwitch = "The phone is in accessory mode, but offers no connection. Unplug it and plug it in again";
constexpr const char* kStayed =
    "The phone accepts the request to switch to accessory mode, but Android does not follow it. Restart the phone";
constexpr const char* kLost =
    "The phone left the bus to switch to accessory mode and did not come back. Unplug it, or try another cable or port";
constexpr const char* kSwitching = "Waiting for the phone to switch to accessory mode";
constexpr const char* kNoAnswer = "The phone does not answer. Unlock it, or unplug it and plug it in again";

struct Unref {
    void operator()(libusb_device* device) const { libusb_unref_device(device); }
};

struct Found {
    std::unique_ptr<libusb_device, Unref> handle;
    Device info;
};

Device describe(libusb_device* device, const libusb_device_descriptor& descriptor) {
    Device result;
    result.bus = libusb_get_bus_number(device);
    result.address = libusb_get_device_address(device);
    result.vendor = descriptor.idVendor;
    result.product = descriptor.idProduct;
    result.device_class = descriptor.bDeviceClass;
    libusb_config_descriptor* raw = nullptr;
    // Not configured is unusual, but then the first configuration is the one to use.
    if (libusb_get_active_config_descriptor(device, &raw) != 0 && libusb_get_config_descriptor(device, 0, &raw) != 0) {
        return result;
    }
    const std::unique_ptr<libusb_config_descriptor, decltype(&libusb_free_config_descriptor)> config(
        raw, libusb_free_config_descriptor);
    for (int i = 0; i < config->bNumInterfaces; ++i) {
        if (config->interface[i].num_altsetting < 1) continue;
        const libusb_interface_descriptor& d = config->interface[i].altsetting[0];
        Interface entry{d.bInterfaceNumber, d.bInterfaceClass, d.bInterfaceSubClass, d.bInterfaceProtocol};
        for (int e = 0; e < d.bNumEndpoints; ++e) {
            const libusb_endpoint_descriptor& endpoint = d.endpoint[e];
            if ((endpoint.bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) != LIBUSB_TRANSFER_TYPE_BULK) continue;
            const bool in = (endpoint.bEndpointAddress & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_IN;
            uint8_t& address = in ? entry.bulk_in : entry.bulk_out;
            if (address == 0) address = endpoint.bEndpointAddress;
        }
        result.interfaces.push_back(entry);
    }
    return result;
}

class UsbConnector : public Connector {
public:
    std::unique_ptr<Transport> try_connect(std::string& problem) override {
        problem.clear();
        if (!context_ && !open_library(problem)) return nullptr;
        const auto deadline = Clock::now() + kTryFor;
        for (;;) {
            // Something may change within milliseconds: a phone comes back, or udev is about to grant access to it.
            bool soon = false;
            problem.clear();
            if (auto link = step(problem, soon)) return link;
            if (!soon || Clock::now() + kPause >= deadline) return nullptr;
            std::this_thread::sleep_for(kPause);
        }
    }

private:
    /** What was learned about a device that is plugged in. Forgotten when it is unplugged. */
    struct Known {
        Device device;
        bool ignore = false;             // do not ask it (again)
        const char* verdict = nullptr;  // for the user, if it is surely a phone but cannot be used
        bool denied_logged = false;
        int failures = 0;                // to ask or to start it
        int starts = 0;
    };

    bool open_library(std::string& problem) {
        libusb_context* raw = nullptr;
        if (const int result = libusb_init(&raw); result != 0) {
            problem = std::string("Cannot use USB on this PC: ") + libusb_strerror(static_cast<libusb_error>(result));
            return false;
        }
        context_ = Context(raw, libusb_exit);
        return true;
    }

    std::vector<Found> scan(std::string& problem) {
        std::vector<Found> result;
        libusb_device** list = nullptr;
        const ssize_t count = libusb_get_device_list(context_.get(), &list);
        if (count < 0) {
            problem = std::string("Cannot list the USB devices: ") + libusb_strerror(static_cast<libusb_error>(count));
            return result;
        }
        for (ssize_t i = 0; i < count; ++i) {
            libusb_device_descriptor descriptor;
            if (libusb_get_device_descriptor(list[i], &descriptor) != 0) continue;
            result.push_back({std::unique_ptr<libusb_device, Unref>(libusb_ref_device(list[i])),
                              describe(list[i], descriptor)});
        }
        libusb_free_device_list(list, 1);
        // Addresses are reused, so what is known about a device must go with it.
        std::erase_if(known_, [&](const Known& known) {
            return std::none_of(result.begin(), result.end(),
                                [&](const Found& found) { return found.info.same_as(known.device); });
        });
        return result;
    }

    Known& known(const Device& device) {
        const auto at = std::find_if(known_.begin(), known_.end(),
                                     [&](const Known& k) { return k.device.same_as(device); });
        if (at != known_.end()) return *at;
        known_.push_back({device});
        return known_.back();
    }

    std::unique_ptr<Transport> step(std::string& problem, bool& soon) {
        if (last_link_ && !last_link_->released) {
            soon = true;  // still closing; the phone cannot be opened twice
            return nullptr;
        }
        const std::vector<Found> devices = scan(problem);
        if (std::any_of(devices.begin(), devices.end(), [](const Found& f) { return is_accessory(f.info) || may_be_phone(f.info); }))
            lost_ = false;

        bool reset_wanted = false;
        if (last_link_) {
            if (last_link_->phone_active) may_reset_ = true;
            // The app may just not be open yet. But if the phone was in accessory mode before we came, it may also be
            // in there for another program, and then our app never hears of us. Only leaving the mode helps.
            reset_wanted = !last_link_->phone_active && last_was_leftover_ && may_reset_;
            last_link_.reset();
        }

        bool accessory_present = false;
        for (const Found& found : devices) {
            if (!is_accessory(found.info)) continue;
            accessory_present = true;
            if (reset_wanted && found.info.same_as(last_device_)) {
                may_reset_ = false;
                soon = true;
                problem = kNoAnswer;
                reset(found);
                return nullptr;
            }
            if (auto link = open_accessory(found, problem, soon)) return link;
        }
        if (accessory_present) return nullptr;  // do not start a second phone meanwhile

        if (switching_until_) {
            if (Clock::now() < *switching_until_) {
                problem = kSwitching;
                soon = true;
                return nullptr;
            }
            switching_until_.reset();
            tell_failed_switch(devices);
        }

        for (const Found& found : devices) {
            if (!may_be_phone(found.info)) continue;
            Known& k = known(found.info);
            if (k.ignore) {
                if (k.verdict) problem = k.verdict;
            } else if (k.starts >= kMaxTries) {
                problem = kStayed;  // it would have another address if it had left even once
            } else if (start_accessory(found, k, problem, soon)) {
                ++k.starts;
                may_reset_ = true;
                switching_until_ = Clock::now() + kSwitchTime;
                asked_ = found.info;
                problem = kSwitching;
                soon = true;
                return nullptr;
            }
        }
        if (lost_ && problem.empty()) problem = kLost;
        return nullptr;
    }

    /** What the phone did instead tells whether Android, the cable or something else is to blame. */
    void tell_failed_switch(const std::vector<Found>& devices) {
        const auto same = [&](const Found& f) { return f.info.same_as(asked_); };
        const auto phone = [](const Found& f) { return may_be_phone(f.info); };
        const bool stayed = std::any_of(devices.begin(), devices.end(), same);
        const bool back = std::any_of(devices.begin(), devices.end(), phone);
        lost_ = !stayed && !back;
        log("usb: phone %04x:%04x accepted the request to switch to accessory mode, but %s", asked_.vendor, asked_.product,
            stayed ? "stayed as it was"
            : back ? "left the bus and came back without accessory mode"
                   : "left the bus and did not come back");
    }

    std::unique_ptr<Transport> open_accessory(const Found& found, std::string& problem, bool& soon) {
        const Interface* interface = accessory_interface(found.info);
        if (!interface) {
            problem = kNoSwitch;
            return nullptr;
        }
        soon = true;
        const auto failed = [&](int error) {
            if (is_denied(error)) {
                problem = kDenied;
            } else if (error == LIBUSB_ERROR_BUSY) {
                problem = kBusy;
            } else if (error != LIBUSB_ERROR_NO_DEVICE) {
                problem = std::string("Cannot open the phone: ") + libusb_strerror(static_cast<libusb_error>(error));
            }
            return nullptr;
        };
        libusb_device_handle* raw = nullptr;
        if (const int result = libusb_open(found.handle.get(), &raw); result != 0) return failed(result);
        Handle handle(raw);
        // Linux has configured it already, as a rule. Setting it again would disturb adb on the same phone.
        int configuration = 0;
        if (libusb_get_configuration(raw, &configuration) == 0 && configuration == 0) {
            if (const int result = libusb_set_configuration(raw, 1); result != 0) return failed(result);
        }
        if (const int result = libusb_claim_interface(raw, interface->number); result != 0) return failed(result);
        // An earlier connection may have been cut off anywhere. This puts both ends back to the same packet toggle.
        for (const uint8_t endpoint : {interface->bulk_in, interface->bulk_out}) {
            if (libusb_clear_halt(raw, endpoint) == LIBUSB_ERROR_NO_DEVICE) return nullptr;
        }
        const int speed = libusb_get_device_speed(found.handle.get());
        if (speed == LIBUSB_SPEED_LOW || speed == LIBUSB_SPEED_FULL) {
            log("usb: the phone is connected at only 12 Mbit/s, too slow for video. Try another cable or port");
        }

        auto state = std::make_shared<LinkState>();
        auto link = UsbLink::start(context_, std::move(handle), *interface, state);
        if (!link) {
            problem = "Cannot start the USB transfers to the phone";
            return nullptr;
        }
        last_link_ = std::move(state);
        // Without a start request of ours, or after the phone came back at another address on its own.
        if (switching_until_) ours_ = found.info;
        last_was_leftover_ = !ours_ || !ours_->same_as(found.info);
        last_device_ = found.info;
        switching_until_.reset();
        return link;
    }

    /** True if the phone was told to switch to accessory mode. */
    bool start_accessory(const Found& found, Known& k, std::string& problem, bool& soon) {
        const bool surely = is_surely_android(found.info);
        libusb_device_handle* raw = nullptr;
        if (const int result = libusb_open(found.handle.get(), &raw); result != 0) {
            if (is_denied(result) && surely) {
                problem = kDenied;
                soon = true;
            } else if (is_denied(result)) {
                if (!k.denied_logged && result == LIBUSB_ERROR_ACCESS) {
                    log("usb: no permission to ask device %04x:%04x whether it is a phone", found.info.vendor,
                        found.info.product);
                }
                k.denied_logged = true;
            } else {
                count_failure(k, result, surely, problem);
            }
            return false;
        }
        const Handle handle(raw);

        unsigned char version[2] = {};
        const int result =
            libusb_control_transfer(raw, kFromPhone, kGetProtocol, 0, 0, version, sizeof version, kControlTimeoutMs);
        if (result < 0 && result != LIBUSB_ERROR_PIPE) {
            count_failure(k, result, surely, problem);
            return false;
        }
        if (result != sizeof version || (version[0] | version[1]) == 0) {
            k.ignore = true;
            if (surely) problem = k.verdict = kNoAccessory;
            return false;
        }
        for (uint16_t i = 0; i < std::size(kStrings); ++i) {
            unsigned char text[256] = {};  // the zero at the end is sent too
            const size_t copied = kStrings[i].copy(reinterpret_cast<char*>(text), sizeof text - 1);
            const auto size = static_cast<uint16_t>(copied + 1);
            const int sent = libusb_control_transfer(raw, kToPhone, kSendString, 0, i, text, size, kControlTimeoutMs);
            if (sent != size) {
                count_failure(k, sent, true, problem);
                return false;
            }
        }
        const int started = libusb_control_transfer(raw, kToPhone, kStart, 0, 0, nullptr, 0, kControlTimeoutMs);
        // It may leave the bus before the answer arrives.
        if (started == 0 || started == LIBUSB_ERROR_NO_DEVICE) return true;
        count_failure(k, started, true, problem);
        return false;
    }

    static void count_failure(Known& k, int error, bool surely_phone, std::string& problem) {
        if (error == LIBUSB_ERROR_NO_DEVICE || ++k.failures < kMaxTries) return;
        k.ignore = true;
        if (surely_phone) problem = k.verdict = kNoAnswer;
    }

    /** Like unplugging and plugging in. Android then leaves accessory mode, or at least ends the old connection. */
    static void reset(const Found& found) {
        libusb_device_handle* raw = nullptr;
        if (libusb_open(found.handle.get(), &raw) != 0) return;
        const Handle handle(raw);
        log("usb: the phone was in accessory mode already and does not answer, resetting it");
        libusb_reset_device(raw);  // "not found" means that it came back as another device, which is fine
    }

    Context context_;
    std::vector<Known> known_;
    std::optional<Clock::time_point> switching_until_;
    Device asked_;       // the phone that was told to switch last
    bool lost_ = false;  // it left for that and is still away

    std::shared_ptr<LinkState> last_link_;
    Device last_device_;
    std::optional<Device> ours_;  // the accessory that our start request brought up
    bool last_was_leftover_ = false;
    bool may_reset_ = true;  // once, until something works again
};

}  // namespace

std::unique_ptr<Connector> make_usb_connector() { return std::make_unique<UsbConnector>(); }

}  // namespace ocl
