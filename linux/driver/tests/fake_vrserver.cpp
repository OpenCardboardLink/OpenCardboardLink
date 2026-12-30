#include "fake_vrserver.h"

#ifdef _WIN32
#include <windows.h>
#define LIBRARY DRIVER_DIR "/bin/win64/driver_opencardboardlink.dll"
#else
#include <dlfcn.h>
#define LIBRARY DRIVER_DIR "/bin/linux64/driver_opencardboardlink.so"
#endif

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <thread>

#include "ocl/clock.h"

namespace ocl::test {
namespace {

[[noreturn]] void give_up(const char* why) {
    std::fprintf(stderr, "fake vrserver: %s\n", why);
    std::exit(1);
}

}  // namespace

bool eventually(const std::function<bool()>& condition) {
    const uint64_t deadline = now_ns() + 5'000'000'000;
    while (!condition()) {
        if (now_ns() > deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }
    return true;
}

FakeVrServer::FakeVrServer(std::string name) : name_(std::move(name)) {
    using Factory = void* (*)(const char*, int*);
#ifdef _WIN32
    library_ = LoadLibraryA(LIBRARY);
    if (!library_) give_up("cannot load " LIBRARY);
    const auto factory = reinterpret_cast<Factory>(
        reinterpret_cast<void*>(GetProcAddress(static_cast<HMODULE>(library_), "HmdDriverFactory")));
#else
    library_ = dlopen(LIBRARY, RTLD_NOW | RTLD_LOCAL);
    if (!library_) give_up(dlerror());
    const auto factory = reinterpret_cast<Factory>(dlsym(library_, "HmdDriverFactory"));
#endif
    if (!factory) give_up("no HmdDriverFactory");
    int error = 0;
    if (factory("IServerTrackedDeviceProvider_999", &error) || error != vr::VRInitError_Init_InterfaceNotFound) {
        give_up("the driver claims an unknown interface");
    }
    provider =
        static_cast<vr::IServerTrackedDeviceProvider*>(factory(vr::IServerTrackedDeviceProvider_Version, &error));
    if (!provider) give_up("no provider");
}

FakeVrServer::~FakeVrServer() {
#ifdef _WIN32
    FreeLibrary(static_cast<HMODULE>(library_));
#else
    dlclose(library_);
#endif
}

void* FakeVrServer::GetGenericInterface(const char* version, vr::EVRInitError* error) {
    if (error) *error = vr::VRInitError_None;
    const std::string v = version;
    if (v == vr::IVRServerDriverHost_Version) return static_cast<vr::IVRServerDriverHost*>(this);
    if (v == vr::IVRSettings_Version) return static_cast<vr::IVRSettings*>(this);
    if (v == vr::IVRProperties_Version) return static_cast<vr::IVRProperties*>(this);
    if (v == vr::IVRDriverLog_Version) return static_cast<vr::IVRDriverLog*>(this);
    if (v == vr::IVRDriverManager_Version) return static_cast<vr::IVRDriverManager*>(this);
    if (v == vr::IVRResources_Version) return static_cast<vr::IVRResources*>(this);
    if (v == vr::IVRDriverInput_Version) return static_cast<vr::IVRDriverInput*>(this);
    if (v == vr::IVRIPCResourceManagerClient_Version && resources) return resources;
    if (error) *error = vr::VRInitError_Init_InterfaceNotFound;
    return nullptr;
}

bool FakeVrServer::TrackedDeviceAdded(const char* serial, vr::ETrackedDeviceClass kind,
                                      vr::ITrackedDeviceServerDriver* driver) {
    if (kind == vr::TrackedDeviceClass_HMD && !accept_hmd) return false;
    uint32_t id;
    {
        std::lock_guard lock(mutex_);
        id = static_cast<uint32_t>(devices_.size());
        devices_.push_back({serial, kind, driver});
    }
    return driver->Activate(id) == vr::VRInitError_None;
}

size_t FakeVrServer::device_count() {
    std::lock_guard lock(mutex_);
    return devices_.size();
}

int FakeVrServer::device(const std::string& serial) {
    std::lock_guard lock(mutex_);
    for (size_t i = 0; i < devices_.size(); ++i) {
        if (devices_[i].serial == serial) return static_cast<int>(i);
    }
    return -1;
}

FakeVrServer::Device FakeVrServer::at(int index) {
    std::lock_guard lock(mutex_);
    return devices_.at(static_cast<size_t>(index));
}

void FakeVrServer::TrackedDevicePoseUpdated(uint32_t device, const vr::DriverPose_t& pose, uint32_t size) {
    if (size != sizeof pose) give_up("wrong pose size");
    std::lock_guard lock(mutex_);
    if (device >= devices_.size()) give_up("pose of an unknown device");
    poses_[device].pose = pose;
    ++poses_[device].count;
}

vr::DriverPose_t FakeVrServer::pose(int device) {
    std::lock_guard lock(mutex_);
    return poses_[static_cast<uint32_t>(device)].pose;
}

uint64_t FakeVrServer::pose_count(int device) {
    std::lock_guard lock(mutex_);
    return poses_[static_cast<uint32_t>(device)].count;
}

void FakeVrServer::VsyncEvent(double) {
    std::lock_guard lock(mutex_);
    ++vsyncs_;
}

uint64_t FakeVrServer::vsyncs() {
    std::lock_guard lock(mutex_);
    return vsyncs_;
}

bool FakeVrServer::PollNextEvent(vr::VREvent_t* event, uint32_t size) {
    if (size != sizeof *event) give_up("wrong event size");
    std::lock_guard lock(mutex_);
    if (events_.empty()) return false;
    *event = events_.front();
    events_.erase(events_.begin());
    return true;
}

void FakeVrServer::SetDisplayEyeToHead(uint32_t, const vr::HmdMatrix34_t& left, const vr::HmdMatrix34_t& right) {
    eyes[0] = left;
    eyes[1] = right;
}

void FakeVrServer::SetDisplayProjectionRaw(uint32_t, const vr::HmdRect2_t& left, const vr::HmdRect2_t& right) {
    projection[0] = left;
    projection[1] = right;
}

void FakeVrServer::SetRecommendedRenderTargetSize(uint32_t, uint32_t width, uint32_t height) {
    render_width = width;
    render_height = height;
}

void FakeVrServer::SetBool(const char*, const char* key, bool value, vr::EVRSettingsError*) {
    std::lock_guard lock(mutex_);
    set_keys_.push_back(std::string(key) + (value ? "=true" : "=false"));
}

bool FakeVrServer::setting_was_set(const std::string& key) {
    std::lock_guard lock(mutex_);
    return std::find(set_keys_.begin(), set_keys_.end(), key) != set_keys_.end();
}

int32_t FakeVrServer::GetInt32(const char*, const char*, vr::EVRSettingsError* error) {
    if (error) *error = vr::VRSettingsError_UnsetSettingHasNoDefault;
    return 0;
}

float FakeVrServer::GetFloat(const char*, const char*, vr::EVRSettingsError* error) {
    if (error) *error = vr::VRSettingsError_UnsetSettingHasNoDefault;
    return 0;
}

void FakeVrServer::GetString(const char*, const char* key, char* value, uint32_t size, vr::EVRSettingsError*) {
    std::snprintf(value, size, "%s", std::strcmp(key, "connectionName") == 0 ? name_.c_str() : "");
}

vr::ETrackedPropertyError FakeVrServer::ReadPropertyBatch(uint64_t container, vr::PropertyRead_t* batch,
                                                          uint32_t count) {
    std::lock_guard lock(mutex_);
    for (uint32_t i = 0; i < count; ++i) {
        const auto& values = properties_[container];
        const auto found = values.find(batch[i].prop);
        if (found == values.end()) {
            batch[i].eError = vr::TrackedProp_ValueNotProvidedByDevice;
            continue;
        }
        batch[i].unRequiredBufferSize = static_cast<uint32_t>(found->second.size());
        batch[i].eError =
            batch[i].unBufferSize < found->second.size() ? vr::TrackedProp_BufferTooSmall : vr::TrackedProp_Success;
        if (batch[i].eError != vr::TrackedProp_Success) continue;
        std::copy(found->second.begin(), found->second.end(), static_cast<uint8_t*>(batch[i].pvBuffer));
        // Every property the driver reads back is a float.
        batch[i].unTag = vr::k_unFloatPropertyTag;
    }
    return vr::TrackedProp_Success;
}

vr::ETrackedPropertyError FakeVrServer::WritePropertyBatch(uint64_t container, vr::PropertyWrite_t* batch,
                                                           uint32_t count) {
    std::lock_guard lock(mutex_);
    for (uint32_t i = 0; i < count; ++i) {
        const auto* bytes = static_cast<const uint8_t*>(batch[i].pvBuffer);
        properties_[container][batch[i].prop].assign(bytes, bytes + batch[i].unBufferSize);
        batch[i].eError = vr::TrackedProp_Success;
    }
    return vr::TrackedProp_Success;
}

std::vector<uint8_t> FakeVrServer::property(int device, vr::ETrackedDeviceProperty property) {
    std::lock_guard lock(mutex_);
    return properties_[static_cast<uint64_t>(device) + 1][property];
}

std::string FakeVrServer::text(int device, vr::ETrackedDeviceProperty p) {
    const auto bytes = property(device, p);
    return bytes.empty() ? "" : std::string(bytes.begin(), bytes.end() - 1);
}

float FakeVrServer::number(int device, vr::ETrackedDeviceProperty p) {
    const auto bytes = property(device, p);
    float value = std::numeric_limits<float>::quiet_NaN();
    if (bytes.size() == sizeof value) std::memcpy(&value, bytes.data(), sizeof value);
    return value;
}

bool FakeVrServer::flag(int device, vr::ETrackedDeviceProperty p) {
    const auto bytes = property(device, p);
    return !bytes.empty() && bytes[0] != 0;
}

void FakeVrServer::set_float(int device, vr::ETrackedDeviceProperty p, float value) {
    std::lock_guard lock(mutex_);
    auto& bytes = properties_[static_cast<uint64_t>(device) + 1][p];
    bytes.resize(sizeof value);
    std::memcpy(bytes.data(), &value, sizeof value);
}

void FakeVrServer::Log(const char* line) {
    std::lock_guard lock(mutex_);
    std::printf("     driver: %s\n", line);
    log_.push_back(line);
}

bool FakeVrServer::logged(const std::string& part) {
    std::lock_guard lock(mutex_);
    return std::any_of(log_.begin(), log_.end(), [&](const auto& l) { return l.find(part) != std::string::npos; });
}

vr::EVRInputError FakeVrServer::create(uint64_t container, const char* path, Component* handle) {
    std::lock_guard lock(mutex_);
    inputs_.push_back({container, path, std::numeric_limits<float>::quiet_NaN()});
    *handle = inputs_.size();
    return vr::VRInputError_None;
}

vr::EVRInputError FakeVrServer::set(Component component, float value) {
    std::lock_guard lock(mutex_);
    if (component == 0 || component > inputs_.size()) give_up("update of an unknown input");
    inputs_[component - 1].value = value;
    return vr::VRInputError_None;
}

float FakeVrServer::input(int device, const std::string& path) {
    std::lock_guard lock(mutex_);
    for (const Input& i : inputs_) {
        if (i.container == static_cast<uint64_t>(device) + 1 && i.path == path) return i.value;
    }
    return std::numeric_limits<float>::quiet_NaN();
}

std::vector<std::string> FakeVrServer::components(int device) {
    std::lock_guard lock(mutex_);
    std::vector<std::string> result;
    for (const Input& i : inputs_) {
        if (i.container == static_cast<uint64_t>(device) + 1) result.push_back(i.path);
    }
    return result;
}

void FakeVrServer::vibrate(int device, float seconds, float frequency, float amplitude) {
    std::lock_guard lock(mutex_);
    vr::VREvent_t event{};
    event.eventType = vr::VREvent_Input_HapticVibration;
    vr::VREvent_HapticVibration_t h{};
    h.containerHandle = static_cast<uint64_t>(device) + 1;
    for (size_t i = 0; i < inputs_.size(); ++i) {
        if (inputs_[i].container == h.containerHandle && inputs_[i].path == "/output/haptic") h.componentHandle = i + 1;
    }
    h.fDurationSeconds = seconds;
    h.fFrequency = frequency;
    h.fAmplitude = amplitude;
    std::memcpy(static_cast<void*>(&event.data), &h, sizeof h);  // packed, so there is no aligned reference to it
    events_.push_back(event);
}

}  // namespace ocl::test
