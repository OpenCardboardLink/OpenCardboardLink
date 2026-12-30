#include "compositor.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#include "layer_frag.h"
#include "layer_vert.h"
#include "ocl/log.h"

namespace ocl::driver {
namespace {

constexpr VkFormat kFormat = VK_FORMAT_R8G8B8A8_SRGB;
constexpr VkImageSubresourceRange kWhole{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
constexpr uint64_t kGpuTimeoutNs = 2'000'000'000;

}  // namespace

bool valid(const vr::VRTextureBounds_t& b) {
    for (const float v : {b.uMin, b.vMin, b.uMax, b.vMax}) {
        if (!(v >= 0 && v <= 1)) return false;  // NaN too
    }
    return b.uMin != b.uMax && b.vMin != b.vMax;
}

LayerPush layer_push(const LayerEye& eye, uint32_t out_width, uint32_t out_height, bool opaque) {
    const auto& b = eye.bounds;
    LayerPush push{{b.uMin, b.vMin, b.uMax, b.vMax}, {}, {}, opaque ? 1.0f : 0.0f};
    const float size[2] = {static_cast<float>(eye.image->width), static_cast<float>(eye.image->height)};
    const float out[2] = {static_cast<float>(out_width), static_cast<float>(out_height)};
    for (int i = 0; i < 2; ++i) {
        const float low = std::min(push.bounds[i], push.bounds[i + 2]),
                    high = std::max(push.bounds[i], push.bounds[i + 2]);
        // Half a texel inside, so that the other eye does not bleed in when both share a texture.
        const float half = std::min(0.5f / size[i], (high - low) / 2);
        push.inner[i] = low + half;
        push.inner[i + 2] = high - half;
        const float texels = (high - low) * size[i] / out[i];  // per pixel
        push.spread[i] = std::max(texels / 2 - 1, 0.0f) / size[i];
    }
    return push;
}

std::unique_ptr<Compositor> Compositor::create(const Gpu& gpu) {
    std::unique_ptr<Compositor> c(new Compositor(gpu));
    if (c->setup()) return c;
    log("No picture: %s cannot do the drawing", gpu.name.c_str());
    return nullptr;
}

bool Compositor::setup() {
    const VkDevice d = gpu_.device;
    VkSamplerCreateInfo sampler{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
    sampler.magFilter = sampler.minFilter = VK_FILTER_LINEAR;
    sampler.addressModeU = sampler.addressModeV = sampler.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
    if (gpu_.CreateSampler(d, &sampler, nullptr, &sampler_) != VK_SUCCESS) return false;

    VkDescriptorSetLayoutBinding binding{};
    binding.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    binding.descriptorCount = 1;
    binding.stageFlags = VK_SHADER_STAGE_FRAGMENT_BIT;
    binding.pImmutableSamplers = &sampler_;
    VkDescriptorSetLayoutCreateInfo set{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    set.bindingCount = 1;
    set.pBindings = &binding;
    if (gpu_.CreateDescriptorSetLayout(d, &set, nullptr, &set_layout_) != VK_SUCCESS) return false;

    const VkPushConstantRange push{VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, sizeof(LayerPush)};
    VkPipelineLayoutCreateInfo layout{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    layout.setLayoutCount = 1;
    layout.pSetLayouts = &set_layout_;
    layout.pushConstantRangeCount = 1;
    layout.pPushConstantRanges = &push;
    if (gpu_.CreatePipelineLayout(d, &layout, nullptr, &layout_) != VK_SUCCESS) return false;

    VkAttachmentDescription color{};
    color.format = kFormat;
    color.samples = VK_SAMPLE_COUNT_1_BIT;
    color.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
    color.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
    color.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
    color.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
    color.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    color.finalLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    const VkAttachmentReference reference{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
    VkSubpassDescription subpass{};
    subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
    subpass.colorAttachmentCount = 1;
    subpass.pColorAttachments = &reference;
    VkSubpassDependency to_copy{};
    to_copy.srcSubpass = 0;
    to_copy.dstSubpass = VK_SUBPASS_EXTERNAL;
    to_copy.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
    to_copy.dstStageMask = VK_PIPELINE_STAGE_TRANSFER_BIT;
    to_copy.srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
    to_copy.dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    VkRenderPassCreateInfo pass{VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
    pass.attachmentCount = 1;
    pass.pAttachments = &color;
    pass.subpassCount = 1;
    pass.pSubpasses = &subpass;
    pass.dependencyCount = 1;
    pass.pDependencies = &to_copy;
    if (gpu_.CreateRenderPass(d, &pass, nullptr, &pass_) != VK_SUCCESS) return false;

    VkShaderModuleCreateInfo module{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
    module.codeSize = sizeof k_layer_vert;
    module.pCode = k_layer_vert;
    if (gpu_.CreateShaderModule(d, &module, nullptr, &vertex_) != VK_SUCCESS) return false;
    module.codeSize = sizeof k_layer_frag;
    module.pCode = k_layer_frag;
    if (gpu_.CreateShaderModule(d, &module, nullptr, &fragment_) != VK_SUCCESS) return false;
    if (!make_pipeline(false, opaque_) || !make_pipeline(true, blended_)) return false;

    const VkDescriptorPoolSize size{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, static_cast<uint32_t>(sets_.size())};
    VkDescriptorPoolCreateInfo pool{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    pool.maxSets = size.descriptorCount;
    pool.poolSizeCount = 1;
    pool.pPoolSizes = &size;
    if (gpu_.CreateDescriptorPool(d, &pool, nullptr, &descriptors_) != VK_SUCCESS) return false;
    std::array<VkDescriptorSetLayout, kMaxLayers * 2> layouts;
    layouts.fill(set_layout_);
    VkDescriptorSetAllocateInfo sets{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    sets.descriptorPool = descriptors_;
    sets.descriptorSetCount = static_cast<uint32_t>(sets_.size());
    sets.pSetLayouts = layouts.data();
    if (gpu_.AllocateDescriptorSets(d, &sets, sets_.data()) != VK_SUCCESS) return false;

    VkCommandPoolCreateInfo commands{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    commands.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    commands.queueFamilyIndex = gpu_.family;
    if (gpu_.CreateCommandPool(d, &commands, nullptr, &commands_) != VK_SUCCESS) return false;
    VkCommandBufferAllocateInfo command{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    command.commandPool = commands_;
    command.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    command.commandBufferCount = 1;
    if (gpu_.AllocateCommandBuffers(d, &command, &command_) != VK_SUCCESS) return false;
    const VkFenceCreateInfo fence{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    return gpu_.CreateFence(d, &fence, nullptr, &fence_) == VK_SUCCESS;
}

bool Compositor::make_pipeline(bool blend, VkPipeline& pipeline) {
    VkPipelineShaderStageCreateInfo stages[2] = {{VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO},
                                                 {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO}};
    stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
    stages[0].module = vertex_;
    stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
    stages[1].module = fragment_;
    stages[0].pName = stages[1].pName = "main";
    const VkPipelineVertexInputStateCreateInfo input{VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO};
    VkPipelineInputAssemblyStateCreateInfo assembly{VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO};
    assembly.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;
    VkPipelineViewportStateCreateInfo viewport{VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO};
    viewport.viewportCount = viewport.scissorCount = 1;
    VkPipelineRasterizationStateCreateInfo raster{VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO};
    raster.polygonMode = VK_POLYGON_MODE_FILL;
    raster.cullMode = VK_CULL_MODE_NONE;
    raster.lineWidth = 1;
    VkPipelineMultisampleStateCreateInfo samples{VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO};
    samples.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;
    VkPipelineColorBlendAttachmentState mix{};
    mix.blendEnable = blend;
    mix.srcColorBlendFactor = mix.srcAlphaBlendFactor = VK_BLEND_FACTOR_ONE;  // premultiplied
    mix.dstColorBlendFactor = mix.dstAlphaBlendFactor = VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
    mix.colorBlendOp = mix.alphaBlendOp = VK_BLEND_OP_ADD;
    mix.colorWriteMask = 0xF;
    VkPipelineColorBlendStateCreateInfo blending{VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO};
    blending.attachmentCount = 1;
    blending.pAttachments = &mix;
    const VkDynamicState states[] = {VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR};
    VkPipelineDynamicStateCreateInfo dynamic{VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO};
    dynamic.dynamicStateCount = 2;
    dynamic.pDynamicStates = states;
    VkGraphicsPipelineCreateInfo info{VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO};
    info.stageCount = 2;
    info.pStages = stages;
    info.pVertexInputState = &input;
    info.pInputAssemblyState = &assembly;
    info.pViewportState = &viewport;
    info.pRasterizationState = &raster;
    info.pMultisampleState = &samples;
    info.pColorBlendState = &blending;
    info.pDynamicState = &dynamic;
    info.layout = layout_;
    info.renderPass = pass_;
    return gpu_.CreateGraphicsPipelines(gpu_.device, VK_NULL_HANDLE, 1, &info, nullptr, &pipeline) == VK_SUCCESS;
}

Compositor::~Compositor() {
    if (stuck_) return;
    const VkDevice d = gpu_.device;
    free_target();
    if (fence_) gpu_.DestroyFence(d, fence_, nullptr);
    if (commands_) gpu_.DestroyCommandPool(d, commands_, nullptr);
    if (descriptors_) gpu_.DestroyDescriptorPool(d, descriptors_, nullptr);
    if (opaque_) gpu_.DestroyPipeline(d, opaque_, nullptr);
    if (blended_) gpu_.DestroyPipeline(d, blended_, nullptr);
    if (vertex_) gpu_.DestroyShaderModule(d, vertex_, nullptr);
    if (fragment_) gpu_.DestroyShaderModule(d, fragment_, nullptr);
    if (pass_) gpu_.DestroyRenderPass(d, pass_, nullptr);
    if (layout_) gpu_.DestroyPipelineLayout(d, layout_, nullptr);
    if (set_layout_) gpu_.DestroyDescriptorSetLayout(d, set_layout_, nullptr);
    if (sampler_) gpu_.DestroySampler(d, sampler_, nullptr);
}

void Compositor::free_target() {
    const VkDevice d = gpu_.device;
    if (framebuffer_) gpu_.DestroyFramebuffer(d, framebuffer_, nullptr);
    if (target_view_) gpu_.DestroyImageView(d, target_view_, nullptr);
    if (target_) gpu_.DestroyImage(d, target_, nullptr);
    if (target_memory_) gpu_.FreeMemory(d, target_memory_, nullptr);
    if (readback_) gpu_.DestroyBuffer(d, readback_, nullptr);
    if (readback_memory_) gpu_.FreeMemory(d, readback_memory_, nullptr);  // unmaps it
    framebuffer_ = VK_NULL_HANDLE;
    target_view_ = VK_NULL_HANDLE;
    target_ = VK_NULL_HANDLE;
    target_memory_ = readback_memory_ = VK_NULL_HANDLE;
    readback_ = VK_NULL_HANDLE;
    mapped_ = nullptr;
    width_ = height_ = 0;
}

bool Compositor::resize(uint32_t width, uint32_t height) {
    if (width == width_ && height == height_) return true;
    free_target();
    const VkDevice d = gpu_.device;

    VkImageCreateInfo image{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    image.imageType = VK_IMAGE_TYPE_2D;
    image.format = kFormat;
    image.extent = {width, height, 1};
    image.mipLevels = image.arrayLayers = 1;
    image.samples = VK_SAMPLE_COUNT_1_BIT;
    image.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
    if (gpu_.CreateImage(d, &image, nullptr, &target_) != VK_SUCCESS) return false;
    VkImageMemoryRequirementsInfo2 which{VK_STRUCTURE_TYPE_IMAGE_MEMORY_REQUIREMENTS_INFO_2};
    which.image = target_;
    VkMemoryRequirements2 needs{VK_STRUCTURE_TYPE_MEMORY_REQUIREMENTS_2};
    gpu_.GetImageMemoryRequirements2(d, &which, &needs);
    int type = gpu_.memory_type(needs.memoryRequirements.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    if (type < 0) type = gpu_.memory_type(needs.memoryRequirements.memoryTypeBits, 0);
    if (type < 0) return false;
    VkMemoryAllocateInfo allocate{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    allocate.allocationSize = needs.memoryRequirements.size;
    allocate.memoryTypeIndex = static_cast<uint32_t>(type);
    if (gpu_.AllocateMemory(d, &allocate, nullptr, &target_memory_) != VK_SUCCESS) return false;
    if (gpu_.BindImageMemory(d, target_, target_memory_, 0) != VK_SUCCESS) return false;
    VkImageViewCreateInfo view{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    view.image = target_;
    view.viewType = VK_IMAGE_VIEW_TYPE_2D;
    view.format = kFormat;
    view.subresourceRange = kWhole;
    if (gpu_.CreateImageView(d, &view, nullptr, &target_view_) != VK_SUCCESS) return false;
    VkFramebufferCreateInfo frame{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
    frame.renderPass = pass_;
    frame.attachmentCount = 1;
    frame.pAttachments = &target_view_;
    frame.width = width;
    frame.height = height;
    frame.layers = 1;
    if (gpu_.CreateFramebuffer(d, &frame, nullptr, &framebuffer_) != VK_SUCCESS) return false;

    VkBufferCreateInfo buffer{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    buffer.size = VkDeviceSize{width} * height * 4;
    buffer.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    if (gpu_.CreateBuffer(d, &buffer, nullptr, &readback_) != VK_SUCCESS) return false;
    VkMemoryRequirements requirements;
    gpu_.GetBufferMemoryRequirements(d, readback_, &requirements);
    // The CPU reads uncached memory many times slower.
    constexpr VkMemoryPropertyFlags kVisible = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
    constexpr VkMemoryPropertyFlags kCached = VK_MEMORY_PROPERTY_HOST_CACHED_BIT;
    constexpr VkMemoryPropertyFlags kCoherent = VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    type = -1;
    for (const auto wanted : {kVisible | kCached | kCoherent, kVisible | kCached, kVisible | kCoherent}) {
        if (type < 0) type = gpu_.memory_type(requirements.memoryTypeBits, wanted);
    }
    if (type < 0) return false;
    coherent_ = gpu_.memory.memoryTypes[type].propertyFlags & kCoherent;
    allocate.allocationSize = requirements.size;
    allocate.memoryTypeIndex = static_cast<uint32_t>(type);
    if (gpu_.AllocateMemory(d, &allocate, nullptr, &readback_memory_) != VK_SUCCESS) return false;
    if (gpu_.BindBufferMemory(d, readback_, readback_memory_, 0) != VK_SUCCESS) return false;
    void* mapped = nullptr;
    if (gpu_.MapMemory(d, readback_memory_, 0, VK_WHOLE_SIZE, 0, &mapped) != VK_SUCCESS) return false;
    mapped_ = static_cast<const uint8_t*>(mapped);
    width_ = width;
    height_ = height;
    return true;
}

void Compositor::record(std::span<const Layer> layers) {
    // SteamVR's images belong to another device, so they are taken over before reading and given back after.
    std::array<VkImageMemoryBarrier, kMaxLayers * 2> take;
    uint32_t images = 0;
    for (const Layer& layer : layers) {
        for (const LayerEye& eye : layer) {
            const VkImage image = eye.image->image;
            if (std::any_of(take.begin(), take.begin() + images, [&](const auto& b) { return b.image == image; }))
                continue;
            VkImageMemoryBarrier& b = take[images++];
            b = {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
            b.dstAccessMask = VK_ACCESS_SHADER_READ_BIT;
            b.oldLayout = VK_IMAGE_LAYOUT_GENERAL;
            b.newLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
            b.srcQueueFamilyIndex = VK_QUEUE_FAMILY_EXTERNAL;
            b.dstQueueFamilyIndex = gpu_.family;
            b.image = image;
            b.subresourceRange = kWhole;
        }
    }
    gpu_.CmdPipelineBarrier(command_, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, 0, 0,
                            nullptr, 0, nullptr, images, take.data());

    const VkClearValue black{{{0, 0, 0, 1}}};
    VkRenderPassBeginInfo begin{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    begin.renderPass = pass_;
    begin.framebuffer = framebuffer_;
    begin.renderArea = {{0, 0}, {width_, height_}};
    begin.clearValueCount = 1;
    begin.pClearValues = &black;
    gpu_.CmdBeginRenderPass(command_, &begin, VK_SUBPASS_CONTENTS_INLINE);
    const uint32_t eye_width = width_ / 2;
    for (size_t i = 0; i < layers.size(); ++i) {
        gpu_.CmdBindPipeline(command_, VK_PIPELINE_BIND_POINT_GRAPHICS, i == 0 ? opaque_ : blended_);
        for (uint32_t eye = 0; eye < 2; ++eye) {
            const LayerEye& source = layers[i][eye];
            const VkDescriptorSet set = sets_[i * 2 + eye];
            const VkDescriptorImageInfo image{VK_NULL_HANDLE, source.image->view,
                                              VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
            VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
            write.dstSet = set;
            write.descriptorCount = 1;
            write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
            write.pImageInfo = &image;
            gpu_.UpdateDescriptorSets(gpu_.device, 1, &write, 0, nullptr);

            const VkRect2D area{{static_cast<int32_t>(eye * eye_width), 0}, {eye_width, height_}};
            const VkViewport viewport{static_cast<float>(area.offset.x), 0, static_cast<float>(eye_width),
                                      static_cast<float>(height_),       0, 1};
            const LayerPush push = layer_push(source, eye_width, height_, i == 0);
            gpu_.CmdSetViewport(command_, 0, 1, &viewport);
            gpu_.CmdSetScissor(command_, 0, 1, &area);
            gpu_.CmdBindDescriptorSets(command_, VK_PIPELINE_BIND_POINT_GRAPHICS, layout_, 0, 1, &set, 0, nullptr);
            gpu_.CmdPushConstants(command_, layout_, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0,
                                  sizeof push, &push);
            gpu_.CmdDraw(command_, 3, 1, 0, 0);
        }
    }
    gpu_.CmdEndRenderPass(command_);

    VkBufferImageCopy copy{};
    copy.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.imageExtent = {width_, height_, 1};
    gpu_.CmdCopyImageToBuffer(command_, target_, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback_, 1, &copy);
    VkMemoryBarrier to_cpu{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    to_cpu.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    to_cpu.dstAccessMask = VK_ACCESS_HOST_READ_BIT;
    gpu_.CmdPipelineBarrier(command_, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, 1, &to_cpu, 0,
                            nullptr, 0, nullptr);

    for (uint32_t i = 0; i < images; ++i) {
        VkImageMemoryBarrier& b = take[i];
        b.srcAccessMask = VK_ACCESS_SHADER_READ_BIT;
        b.dstAccessMask = 0;
        std::swap(b.oldLayout, b.newLayout);
        std::swap(b.srcQueueFamilyIndex, b.dstQueueFamilyIndex);
    }
    gpu_.CmdPipelineBarrier(command_, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0,
                            nullptr, 0, nullptr, images, take.data());
}

Compositor::Result Compositor::draw(std::span<const Layer> layers, uint32_t width, uint32_t height,
                                    std::span<uint8_t> pixels) {
    if (stuck_) return Result::Stuck;
    const size_t bytes = size_t{width} * height * 4;
    if (layers.empty() || pixels.size() < bytes) return Result::Failed;
    layers = layers.first(std::min(layers.size(), kMaxLayers));
    if (!resize(width, height)) {
        free_target();
        return Result::Failed;
    }
    VkCommandBufferBeginInfo begin{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    begin.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    if (gpu_.BeginCommandBuffer(command_, &begin) != VK_SUCCESS) return Result::Failed;
    record(layers);
    if (gpu_.EndCommandBuffer(command_) != VK_SUCCESS) return Result::Failed;
    VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    submit.commandBufferCount = 1;
    submit.pCommandBuffers = &command_;
    if (gpu_.QueueSubmit(gpu_.queue, 1, &submit, fence_) != VK_SUCCESS) return Result::Failed;
    if (gpu_.WaitForFences(gpu_.device, 1, &fence_, VK_TRUE, kGpuTimeoutNs) != VK_SUCCESS) {
        stuck_ = true;
        return Result::Stuck;
    }
    gpu_.ResetFences(gpu_.device, 1, &fence_);
    if (!coherent_) {
        VkMappedMemoryRange range{VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE};
        range.memory = readback_memory_;
        range.size = VK_WHOLE_SIZE;
        gpu_.InvalidateMappedMemoryRanges(gpu_.device, 1, &range);
    }
    std::memcpy(pixels.data(), mapped_, bytes);
    return Result::Ok;
}

}  // namespace ocl::driver
