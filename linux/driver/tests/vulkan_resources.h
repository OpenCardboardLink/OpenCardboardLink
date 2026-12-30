#pragma once

#include <openvr_driver.h>

#include <array>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <mutex>

#include "vulkan.h"

namespace ocl::test {

/** Makes Vulkan images on another device than the driver's and hands them out as opaque descriptors, like SteamVR. */
class FakeResources final : public vr::IVRIPCResourceManagerClient {
public:
    static constexpr uint32_t kRgba = VK_FORMAT_R8G8B8A8_SRGB, kBgraUnmarked = VK_FORMAT_B8G8R8A8_UNORM,
                              kDepth = VK_FORMAT_D32_SFLOAT;

    /** Null if there is no Vulkan device here. */
    static std::unique_ptr<FakeResources> create();
    ~FakeResources();

    /** Fills the image; pixel(x, y) returns the four bytes in memory order. Leaves it like a finished frame. */
    void paint(vr::SharedTextureHandle_t handle,
               const std::function<std::array<uint8_t, 4>(uint32_t, uint32_t)>& pixel);
    /** An image that the driver under test did not ask for. */
    vr::SharedTextureHandle_t make_foreign(uint32_t width, uint32_t height);
    void release_foreign(vr::SharedTextureHandle_t handle) { UnrefResource(handle); }
    /** What Present gets, to know when the pictures are ready. Not used on Linux. */
    vr::SharedTextureHandle_t sync() { return 0; }
    vr::IVRIPCResourceManagerClient* manager() { return this; }
    /** Images still referenced. */
    size_t alive() const;

    bool NewSharedVulkanImage(uint32_t format, uint32_t width, uint32_t height, bool renderable, bool mappable,
                              bool depth, bool compute, bool is_mutable, uint32_t mips, uint32_t layers, uint32_t flags,
                              uint32_t usage, vr::SharedTextureHandle_t* out) override;
    bool NewSharedVulkanBuffer(uint32_t, uint32_t, vr::SharedTextureHandle_t*) override { return false; }
    bool NewSharedVulkanSemaphore(bool, vr::SharedTextureHandle_t*) override { return false; }
    bool RefResource(vr::SharedTextureHandle_t handle, uint64_t* ipc_handle) override;
    bool UnrefResource(vr::SharedTextureHandle_t handle) override;
    bool GetDmabufFormats(uint32_t*, uint32_t*) override { return false; }
    bool GetDmabufModifiers(vr::EVRApplicationType, uint32_t, uint32_t*, uint64_t*) override { return false; }
    bool ImportDmabuf(vr::EVRApplicationType, vr::DmabufAttributes_t*, vr::SharedTextureHandle_t*) override {
        return false;
    }
    bool ReceiveSharedFd(uint64_t ipc_handle, int* fd) override;

private:
    struct Image {
        driver::SharedImage image;
        int references = 1;
    };
    FakeResources() = default;
    void submit(const std::function<void(VkCommandBuffer)>& record);

    std::unique_ptr<driver::Vulkan> vulkan_;
    std::unique_ptr<driver::Gpu> gpu_;
    VkCommandPool pool_ = VK_NULL_HANDLE;
    mutable std::mutex mutex_;
    std::map<vr::SharedTextureHandle_t, Image> images_;
    std::map<uint64_t, vr::SharedTextureHandle_t> ipc_handles_;
    uint64_t next_ = 100;
};

}  // namespace ocl::test
