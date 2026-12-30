#include <openvr_driver.h>

#include <cstring>

#include "provider.h"

/** The one function SteamVR looks up in this library. */
extern "C" __attribute__((visibility("default"))) void* HmdDriverFactory(const char* name, int* error) {
    static ocl::driver::Provider provider;
    if (std::strcmp(name, vr::IServerTrackedDeviceProvider_Version) == 0) {
        return static_cast<vr::IServerTrackedDeviceProvider*>(&provider);
    }
    if (error) *error = vr::VRInitError_Init_InterfaceNotFound;
    return nullptr;
}
