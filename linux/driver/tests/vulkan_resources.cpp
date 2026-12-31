#include "vulkan_resources.h"

#include <algorithm>
#include <cstdio>
#include <cstdlib>

namespace ocl::test {
namespace {

[[noreturn]] void give_up(const char* why) {
    std::fprintf(stderr, "fake textures: %s\n", why);
    std::exit(1);
}

}  // namespace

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

vr::SharedTextureHandle_t FakeResources::make_foreign(uint32_t width, uint32_t height) {
    vr::SharedTextureHandle_t handle = 0;
    NewSharedVulkanImage(kRgba, width, height, true, false, false, false, true, 1, 1, 0, driver::kSharedImageUsage,
                         &handle);
    return handle;
}

}  // namespace ocl::test
