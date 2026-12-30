#include "fake_libusb.h"

#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <mutex>

struct libusb_context {};
struct libusb_device {
    fake::PhonePtr phone;
    int references = 1;
};
struct libusb_device_handle {
    libusb_device* device;
    int claimed = -1;
};

namespace fake {
namespace {

struct Done {
    libusb_transfer* transfer;
    libusb_transfer_status status;
    int length;
};

std::mutex mutex;
std::condition_variable changed;
libusb_context the_context;
std::vector<libusb_device*> bus;
std::deque<libusb_transfer*> in_flight;  // in the order of submission
std::deque<Done> done;                   // still in flight for the caller, until the callback
std::deque<std::pair<PhonePtr, std::vector<uint8_t>>> to_pc;
bool interrupted = false;
int violation_count = 0, handle_count = 0, max_out = 0;

bool is_in(const libusb_transfer* t) { return (t->endpoint & 0x80) != 0; }

const PhonePtr& phone_of(const libusb_transfer* t) { return t->dev_handle->device->phone; }

bool plugged_in(const PhonePtr& phone) {
    return std::any_of(bus.begin(), bus.end(), [&](libusb_device* d) { return d->phone == phone; });
}

void finish(libusb_transfer* t, libusb_transfer_status status, int length) {
    std::erase(in_flight, t);
    done.push_back({t, status, length});
}

/** What the wire and the phones do on their own. */
void progress() {
    const auto all = in_flight;
    for (libusb_transfer* t : all) {
        const PhonePtr phone = phone_of(t);
        if (!plugged_in(phone)) {
            finish(t, LIBUSB_TRANSFER_NO_DEVICE, 0);
        } else if (is_in(t)) {
            const auto next = std::find_if(to_pc.begin(), to_pc.end(), [&](auto& p) { return p.first == phone; });
            if (next == to_pc.end()) continue;
            std::memcpy(t->buffer, next->second.data(), next->second.size());
            finish(t, LIBUSB_TRANSFER_COMPLETED, static_cast<int>(next->second.size()));
            to_pc.erase(next);
        } else if (phone->app_reads) {
            phone->received.emplace_back(t->buffer, t->buffer + t->length);
            finish(t, LIBUSB_TRANSFER_COMPLETED, t->length);
        }
    }
}

void unref(libusb_device* device) {
    if (--device->references == 0) delete device;
}

void remove_from_bus(libusb_device* device) {
    std::erase(bus, device);
    unref(device);
}

}  // namespace

void plug_in(PhonePtr phone) {
    std::lock_guard lock(mutex);
    bus.push_back(new libusb_device{std::move(phone)});
    changed.notify_all();
}

void unplug(const PhonePtr& phone) {
    std::lock_guard lock(mutex);
    const auto at = std::find_if(bus.begin(), bus.end(), [&](libusb_device* d) { return d->phone == phone; });
    if (at != bus.end()) remove_from_bus(*at);
    changed.notify_all();
}

void unplug_all() {
    std::lock_guard lock(mutex);
    while (!bus.empty()) remove_from_bus(bus.back());
    to_pc.clear();
    changed.notify_all();
}

void locked(const std::function<void()>& action) {
    std::lock_guard lock(mutex);
    action();
    changed.notify_all();
}

bool eventually(const std::function<bool()>& condition) {
    std::unique_lock lock(mutex);
    return changed.wait_for(lock, std::chrono::seconds(2), condition);
}

void send(const PhonePtr& phone, std::vector<uint8_t> bytes) {
    std::lock_guard lock(mutex);
    to_pc.emplace_back(phone, std::move(bytes));
    changed.notify_all();
}

void break_transfers(const PhonePtr& phone, libusb_transfer_status status) {
    std::lock_guard lock(mutex);
    const auto all = in_flight;
    for (libusb_transfer* t : all) {
        if (phone_of(t) == phone) finish(t, status, 0);
    }
    changed.notify_all();
}

int transfers_in_flight(uint8_t direction) {
    std::lock_guard lock(mutex);
    return static_cast<int>(std::count_if(in_flight.begin(), in_flight.end(),
                                          [&](libusb_transfer* t) { return (t->endpoint & 0x80) == direction; }));
}

int max_out_in_flight() {
    std::lock_guard lock(mutex);
    return max_out;
}

int violations() {
    std::lock_guard lock(mutex);
    return violation_count;
}

int open_handles() {
    std::lock_guard lock(mutex);
    return handle_count;
}

}  // namespace fake

using namespace fake;

extern "C" {

int LIBUSB_CALL libusb_init(libusb_context** context) {
    *context = &the_context;
    return 0;
}
void LIBUSB_CALL libusb_exit(libusb_context*) {}
const char* LIBUSB_CALL libusb_strerror(int) { return "pretend error"; }
const char* LIBUSB_CALL libusb_error_name(int) { return "PRETEND_ERROR"; }

ssize_t LIBUSB_CALL libusb_get_device_list(libusb_context*, libusb_device*** list) {
    std::lock_guard lock(mutex);
    *list = new libusb_device*[bus.size() + 1]();
    for (size_t i = 0; i < bus.size(); ++i) {
        (*list)[i] = bus[i];
        ++bus[i]->references;
    }
    return static_cast<ssize_t>(bus.size());
}
void LIBUSB_CALL libusb_free_device_list(libusb_device** list, int unref_devices) {
    for (size_t i = 0; unref_devices && list[i]; ++i) libusb_unref_device(list[i]);
    delete[] list;
}
libusb_device* LIBUSB_CALL libusb_ref_device(libusb_device* device) {
    std::lock_guard lock(mutex);
    ++device->references;
    return device;
}
void LIBUSB_CALL libusb_unref_device(libusb_device* device) {
    std::lock_guard lock(mutex);
    unref(device);
}

uint8_t LIBUSB_CALL libusb_get_bus_number(libusb_device* device) { return device->phone->info.bus; }
uint8_t LIBUSB_CALL libusb_get_device_address(libusb_device* device) { return device->phone->info.address; }
int LIBUSB_CALL libusb_get_device_speed(libusb_device* device) { return device->phone->speed; }
int LIBUSB_CALL libusb_get_device_descriptor(libusb_device* device, libusb_device_descriptor* d) {
    *d = {};
    d->idVendor = device->phone->info.vendor;
    d->idProduct = device->phone->info.product;
    d->bDeviceClass = device->phone->info.device_class;
    return 0;
}

int LIBUSB_CALL libusb_get_active_config_descriptor(libusb_device* device, libusb_config_descriptor** config) {
    const auto& interfaces = device->phone->info.interfaces;
    auto* list = new libusb_interface[interfaces.size()]();
    for (size_t i = 0; i < interfaces.size(); ++i) {
        // An interrupt endpoint first, which must not be taken for a bulk endpoint.
        auto* endpoints = new libusb_endpoint_descriptor[3]();
        uint8_t count = 0;
        const auto add = [&](uint8_t address, uint8_t type) {
            endpoints[count].bEndpointAddress = address;
            endpoints[count++].bmAttributes = type;
        };
        add(0x8f, LIBUSB_TRANSFER_TYPE_INTERRUPT);
        if (interfaces[i].bulk_in) add(interfaces[i].bulk_in, LIBUSB_TRANSFER_TYPE_BULK);
        if (interfaces[i].bulk_out) add(interfaces[i].bulk_out, LIBUSB_TRANSFER_TYPE_BULK);
        auto* setting = new libusb_interface_descriptor[1]();
        setting->bInterfaceNumber = interfaces[i].number;
        setting->bInterfaceClass = interfaces[i].device_class;
        setting->bInterfaceSubClass = interfaces[i].subclass;
        setting->bInterfaceProtocol = interfaces[i].protocol;
        setting->bNumEndpoints = count;
        setting->endpoint = endpoints;
        list[i].altsetting = setting;
        list[i].num_altsetting = 1;
    }
    *config = new libusb_config_descriptor{};
    (*config)->bNumInterfaces = static_cast<uint8_t>(interfaces.size());
    (*config)->interface = list;
    return 0;
}
int LIBUSB_CALL libusb_get_config_descriptor(libusb_device*, uint8_t, libusb_config_descriptor**) {
    return LIBUSB_ERROR_NOT_FOUND;
}
void LIBUSB_CALL libusb_free_config_descriptor(libusb_config_descriptor* config) {
    for (int i = 0; i < config->bNumInterfaces; ++i) {
        delete[] config->interface[i].altsetting->endpoint;
        delete[] config->interface[i].altsetting;
    }
    delete[] config->interface;
    delete config;
}

int LIBUSB_CALL libusb_open(libusb_device* device, libusb_device_handle** handle) {
    std::lock_guard lock(mutex);
    if (!plugged_in(device->phone)) return LIBUSB_ERROR_NO_DEVICE;
    ++device->phone->opens;
    if (device->phone->open_error != 0) return device->phone->open_error;
    ++device->references;
    ++handle_count;
    *handle = new libusb_device_handle{device};
    return 0;
}
void LIBUSB_CALL libusb_close(libusb_device_handle* handle) {
    std::lock_guard lock(mutex);
    const auto uses = [&](const libusb_transfer* t) { return t->dev_handle == handle; };
    if (std::any_of(in_flight.begin(), in_flight.end(), uses) ||
        std::any_of(done.begin(), done.end(), [&](const Done& d) { return uses(d.transfer); })) {
        ++violation_count;
    }
    --handle_count;
    unref(handle->device);
    delete handle;
    changed.notify_all();
}
int LIBUSB_CALL libusb_get_configuration(libusb_device_handle*, int* configuration) {
    *configuration = 1;
    return 0;
}
int LIBUSB_CALL libusb_set_configuration(libusb_device_handle*, int) { return 0; }
int LIBUSB_CALL libusb_claim_interface(libusb_device_handle* handle, int number) {
    if (handle->device->phone->claim_error) return handle->device->phone->claim_error;
    handle->claimed = number;
    return 0;
}
int LIBUSB_CALL libusb_release_interface(libusb_device_handle* handle, int number) {
    std::lock_guard lock(mutex);
    if (handle->claimed != number) ++violation_count;
    return 0;
}
int LIBUSB_CALL libusb_clear_halt(libusb_device_handle* handle, unsigned char) {
    std::lock_guard lock(mutex);
    ++handle->device->phone->clear_halts;
    return 0;
}
int LIBUSB_CALL libusb_reset_device(libusb_device_handle* handle) {
    const PhonePtr phone = handle->device->phone;
    ++phone->resets;
    if (phone->on_reset) phone->on_reset();
    return 0;
}

int LIBUSB_CALL libusb_control_transfer(libusb_device_handle* handle, uint8_t type, uint8_t request, uint16_t value,
                                        uint16_t index, unsigned char* data, uint16_t length, unsigned int) {
    const PhonePtr phone = handle->device->phone;
    if (request == 51 && type == 0xc0 && value == 0 && index == 0 && length == 2) {
        ++phone->questions;
        if (phone->protocol < 0) return phone->protocol;
        data[0] = static_cast<uint8_t>(phone->protocol);
        data[1] = static_cast<uint8_t>(phone->protocol >> 8);
        return 2;
    }
    if (request == 52 && type == 0x40 && value == 0 && index == phone->strings.size()) {
        phone->strings.emplace_back(reinterpret_cast<char*>(data), length);
        return length;
    }
    if (request == 53 && type == 0x40 && value == 0 && index == 0 && length == 0) {
        if (phone->on_start) phone->on_start();
        return 0;
    }
    return LIBUSB_ERROR_PIPE;
}

libusb_transfer* LIBUSB_CALL libusb_alloc_transfer(int) { return new libusb_transfer{}; }
void LIBUSB_CALL libusb_free_transfer(libusb_transfer* transfer) {
    std::lock_guard lock(mutex);
    if (std::find(in_flight.begin(), in_flight.end(), transfer) != in_flight.end()) ++violation_count;
    delete transfer;
}
int LIBUSB_CALL libusb_submit_transfer(libusb_transfer* transfer) {
    std::lock_guard lock(mutex);
    if (std::find(in_flight.begin(), in_flight.end(), transfer) != in_flight.end()) ++violation_count;
    if (!plugged_in(phone_of(transfer))) return LIBUSB_ERROR_NO_DEVICE;
    in_flight.push_back(transfer);
    max_out = std::max(max_out, static_cast<int>(std::count_if(in_flight.begin(), in_flight.end(), [](auto* t) {
                           return !is_in(t) && t->length > 0;
                       })));
    changed.notify_all();
    return 0;
}
int LIBUSB_CALL libusb_cancel_transfer(libusb_transfer* transfer) {
    std::lock_guard lock(mutex);
    if (std::find(in_flight.begin(), in_flight.end(), transfer) == in_flight.end()) return LIBUSB_ERROR_NOT_FOUND;
    finish(transfer, LIBUSB_TRANSFER_CANCELLED, 0);
    changed.notify_all();
    return 0;
}

int LIBUSB_CALL libusb_handle_events_timeout_completed(libusb_context*, timeval* limit, int*) {
    std::unique_lock lock(mutex);
    changed.wait_for(lock, std::chrono::microseconds(limit->tv_sec * 1'000'000 + limit->tv_usec), [] {
        progress();
        return interrupted || !done.empty();
    });
    interrupted = false;
    while (!done.empty()) {
        const Done d = done.front();
        done.pop_front();
        d.transfer->status = d.status;
        d.transfer->actual_length = d.length;
        lock.unlock();
        d.transfer->callback(d.transfer);
        lock.lock();
    }
    changed.notify_all();
    return 0;
}
void LIBUSB_CALL libusb_interrupt_event_handler(libusb_context*) {
    std::lock_guard lock(mutex);
    interrupted = true;
    changed.notify_all();
}

}  // extern "C"
