#pragma once

#include <cstdint>
#include <vector>

/** Which USB devices are phones. Only looks at descriptors, so nothing is sent to any device. */
namespace ocl::usb {

struct Interface {
    uint8_t number = 0;
    uint8_t device_class = 0, subclass = 0, protocol = 0;
    uint8_t bulk_in = 0, bulk_out = 0;  // endpoint addresses, 0 if there is none
};

struct Device {
    uint8_t bus = 0, address = 0;
    uint16_t vendor = 0, product = 0;
    uint8_t device_class = 0;
    std::vector<Interface> interfaces;  // of the active configuration, first alternate setting

    /** The address changes whenever a device is plugged in or re-enumerates. */
    bool same_as(const Device& other) const {
        return bus == other.bus && address == other.address && vendor == other.vendor && product == other.product;
    }
};

/** Already in accessory mode, in one of the variants that carry data and not only audio. */
bool is_accessory(const Device& device);

/** The interface that carries our bytes, not the one for adb. Null if there is none. */
const Interface* accessory_interface(const Device& device);

/** It offers file transfer, photo transfer or debugging the way Android does. */
bool is_surely_android(const Device& device);

/** Worth sending the accessory question to. Everything else on the bus is left alone. */
bool may_be_phone(const Device& device);

}  // namespace ocl::usb
