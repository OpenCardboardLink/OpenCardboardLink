#pragma once

#include <windows.h>

#include <d3d11.h>
#include <dxgi1_6.h>
#include <openvr_driver.h>
#include <wrl/client.h>

#include <array>
#include <condition_variable>
#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>

#include "d3d11_compositor.h"
#include "frame_sink.h"
#include "ocl/math.h"
#include "presents.h"

namespace ocl::driver {

/** What to read a texture as that SteamVR asks for with this number. */
struct D3d11Format {
    DXGI_FORMAT view = DXGI_FORMAT_UNKNOWN;
    bool gamma = false;  // see D3d11Eye
    bool depth = false;  // the application gets it, but nothing here reads it
};
D3d11Format d3d11_format(uint32_t format);

/**
 * Takes the finished frames from SteamVR in place of a display, on Windows. The driver makes the textures that games
 * draw into, on the GPU it names to SteamVR. Drawing happens inside Present, where SteamVR's sync texture says that the
 * frame is done and not yet drawn over. A worker waits for the GPU and copies, with room for one frame, so late frames
 * are dropped.
 */
class DirectMode final : public vr::IVRDriverDirectModeComponent {
public:
    /** The last one is only for Linux. */
    DirectMode(FrameSink& sink, const Vsync& vsync, std::string gpu, uint32_t unsynced_delay_ms);
    ~DirectMode();

    /** The GPU that SteamVR and games must use, for Prop_GraphicsAdapterLuid. 0 if there is none. */
    uint64_t adapter() const { return adapter_; }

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
        ComPtr<ID3D11Texture2D> texture;
        ComPtr<ID3D11ShaderResourceView> view;  // empty for depth
    };
    struct Set {
        uint32_t pid = 0;
        uint32_t last = 0;  // the index given out last
        uint32_t width = 0, height = 0;
        bool gamma = false;
        std::array<Slot, 3> slots;
    };
    struct Submitted {
        std::array<vr::SharedTextureHandle_t, 2> handles;
        std::array<vr::VRTextureBounds_t, 2> bounds;
        vr::HmdMatrix34_t pose;
    };
    struct Frame {
        ComPtr<ID3D11Texture2D> staging;
        uint32_t width = 0, height = 0;
        Quat head;
        uint64_t present_ns = 0;
    };

    bool open(const std::string& wanted);
    // With mutex_ held.
    std::pair<Set*, uint32_t> find(vr::SharedTextureHandle_t handle) const;
    /** Null if there is none. */
    IDXGIKeyedMutex* open_sync(vr::SharedTextureHandle_t handle);
    ComPtr<ID3D11Texture2D> free_staging(uint32_t width, uint32_t height);
    bool draw(std::span<const D3d11Layer> layers, vr::SharedTextureHandle_t sync, Frame& frame);

    void run();
    void process(const Frame& frame);
    void dropped(const char* why);

    FrameSink& sink_;
    uint64_t adapter_ = 0;
    ComPtr<ID3D11Device> device_;
    ComPtr<ID3D11DeviceContext> context_;  // guarded by context_mutex_, which comes after mutex_
    std::mutex context_mutex_;

    std::mutex mutex_;
    std::condition_variable work_;
    std::unique_ptr<D3d11Compositor> compositor_;
    bool disabled_ = false;  // drawing failed for good
    bool stopping_ = false;
    std::vector<std::unique_ptr<Set>> sets_;
    std::vector<Submitted> submitted_;  // since the last Present
    uint32_t created_ = 0;              // sets, for the log
    vr::SharedTextureHandle_t sync_handle_ = 0;
    ComPtr<IDXGIKeyedMutex> sync_;
    bool sync_failed_ = false;
    std::array<ComPtr<ID3D11Texture2D>, 3> staging_;  // one waits, one is read, one is drawn to
    uint32_t staging_width_ = 0, staging_height_ = 0;
    std::optional<Frame> pending_, active_;
    Presents presents_;

    std::thread thread_;
};

}  // namespace ocl::driver
