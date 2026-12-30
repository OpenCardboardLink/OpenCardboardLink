#pragma once

#include <openvr_driver.h>

#include <array>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>

#include "compositor.h"
#include "frame_sink.h"
#include "ocl/math.h"
#include "vsync.h"
#include "vulkan.h"

namespace ocl::driver {

/** The Vulkan format SteamVR means. Its header speaks of DXGI formats, but on Linux it has been seen sending Vulkan's.
 */
VkFormat swap_format(uint32_t format);

/**
 * Takes the finished frames from SteamVR in place of a display. SteamVR's calls come from its threads and return
 * quickly; waiting for the GPU, drawing and copying happen on a worker with room for one frame, so late frames are
 * dropped.
 */
class DirectMode final : public vr::IVRDriverDirectModeComponent {
public:
    DirectMode(FrameSink& sink, const Vsync& vsync, std::string gpu, uint32_t unsynced_delay_ms);
    ~DirectMode();

    void CreateSwapTextureSet(uint32_t pid, const SwapTextureSetDesc_t* desc, SwapTextureSet_t* out) override;
    void DestroySwapTextureSet(vr::SharedTextureHandle_t handle) override;
    void DestroyAllSwapTextureSets(uint32_t pid) override;
    void GetNextSwapTextureSetIndex(vr::SharedTextureHandle_t handles[2], uint32_t (*indices)[2]) override;
    void SubmitLayer(const SubmitLayerPerEye_t (&eyes)[2]) override;
    void Present(vr::SharedTextureHandle_t sync) override;
    void PostPresent(const Throttling_t* throttling) override;
    void GetFrameTiming(vr::DriverDirectMode_FrameTiming* timing) override;

private:
    struct Slot {
        vr::SharedTextureHandle_t handle = 0;
        SharedImage image;  // empty if we never read it or cannot
        bool referenced = false;
        ipc::Fd fence;  // the dma-buf, to wait for its writer; empty if the kernel does not know that
    };
    struct Set {
        uint32_t pid = 0;
        uint32_t last = 0;  // the index given out last
        std::array<Slot, 3> slots;
    };
    struct Eye {
        const Set* set = nullptr;
        uint32_t slot = 0;
        vr::VRTextureBounds_t bounds{};
    };
    struct Frame {
        std::vector<std::array<Eye, 2>> layers;
        Quat head;
        uint64_t present_ns = 0;
        std::vector<ipc::Fd> work;  // what to wait for before reading the textures
        std::vector<int> dma_bufs;  // the same where the kernel cannot tell it; they belong to the slots
        bool unsynced = false;      // some texture has neither
        bool uses(const Set* set) const;
        bool uses(const Set* set, uint32_t slot) const;
    };
    /** What happened to the pictures lately, for the log. */
    struct Flow {
        uint64_t start_ns = 0, slowest_wait_ns = 0;
        uint32_t presents = 0, empty = 0, fresh = 0, sent = 0, dropped = 0;
        const char* why = nullptr;  // the last drop
    };
    using Sets = std::vector<std::unique_ptr<Set>>;

    // All of these with mutex_ held.
    Eye find(vr::SharedTextureHandle_t handle) const;
    bool import(int fd, const SwapTextureSetDesc_t& desc, VkFormat format, SharedImage& out);
    void release(Set& set);
    void destroy(std::unique_lock<std::mutex>& lock, Sets::iterator set);
    /** Ends a window of time, and logs when the pictures stop, start again or become few. */
    void report_flow();

    void run();
    void process(const Frame& frame, const Gpu& gpu);
    bool wait_until_written(const Frame& frame) const;
    void dropped(const char* why);
    /** Says once for each texture why it cannot be shown. Otherwise the last picture just stays, as if the game hung. */
    void explain(vr::SharedTextureHandle_t handle, const Eye& eye);

    FrameSink& sink_;
    const Vsync& vsync_;
    const std::string gpu_name_;
    const uint64_t unsynced_delay_ns_;

    std::mutex mutex_;
    std::condition_variable work_, idle_;
    std::unique_ptr<Vulkan> vulkan_;
    std::unique_ptr<Gpu> gpu_;  // chosen with the first texture, then fixed
    bool vulkan_failed_ = false, import_failed_ = false, no_manager_logged_ = false;
    bool disabled_ = false;  // drawing failed for good
    bool stuck_ = false;     // the GPU still holds our objects and never answered
    bool stopping_ = false;
    Sets sets_;
    struct Submitted {
        std::array<vr::SharedTextureHandle_t, 2> handles;
        std::array<vr::VRTextureBounds_t, 2> bounds;
        vr::HmdMatrix34_t pose;
    };
    std::vector<Submitted> submitted_;  // since the last Present
    std::vector<vr::SharedTextureHandle_t> explained_;
    uint32_t created_ = 0;  // sets, for the log
    std::optional<Frame> pending_, active_;
    Flow flow_;
    const char* flow_state_ = nullptr;
    uint32_t flows_logged_ = 0;
    vr::SharedTextureHandle_t last_shown_ = 0;
    uint64_t last_present_vsync_ = 0;
    uint32_t missed_vsyncs_ = 0;

    uint64_t last_post_present_ns_ = 0;  // only SteamVR's present thread

    // Only the worker.
    std::unique_ptr<Compositor> compositor_;
    uint64_t sent_ = 0, dropped_ = 0;

    std::thread thread_;
};

}  // namespace ocl::driver
