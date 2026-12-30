#include "fake_vrserver.h"

#include <dlfcn.h>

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

// FakeResources

std::unique_ptr<FakeResources> FakeResources::create() {
    std::unique_ptr<FakeResources> r(new FakeResources);
    r->vulkan_ = driver::Vulkan::open();
    if (!r->vulkan_) return nullptr;
    for (const auto& candidate : r->vulkan_->candidates("")) {
        if (!r->gpu_) r->gpu_ = r->vulkan_->open_gpu(candidate);
    }
    if (!r->gpu_) return nullptr;
    VkCommandPoolCreateInfo pool{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pool.queueFamilyIndex = r->gpu_->family;
    if (r->gpu_->CreateCommandPool(r->gpu_->device, &pool, nullptr, &r->pool_) != VK_SUCCESS) return nullptr;
    return r;
}

FakeResources::~FakeResources() {
    if (!gpu_) return;
    for (auto& [handle, image] : images_) driver::destroy_image(*gpu_, image.image);
    if (pool_) gpu_->DestroyCommandPool(gpu_->device, pool_, nullptr);
}

size_t FakeResources::alive() const {
    std::lock_guard lock(mutex_);
    return images_.size();
}

bool FakeResources::NewSharedVulkanImage(uint32_t format, uint32_t width, uint32_t height, bool renderable, bool,
                                         bool depth, bool, bool is_mutable, uint32_t mips, uint32_t layers,
                                         uint32_t flags, uint32_t usage, vr::SharedTextureHandle_t* out) {
    std::lock_guard lock(mutex_);
    VkExternalMemoryImageCreateInfo external{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
    external.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    VkImageCreateInfo info{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    info.pNext = &external;
    info.flags = flags;
    if (is_mutable) info.flags |= VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
    info.imageType = VK_IMAGE_TYPE_2D;
    info.format = static_cast<VkFormat>(format);
    info.extent = {width, height, 1};
    info.mipLevels = mips;
    info.arrayLayers = layers;
    info.samples = VK_SAMPLE_COUNT_1_BIT;
    info.usage = usage | VK_IMAGE_USAGE_SAMPLED_BIT;
    if (renderable) {
        info.usage |= depth ? VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT : VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    }
    Image image;
    image.image.width = width;
    image.image.height = height;
    if (gpu_->CreateImage(gpu_->device, &info, nullptr, &image.image.image) != VK_SUCCESS) return false;
    VkImageMemoryRequirementsInfo2 which{VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2};
    which.image = image.image.image;
    VkMemoryRequirements2 needs{VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2};
    gpu_->GetImageMemoryRequirements2(gpu_->device, &which, &needs);
    VkExportMemoryAllocateInfo exported{VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO};
    exported.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    VkMemoryAllocateInfo allocate{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    allocate.pNext = &exported;
    allocate.allocationSize = needs.memoryRequirements.size;
    allocate.memoryTypeIndex = static_cast<uint32_t>(
        gpu_->memory_type(needs.memoryRequirements.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
    if (gpu_->AllocateMemory(gpu_->device, &allocate, nullptr, &image.image.memory) != VK_SUCCESS ||
        gpu_->BindImageMemory(gpu_->device, image.image.image, image.image.memory, 0) != VK_SUCCESS) {
        driver::destroy_image(*gpu_, image.image);
        return false;
    }
    *out = next_++;
    images_[*out] = image;
    return true;
}

bool FakeResources::RefResource(vr::SharedTextureHandle_t handle, uint64_t* ipc_handle) {
    std::lock_guard lock(mutex_);
    const auto found = images_.find(handle);
    if (found == images_.end()) return false;
    ++found->second.references;
    if (ipc_handle) {
        *ipc_handle = next_++;
        ipc_handles_[*ipc_handle] = handle;
    }
    return true;
}

bool FakeResources::UnrefResource(vr::SharedTextureHandle_t handle) {
    std::lock_guard lock(mutex_);
    const auto found = images_.find(handle);
    if (found == images_.end()) give_up("released a texture once too often");
    if (--found->second.references == 0) {
        driver::destroy_image(*gpu_, found->second.image);
        images_.erase(found);
    }
    return true;
}

bool FakeResources::ReceiveSharedFd(uint64_t ipc_handle, int* fd) {
    std::lock_guard lock(mutex_);
    const auto found = ipc_handles_.find(ipc_handle);
    if (found == ipc_handles_.end()) return false;
    VkMemoryGetFdInfoKHR info{VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR};
    info.memory = images_.at(found->second).image.memory;
    info.handleType = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    ipc_handles_.erase(found);
    return gpu_->GetMemoryFdKHR(gpu_->device, &info, fd) == VK_SUCCESS;
}

void FakeResources::submit(const std::function<void(VkCommandBuffer)>& record) {
    VkCommandBufferAllocateInfo allocate{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    allocate.commandPool = pool_;
    allocate.commandBufferCount = 1;
    VkCommandBuffer command;
    if (gpu_->AllocateCommandBuffers(gpu_->device, &allocate, &command) != VK_SUCCESS) give_up("no command buffer");
    const VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    gpu_->BeginCommandBuffer(command, &begin);
    record(command);
    gpu_->EndCommandBuffer(command);
    VkSubmitInfo info{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    info.commandBufferCount = 1;
    info.pCommandBuffers = &command;
    if (gpu_->QueueSubmit(gpu_->queue, 1, &info, VK_NULL_HANDLE) != VK_SUCCESS) give_up("cannot submit");
    gpu_->DeviceWaitIdle(gpu_->device);  // the pool frees the command buffer
}

void FakeResources::paint(vr::SharedTextureHandle_t handle,
                          const std::function<std::array<uint8_t, 4>(uint32_t, uint32_t)>& pixel) {
    std::lock_guard lock(mutex_);
    const auto& image = images_.at(handle).image;
    VkBufferCreateInfo info{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    info.size = VkDeviceSize{image.width} * image.height * 4;
    info.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
    VkBuffer buffer;
    if (gpu_->CreateBuffer(gpu_->device, &info, nullptr, &buffer) != VK_SUCCESS) give_up("no buffer");
    VkMemoryRequirements needs;
    gpu_->GetBufferMemoryRequirements(gpu_->device, buffer, &needs);
    VkMemoryAllocateInfo allocate{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    allocate.allocationSize = needs.size;
    allocate.memoryTypeIndex = static_cast<uint32_t>(gpu_->memory_type(
        needs.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT));
    VkDeviceMemory memory;
    void* mapped = nullptr;
    if (gpu_->AllocateMemory(gpu_->device, &allocate, nullptr, &memory) != VK_SUCCESS ||
        gpu_->BindBufferMemory(gpu_->device, buffer, memory, 0) != VK_SUCCESS ||
        gpu_->MapMemory(gpu_->device, memory, 0, VK_WHOLE_SIZE, 0, &mapped) != VK_SUCCESS) {
        give_up("no buffer memory");
    }
    auto* bytes = static_cast<uint8_t*>(mapped);
    for (uint32_t y = 0; y < image.height; ++y) {
        for (uint32_t x = 0; x < image.width; ++x, bytes += 4) {
            const auto p = pixel(x, y);
            std::copy(p.begin(), p.end(), bytes);
        }
    }
    submit([&](VkCommandBuffer command) {
        VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        b.image = image.image;
        b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        b.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        b.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        b.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        gpu_->CmdPipelineBarrier(command, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0,
                                 nullptr, 0, nullptr, 1, &b);
        VkBufferImageCopy copy{};
        copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        copy.imageExtent = {image.width, image.height, 1};
        gpu_->CmdCopyBufferToImage(command, buffer, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
        b.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        b.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        b.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
        b.dstAccessMask = 0;
        b.srcQueueFamilyIndex = gpu_->family;
        b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL;
        gpu_->CmdPipelineBarrier(command, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0,
                                 nullptr, 0, nullptr, 1, &b);
    });
    gpu_->DestroyBuffer(gpu_->device, buffer, nullptr);
    gpu_->FreeMemory(gpu_->device, memory, nullptr);
}

// FakeVrServer

FakeVrServer::FakeVrServer(std::string name) : name_(std::move(name)) {
    library_ = dlopen(DRIVER_DIR "/bin/linux64/driver_opencardboardlink.so", RTLD_NOW | RTLD_LOCAL);
    if (!library_) give_up(dlerror());
    const auto factory = reinterpret_cast<void* (*)(const char*, int*)>(dlsym(library_, "HmdDriverFactory"));
    if (!factory) give_up("no HmdDriverFactory");
    int error = 0;
    if (factory("IServerTrackedDeviceProvider_999", &error) || error != vr::VRInitError_Init_InterfaceNotFound) {
        give_up("the driver claims an unknown interface");
    }
    provider =
        static_cast<vr::IServerTrackedDeviceProvider*>(factory(vr::IServerTrackedDeviceProvider_Version, &error));
    if (!provider) give_up("no provider");
}

FakeVrServer::~FakeVrServer() { dlclose(library_); }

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
