#pragma once

#include <windows.h>

#include <d3d11.h>
#include <openvr_driver.h>
#include <wrl/client.h>

#include <array>
#include <cstdint>
#include <memory>
#include <span>

#include "layer.h"

namespace ocl::driver {

using Microsoft::WRL::ComPtr;

/** One eye of one layer. */
struct D3d11Eye {
    ID3D11ShaderResourceView* view = nullptr;
    uint32_t width = 0, height = 0;  // of the whole texture
    bool gamma = false;              // sampling gives sRGB values that nobody has made linear
    vr::VRTextureBounds_t bounds{};
};
using D3d11Layer = std::array<D3d11Eye, 2>;

/** Draws layers over each other into one image with both eyes side by side. One thread at a time. */
class D3d11Compositor {
public:
    /** Null, with the reason logged, on failure. */
    static std::unique_ptr<D3d11Compositor> create(ID3D11Device* device, ID3D11DeviceContext* context);

    /** What draw() copies its picture to, for the CPU to read. */
    ComPtr<ID3D11Texture2D> make_staging(uint32_t width, uint32_t height) const;

    /** The first layer covers everything, the others have premultiplied alpha. `staging` gets R8G8B8A8, sRGB. */
    bool draw(std::span<const D3d11Layer> layers, uint32_t width, uint32_t height, ID3D11Texture2D* staging);

private:
    D3d11Compositor(ID3D11Device* device, ID3D11DeviceContext* context) : device_(device), context_(context) {}
    bool setup();
    bool resize(uint32_t width, uint32_t height);

    ComPtr<ID3D11Device> device_;
    ComPtr<ID3D11DeviceContext> context_;
    ComPtr<ID3D11VertexShader> vertex_;
    ComPtr<ID3D11PixelShader> pixel_;
    ComPtr<ID3D11SamplerState> sampler_;
    ComPtr<ID3D11BlendState> blend_;
    ComPtr<ID3D11RasterizerState> raster_;
    ComPtr<ID3D11Buffer> push_;
    ComPtr<ID3D11Texture2D> target_;
    ComPtr<ID3D11RenderTargetView> target_view_;
    uint32_t width_ = 0, height_ = 0;
};

}  // namespace ocl::driver
