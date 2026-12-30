#pragma once

#include <openvr_driver.h>

#include <array>
#include <memory>
#include <span>
#include <vector>

#include "vulkan.h"

namespace ocl::driver {

inline constexpr size_t kMaxLayers = 16;

/** One eye of one layer. */
struct LayerEye {
    const SharedImage* image = nullptr;
    vr::VRTextureBounds_t bounds{};
};
using Layer = std::array<LayerEye, 2>;

/** Finite, inside the texture and not empty. Swapped ends are fine and mirror the image. */
bool valid(const vr::VRTextureBounds_t& bounds);

/** What the shaders need to know about one eye of one layer. Same layout as `Push` there. */
struct LayerPush {
    float bounds[4];
    float inner[4];
    float spread[2];
    float opaque;
};
LayerPush layer_push(const LayerEye& eye, uint32_t out_width, uint32_t out_height, bool opaque);

/** Draws layers over each other into one image with both eyes side by side, and brings it to the CPU. One thread. */
class Compositor {
public:
    /** Null, with the reason logged, on failure. The GPU must outlive it. */
    static std::unique_ptr<Compositor> create(const Gpu& gpu);
    ~Compositor();

    enum class Result { Ok, Failed, Stuck };
    /**
     * The first layer covers everything, the others have premultiplied alpha. Writes rows of width * 4 bytes, sRGB,
     * into `pixels`. After Stuck the GPU may still use the images: neither they nor the GPU may be destroyed.
     */
    Result draw(std::span<const Layer> layers, uint32_t width, uint32_t height, std::span<uint8_t> pixels);

private:
    explicit Compositor(const Gpu& gpu) : gpu_(gpu) {}
    bool setup();
    bool make_pipeline(bool blend, VkPipeline& pipeline);
    bool resize(uint32_t width, uint32_t height);
    void free_target();
    void record(std::span<const Layer> layers);

    const Gpu& gpu_;
    bool stuck_ = false;
    VkSampler sampler_ = VK_NULL_HANDLE;
    VkDescriptorSetLayout set_layout_ = VK_NULL_HANDLE;
    VkPipelineLayout layout_ = VK_NULL_HANDLE;
    VkRenderPass pass_ = VK_NULL_HANDLE;
    VkShaderModule vertex_ = VK_NULL_HANDLE, fragment_ = VK_NULL_HANDLE;
    VkPipeline opaque_ = VK_NULL_HANDLE, blended_ = VK_NULL_HANDLE;
    VkDescriptorPool descriptors_ = VK_NULL_HANDLE;
    std::array<VkDescriptorSet, kMaxLayers * 2> sets_{};
    VkCommandPool commands_ = VK_NULL_HANDLE;
    VkCommandBuffer command_ = VK_NULL_HANDLE;
    VkFence fence_ = VK_NULL_HANDLE;

    uint32_t width_ = 0, height_ = 0;
    VkImage target_ = VK_NULL_HANDLE;
    VkDeviceMemory target_memory_ = VK_NULL_HANDLE;
    VkImageView target_view_ = VK_NULL_HANDLE;
    VkFramebuffer framebuffer_ = VK_NULL_HANDLE;
    VkBuffer readback_ = VK_NULL_HANDLE;
    VkDeviceMemory readback_memory_ = VK_NULL_HANDLE;
    const uint8_t* mapped_ = nullptr;
    bool coherent_ = false;
};

}  // namespace ocl::driver
