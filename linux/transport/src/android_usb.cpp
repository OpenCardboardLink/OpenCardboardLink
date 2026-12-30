#include "android_usb.h"

#include <algorithm>

namespace ocl::usb {
namespace {

/**
 * Makers of Android phones. Older phones offer MTP on an interface with the anonymous class ff/ff/00, which network
 * adapters use as well, so there the vendor has to decide. Makers that sell many docks and network adapters (Lenovo,
 * Asus, Microsoft) are left out on purpose; their phones are still found by MTP or adb.
 * Keep in step with 70-opencardboardlink-usb.rules.
 */
constexpr uint16_t kPhoneVendors[] = {
    0x04e8,  // Samsung
    0x05c6,  // Qualcomm
    0x0bb4,  // HTC
    0x0e8d,  // MediaTek
    0x0fce,  // Sony
    0x1004,  // LG
    0x109b,  // Hisense
    0x12d1,  // Huawei
    0x1782,  // Spreadtrum
    0x18d1,  // Google
    0x19d2,  // ZTE
    0x1bbb,  // TCL, Alcatel
    0x1ebf,  // Coolpad
    0x2207,  // Rockchip
    0x22b8,  // Motorola
    0x22d9,  // Oppo, Realme
    0x2717,  // Xiaomi
    0x2a45,  // Meizu
    0x2a47,  // BQ
    0x2a70,  // OnePlus
    0x2a96,  // Micromax
    0x2ae5,  // Fairphone
    0x2b0e,  // LeEco
    0x2d95,  // Vivo
    0x2e04,  // Nokia (HMD)
    0x2e17,  // Essential
};

bool is(const Interface& i, uint8_t device_class, uint8_t subclass, uint8_t protocol) {
    return i.device_class == device_class && i.subclass == subclass && i.protocol == protocol;
}

bool is_phone_vendor(uint16_t vendor) {
    return std::find(std::begin(kPhoneVendors), std::end(kPhoneVendors), vendor) != std::end(kPhoneVendors);
}

bool any_interface(const Device& device, auto condition) {
    return std::any_of(device.interfaces.begin(), device.interfaces.end(), condition);
}

}  // namespace

const Interface* accessory_interface(const Device& device) {
    for (const Interface& i : device.interfaces) {
        if (i.device_class == 0xff && i.subclass != 0x42 && i.bulk_in != 0 && i.bulk_out != 0) return &i;
    }
    return nullptr;
}

bool is_accessory(const Device& device) {
    // 2d02 and 2d03 only have audio.
    return device.vendor == 0x18d1 && (device.product == 0x2d00 || device.product == 0x2d01 ||
                                       device.product == 0x2d04 || device.product == 0x2d05);
}

bool is_surely_android(const Device& device) {
    const bool vendor_known = is_phone_vendor(device.vendor);
    return any_interface(device, [&](const Interface& i) {
        return is(i, 0xff, 0x42, 0x01) ||                  // adb
               (vendor_known && (is(i, 0x06, 0x01, 0x01) ||  // MTP or PTP
                                 is(i, 0xff, 0xff, 0x00)));  // MTP before Android 8
    });
}

bool may_be_phone(const Device& device) {
    constexpr uint8_t kHub = 0x09, kPrinter = 0x07;
    if (device.device_class == kHub || is_accessory(device)) return false;
    if (any_interface(device, [](const Interface& i) { return i.device_class == kPrinter; })) return false;
    if (is_surely_android(device)) return true;
    const bool vendor_known = is_phone_vendor(device.vendor);
    return any_interface(device, [&](const Interface& i) {
        return is(i, 0x06, 0x01, 0x01) ||                 // a phone of an unknown maker, or a camera
               (vendor_known && is(i, 0xe0, 0x01, 0x03));  // sharing its network connection
    });
}

}  // namespace ocl::usb
