#pragma once

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan_core.h>

#include <functional>
#include <memory>
#include <string>
#include <vector>

#include "ocl/ipc.h"

/** Just enough Vulkan: the library is opened at run time, so that tracking works on a PC without it. */
namespace ocl::driver {

// clang-format off
#define OCL_VK_INSTANCE_FUNCTIONS(F) \
    F(DestroyInstance) F(EnumeratePhysicalDevices) F(GetPhysicalDeviceProperties) \
    F(GetPhysicalDeviceMemoryProperties) F(GetPhysicalDeviceQueueFamilyProperties) \
    F(EnumerateDeviceExtensionProperties) F(CreateDevice) F(GetDeviceProcAddr)
#define OCL_VK_DEVICE_FUNCTIONS(F) \
    F(DestroyDevice) F(GetDeviceQueue) F(DeviceWaitIdle) F(CreateImage) F(DestroyImage) \
    F(GetImageMemoryRequirements2) F(AllocateMemory) F(FreeMemory) F(BindImageMemory) F(BindBufferMemory) \
    F(MapMemory) F(InvalidateMappedMemoryRanges) F(CreateBuffer) F(DestroyBuffer) F(GetBufferMemoryRequirements) \
    F(CreateImageView) F(DestroyImageView) F(CreateSampler) F(DestroySampler) F(CreateShaderModule) \
    F(DestroyShaderModule) F(CreateDescriptorSetLayout) F(DestroyDescriptorSetLayout) F(CreatePipelineLayout) \
    F(DestroyPipelineLayout) F(CreateRenderPass) F(DestroyRenderPass) F(CreateFramebuffer) F(DestroyFramebuffer) \
    F(CreateGraphicsPipelines) F(DestroyPipeline) F(CreateDescriptorPool) F(DestroyDescriptorPool) \
    F(AllocateDescriptorSets) F(UpdateDescriptorSets) F(CreateCommandPool) F(DestroyCommandPool) \
    F(AllocateCommandBuffers) F(BeginCommandBuffer) F(EndCommandBuffer) F(CmdPipelineBarrier) \
    F(CmdBeginRenderPass) F(CmdEndRenderPass) F(CmdSetViewport) F(CmdSetScissor) F(CmdBindPipeline) \
    F(CmdBindDescriptorSets) F(CmdPushConstants) F(CmdDraw) F(CmdCopyImageToBuffer) F(QueueSubmit) F(CreateFence) \
    F(DestroyFence) F(ResetFences) F(WaitForFences)
// clang-format on

/** Only the tests need these, to play SteamVR's part. */
#define OCL_VK_TEST_FUNCTIONS(F) F(CmdCopyBufferToImage) F(GetMemoryFdKHR)

class Vulkan;

/** One GPU opened for use. */
class Gpu {
public:
    ~Gpu();
    Gpu(const Gpu&) = delete;
    Gpu& operator=(const Gpu&) = delete;

    /** Index of a memory type out of `types` with these properties, or -1. */
    int memory_type(uint32_t types, VkMemoryPropertyFlags wanted) const;

    std::string name;
    VkPhysicalDevice physical = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;  // for one thread
    uint32_t family = 0;
    bool dma_buf = false;       // can import dma-bufs, not only its own driver's handles
    bool implicit_sync = true;  // the kernel knows when the writer of a shared image is done
    VkPhysicalDeviceMemoryProperties memory{};
#define F(function) PFN_vk##function function = nullptr;
    OCL_VK_DEVICE_FUNCTIONS(F)
    OCL_VK_TEST_FUNCTIONS(F)
#undef F

private:
    friend class Vulkan;
    Gpu() = default;
};

class Vulkan {
public:
    /** Null, with the reason logged, if this PC has no usable Vulkan. */
    static std::unique_ptr<Vulkan> open();
    ~Vulkan();

    struct Candidate {
        VkPhysicalDevice device;
        std::string name;
        int score;
    };
    /** Best first. `wanted` is a part of a GPU's name and leaves out all others; empty for any. */
    std::vector<Candidate> candidates(const std::string& wanted) const;

    /** Null, with the reason logged, if the GPU lacks something. The Vulkan object must outlive it. */
    std::unique_ptr<Gpu> open_gpu(const Candidate& candidate) const;

private:
    Vulkan() = default;
    VkInstance instance_ = VK_NULL_HANDLE;
#define F(function) PFN_vk##function function = nullptr;
    OCL_VK_INSTANCE_FUNCTIONS(F)
#undef F
};

/** An image that SteamVR's resource manager made, usable on our GPU. */
struct SharedImage {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    uint32_t width = 0, height = 0;
};

inline constexpr VkImageUsageFlags kSharedImageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
                                                       VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
                                                       VK_IMAGE_USAGE_TRANSFER_DST_BIT;

/** The format to read an image in: 8 bit images hold sRGB values, whatever they are called. */
VkFormat view_format(VkFormat format);

/** Does not take `fd`. False if this GPU cannot use the image. */
bool import_image(const Gpu& gpu, int fd, uint32_t width, uint32_t height, VkFormat format, SharedImage& out);
void destroy_image(const Gpu& gpu, SharedImage& image);

}  // namespace ocl::driver
