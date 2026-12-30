// The import follows ASVR's Linux driver, see third_party/driver_asvr.
#include "vulkan.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <strings.h>

#include <algorithm>
#include <cstring>

#include "ocl/log.h"

namespace ocl::driver {
namespace {

bool contains(const char* text, const std::string& part) { return strcasestr(text, part.c_str()) != nullptr; }

}  // namespace

std::unique_ptr<Vulkan> Vulkan::open() {
    // Never closed: GPU drivers leave threads and handlers behind that would then run unmapped code.
    static void* const library = dlopen("libvulkan.so.1", RTLD_NOW | RTLD_LOCAL);
    const auto get =
        library ? reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(library, "vkGetInstanceProcAddr")) : nullptr;
    const auto create = get ? reinterpret_cast<PFN_vkCreateInstance>(get(nullptr, "vkCreateInstance")) : nullptr;
    if (!create) {
        log("No picture: this PC has no Vulkan library (libvulkan.so.1)");
        return nullptr;
    }
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "OpenCardboardLink";
    app.apiVersion = VK_API_VERSION_1_1;
    VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    info.pApplicationInfo = &app;
    std::unique_ptr<Vulkan> vulkan(new Vulkan);
    if (const VkResult r = create(&info, nullptr, &vulkan->instance_); r != VK_SUCCESS) {
        log("No picture: Vulkan does not start (error %d)", r);
        vulkan->instance_ = VK_NULL_HANDLE;
        return nullptr;
    }
    bool complete = true;
#define F(function)                                                                                \
    vulkan->function = reinterpret_cast<PFN_vk##function>(get(vulkan->instance_, "vk" #function)); \
    complete &= vulkan->function != nullptr;
    OCL_VK_INSTANCE_FUNCTIONS(F)
#undef F
    if (!complete) {
        log("No picture: the Vulkan library is incomplete");
        return nullptr;
    }
    return vulkan;
}

Vulkan::~Vulkan() {
    if (instance_ && DestroyInstance) DestroyInstance(instance_, nullptr);
}

std::vector<Vulkan::Candidate> Vulkan::candidates(const std::string& wanted) const {
    uint32_t count = 0;
    EnumeratePhysicalDevices(instance_, &count, nullptr);
    std::vector<VkPhysicalDevice> devices(count);
    EnumeratePhysicalDevices(instance_, &count, devices.data());
    devices.resize(count);
    std::vector<Candidate> result;
    for (const VkPhysicalDevice device : devices) {
        VkPhysicalDeviceProperties p;
        GetPhysicalDeviceProperties(device, &p);
        if (p.apiVersion < VK_API_VERSION_1_1 || (!wanted.empty() && !contains(p.deviceName, wanted))) continue;
        const int score = p.deviceType == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU     ? 3
                          : p.deviceType == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ? 2
                          : p.deviceType == VK_PHYSICAL_DEVICE_TYPE_CPU            ? 0
                                                                                   : 1;
        result.push_back({device, p.deviceName, score});
    }
    // Stable: among equals, the order of the Vulkan library counts, which is what SteamVR sees too.
    std::stable_sort(result.begin(), result.end(), [](const auto& a, const auto& b) { return a.score > b.score; });
    if (result.empty()) {
        if (wanted.empty()) {
            log("No picture: no GPU with Vulkan 1.1");
        } else {
            log("No picture: no GPU with \"%s\" in its name; check the \"gpu\" setting", wanted.c_str());
        }
    }
    return result;
}

std::unique_ptr<Gpu> Vulkan::open_gpu(const Candidate& candidate) const {
    std::unique_ptr<Gpu> gpu(new Gpu);
    gpu->name = candidate.name;
    gpu->physical = candidate.device;

    uint32_t count = 0;
    GetPhysicalDeviceQueueFamilyProperties(candidate.device, &count, nullptr);
    std::vector<VkQueueFamilyProperties> families(count);
    GetPhysicalDeviceQueueFamilyProperties(candidate.device, &count, families.data());
    const auto graphics = std::find_if(families.begin(), families.end(),
                                       [](const auto& f) { return (f.queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0; });
    if (graphics == families.end()) return nullptr;
    gpu->family = static_cast<uint32_t>(graphics - families.begin());

    count = 0;
    EnumerateDeviceExtensionProperties(candidate.device, nullptr, &count, nullptr);
    std::vector<VkExtensionProperties> available(count);
    EnumerateDeviceExtensionProperties(candidate.device, nullptr, &count, available.data());
    const auto has = [&](const char* name) {
        return std::any_of(available.begin(), available.end(),
                           [&](const auto& e) { return std::strcmp(e.extensionName, name) == 0; });
    };
    std::vector<const char*> extensions{VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME};
    if (!has(extensions[0])) {
        log("%s cannot share images between programs", gpu->name.c_str());
        return nullptr;
    }
    if (has(VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME)) {
        extensions.push_back(VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME);
        gpu->dma_buf = true;
    }

    const float priority = 1;
    VkDeviceQueueCreateInfo queue{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    queue.queueFamilyIndex = gpu->family;
    queue.queueCount = 1;
    queue.pQueuePriorities = &priority;
    VkDeviceCreateInfo info{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    info.queueCreateInfoCount = 1;
    info.pQueueCreateInfos = &queue;
    info.enabledExtensionCount = static_cast<uint32_t>(extensions.size());
    info.ppEnabledExtensionNames = extensions.data();
    if (const VkResult r = CreateDevice(candidate.device, &info, nullptr, &gpu->device); r != VK_SUCCESS) {
        log("%s cannot be opened (error %d)", gpu->name.c_str(), r);
        gpu->device = VK_NULL_HANDLE;
        return nullptr;
    }
    bool complete = true;
#define F(function)                                                                                     \
    gpu->function = reinterpret_cast<PFN_vk##function>(GetDeviceProcAddr(gpu->device, "vk" #function)); \
    complete &= gpu->function != nullptr;
    OCL_VK_DEVICE_FUNCTIONS(F)
    OCL_VK_TEST_FUNCTIONS(F)
#undef F
    if (!complete) {
        log("The Vulkan driver of %s is incomplete", gpu->name.c_str());
        return nullptr;
    }
    gpu->GetDeviceQueue(gpu->device, gpu->family, 0, &gpu->queue);
    GetPhysicalDeviceMemoryProperties(candidate.device, &gpu->memory);
    VkPhysicalDeviceProperties p;
    GetPhysicalDeviceProperties(candidate.device, &p);
    gpu->implicit_sync = p.vendorID != 0x10DE || contains(p.deviceName, "NVK");  // NVIDIA's own driver has none
    return gpu;
}

Gpu::~Gpu() {
    if (device && DestroyDevice) DestroyDevice(device, nullptr);
}

int Gpu::memory_type(uint32_t types, VkMemoryPropertyFlags wanted) const {
    for (uint32_t i = 0; i < memory.memoryTypeCount; ++i) {
        if ((types & (1u << i)) && (memory.memoryTypes[i].propertyFlags & wanted) == wanted) return static_cast<int>(i);
    }
    return -1;
}

VkFormat view_format(VkFormat format) {
    // OpenVR takes 8 bit textures as gamma encoded ("ColorSpace_Auto"), and all others as linear.
    switch (format) {
        case VK_FORMAT_R8G8B8A8_UNORM: return VK_FORMAT_R8G8B8A8_SRGB;
        case VK_FORMAT_B8G8R8A8_UNORM: return VK_FORMAT_B8G8R8A8_SRGB;
        default: return format;
    }
}

namespace {

bool import_as(const Gpu& gpu, int fd, VkExternalMemoryHandleTypeFlagBits type, VkFormat format, SharedImage& out) {
    VkExternalMemoryImageCreateInfo external{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
    external.handleTypes = type;
    // Must describe the image like SteamVR created it, as asked for in DirectMode::CreateSwapTextureSet.
    VkImageCreateInfo info{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    info.pNext = &external;
    info.flags = VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT;
    info.imageType = VK_IMAGE_TYPE_2D;
    info.format = format;
    info.extent = {out.width, out.height, 1};
    info.mipLevels = 1;
    info.arrayLayers = 1;
    info.samples = VK_SAMPLE_COUNT_1_BIT;
    info.tiling = VK_IMAGE_TILING_OPTIMAL;
    info.usage = kSharedImageUsage;
    info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    if (gpu.CreateImage(gpu.device, &info, nullptr, &out.image) != VK_SUCCESS) {
        out.image = VK_NULL_HANDLE;
        return false;
    }
    VkImageMemoryRequirementsInfo2 which{VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2};
    which.image = out.image;
    VkMemoryDedicatedRequirements dedicated_needs{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS};
    VkMemoryRequirements2 needs{VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2};
    needs.pNext = &dedicated_needs;
    gpu.GetImageMemoryRequirements2(gpu.device, &which, &needs);

    // The memory type and whether the memory is dedicated must be what SteamVR chose, which nobody tells us. The driver
    // refuses wrong guesses, so the likely ones come first.
    const bool dedicated_first =
        dedicated_needs.prefersDedicatedAllocation || dedicated_needs.requiresDedicatedAllocation;
    for (const bool local : {true, false}) {
        for (uint32_t i = 0; i < gpu.memory.memoryTypeCount; ++i) {
            const bool is_local = gpu.memory.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
            if (!(needs.memoryRequirements.memoryTypeBits & (1u << i)) || is_local != local) continue;
            for (const bool dedicated : {dedicated_first, !dedicated_first}) {
                VkMemoryDedicatedAllocateInfo only{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
                only.image = out.image;
                VkImportMemoryFdInfoKHR from{VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR};
                from.pNext = dedicated ? &only : nullptr;
                from.handleType = type;
                from.fd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
                if (from.fd < 0) return false;
                VkMemoryAllocateInfo allocate{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
                allocate.pNext = &from;
                allocate.allocationSize = needs.memoryRequirements.size;
                allocate.memoryTypeIndex = i;
                if (gpu.AllocateMemory(gpu.device, &allocate, nullptr, &out.memory) != VK_SUCCESS) {
                    out.memory = VK_NULL_HANDLE;
                    ipc::Fd still_ours(from.fd);
                    continue;
                }
                if (gpu.BindImageMemory(gpu.device, out.image, out.memory, 0) == VK_SUCCESS) return true;
                return false;  // an image can be bound only once
            }
        }
    }
    return false;
}

}  // namespace

bool import_image(const Gpu& gpu, int fd, uint32_t width, uint32_t height, VkFormat format, SharedImage& out) {
    for (const auto type :
         {VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT}) {
        if (type == VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT && !gpu.dma_buf) continue;
        out = {};
        out.width = width;
        out.height = height;
        if (import_as(gpu, fd, type, format, out)) {
            VkImageViewCreateInfo view{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
            view.image = out.image;
            view.viewType = VK_IMAGE_VIEW_TYPE_2D;
            view.format = view_format(format);
            view.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            if (gpu.CreateImageView(gpu.device, &view, nullptr, &out.view) == VK_SUCCESS) return true;
            out.view = VK_NULL_HANDLE;
        }
        destroy_image(gpu, out);
    }
    return false;
}

void destroy_image(const Gpu& gpu, SharedImage& image) {
    if (image.view) gpu.DestroyImageView(gpu.device, image.view, nullptr);
    if (image.image) gpu.DestroyImage(gpu.device, image.image, nullptr);
    if (image.memory) gpu.FreeMemory(gpu.device, image.memory, nullptr);
    image = {};
}

}  // namespace ocl::driver
