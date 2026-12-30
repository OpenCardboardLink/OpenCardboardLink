#pragma once

#include <windows.h>

#include <d3d11.h>
#include <openvr_driver.h>
#include <wrl/client.h>

#include <array>
#include <cstdint>
#include <functional>
#include <map>
#include <memory>

namespace ocl::test {

/** The applications' and the compositor's side of the driver's textures, on a Direct3D device of its own. */
class FakeResources {
public:
    static constexpr uint32_t kRgba = DXGI_FORMAT_R8G8B8A8_UNORM_SRGB, kBgraUnmarked = DXGI_FORMAT_B8G8R8A8_UNORM,
                              kDepth = DXGI_FORMAT_D32_FLOAT;

    /** Null if there is no GPU here, or it cannot share textures. */
    static std::unique_ptr<FakeResources> create();

    /** Fills the texture; pixel(x, y) returns the four bytes in memory order. */
    void paint(vr::SharedTextureHandle_t handle,
               const std::function<std::array<uint8_t, 4>(uint32_t, uint32_t)>& pixel);
    /** A texture that the driver under test did not make. */
    vr::SharedTextureHandle_t make_foreign(uint32_t width, uint32_t height);
    void release_foreign(vr::SharedTextureHandle_t handle) { own_.erase(handle); }
    /** What SteamVR locks while it draws. Free all the time here. */
    vr::SharedTextureHandle_t sync() const { return sync_; }
    vr::IVRIPCResourceManagerClient* manager() { return nullptr; }
    /** Direct3D counts by itself who uses a texture, so there is nothing to forget. */
    size_t alive() const { return 0; }

private:
    using Texture = Microsoft::WRL::ComPtr<ID3D11Texture2D>;
    vr::SharedTextureHandle_t make(uint32_t width, uint32_t height, UINT flags);

    Microsoft::WRL::ComPtr<ID3D11Device> device_;
    Microsoft::WRL::ComPtr<ID3D11DeviceContext> context_;
    std::map<vr::SharedTextureHandle_t, Texture> own_;
    vr::SharedTextureHandle_t sync_ = 0;
};

}  // namespace ocl::test
