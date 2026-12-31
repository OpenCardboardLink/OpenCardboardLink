#include "d3d11_compositor.h"

#include <d3dcompiler.h>

#include <cstring>

#include "ocl/log.h"

namespace ocl::driver {
namespace {

constexpr DXGI_FORMAT kFormat = DXGI_FORMAT_R8G8B8A8_UNORM_SRGB;

/** The same as linux/driver/src/shaders/layer.vert and layer.frag. */
constexpr char kShaders[] = R"(
cbuffer Push : register(b0) {
    float4 bounds;  // u, v at the left top and right bottom corner; swapped to mirror
    float4 inner;   // least and greatest u, v that filtering may touch
    float2 spread;  // distance of the samples from the center
    float opaque;
    float gamma;    // the texture holds sRGB values, and its format does not say so
};
Texture2D image : register(t0);
SamplerState smooth : register(s0);

struct Corner {
    float4 position : SV_Position;
    float2 uv : TEXCOORD0;
};

// One triangle that covers the viewport.
Corner vertex(uint id : SV_VertexID) {
    float2 corner = float2((id << 1) & 2, id & 2);
    Corner c;
    c.uv = bounds.xy + (bounds.zw - bounds.xy) * corner;
    c.position = float4(corner.x * 2.0 - 1.0, 1.0 - corner.y * 2.0, 0.0, 1.0);
    return c;
}

float4 at(float2 uv, float2 offset) {
    float4 c = image.SampleLevel(smooth, clamp(uv + offset * spread, inner.xy, inner.zw), 0.0);
    if (gamma != 0.0) {
        float3 dark = c.rgb / 12.92;
        float3 bright = pow(max((c.rgb + 0.055) / 1.055, 0.0), 2.4);
        c.rgb = lerp(bright, dark, step(c.rgb, 0.04045));
    }
    return c;
}

float4 pixel(Corner c) : SV_Target {
    // Games often render larger than the phone's eye. One bilinear sample skips texels beyond a factor of two.
    float4 color;
    if (spread.x == 0.0 && spread.y == 0.0) {
        color = at(c.uv, float2(0.0, 0.0));
    } else {
        color = 0.25 * (at(c.uv, float2(-1.0, -1.0)) + at(c.uv, float2(1.0, -1.0)) + at(c.uv, float2(-1.0, 1.0)) +
                        at(c.uv, float2(1.0, 1.0)));
    }
    if (opaque != 0.0) color.a = 1.0;
    return color;
}
)";

struct Push {
    LayerPush layer;
    float gamma;
};
static_assert(sizeof(Push) == 48);

ComPtr<ID3DBlob> compile(const char* entry, const char* target) {
    ComPtr<ID3DBlob> code, errors;
    const HRESULT result = D3DCompile(kShaders, sizeof kShaders - 1, nullptr, nullptr, nullptr, entry, target,
                                      D3DCOMPILE_OPTIMIZATION_LEVEL3, 0, &code, &errors);
    if (SUCCEEDED(result)) return code;
    log("No picture: a shader does not compile (0x%08lx): %.*s", static_cast<unsigned long>(result),
        errors ? static_cast<int>(errors->GetBufferSize()) : 0,
        errors ? static_cast<const char*>(errors->GetBufferPointer()) : "");
    return nullptr;
}

}  // namespace

std::unique_ptr<D3d11Compositor> D3d11Compositor::create(ID3D11Device* device, ID3D11DeviceContext* context) {
    std::unique_ptr<D3d11Compositor> c(new D3d11Compositor(device, context));
    if (c->setup()) return c;
    log("No picture: this GPU cannot do the drawing");
    return nullptr;
}

bool D3d11Compositor::setup() {
    const auto vertex = compile("vertex", "vs_4_0"), pixel = compile("pixel", "ps_4_0");
    if (!vertex || !pixel) return false;
    if (FAILED(device_->CreateVertexShader(vertex->GetBufferPointer(), vertex->GetBufferSize(), nullptr, &vertex_)) ||
        FAILED(device_->CreatePixelShader(pixel->GetBufferPointer(), pixel->GetBufferSize(), nullptr, &pixel_))) {
        return false;
    }
    D3D11_SAMPLER_DESC sampler{};
    sampler.Filter = D3D11_FILTER_MIN_MAG_LINEAR_MIP_POINT;
    sampler.AddressU = sampler.AddressV = sampler.AddressW = D3D11_TEXTURE_ADDRESS_CLAMP;
    sampler.MaxAnisotropy = 1;
    sampler.ComparisonFunc = D3D11_COMPARISON_NEVER;
    sampler.MaxLOD = D3D11_FLOAT32_MAX;
    D3D11_BLEND_DESC blend{};
    auto& mix = blend.RenderTarget[0];
    mix.BlendEnable = TRUE;
    mix.SrcBlend = mix.SrcBlendAlpha = D3D11_BLEND_ONE;  // premultiplied
    mix.DestBlend = mix.DestBlendAlpha = D3D11_BLEND_INV_SRC_ALPHA;
    mix.BlendOp = mix.BlendOpAlpha = D3D11_BLEND_OP_ADD;
    mix.RenderTargetWriteMask = D3D11_COLOR_WRITE_ENABLE_ALL;
    D3D11_RASTERIZER_DESC raster{};
    raster.FillMode = D3D11_FILL_SOLID;
    raster.CullMode = D3D11_CULL_NONE;
    raster.DepthClipEnable = TRUE;
    D3D11_BUFFER_DESC push{};
    push.ByteWidth = sizeof(Push);
    push.Usage = D3D11_USAGE_DYNAMIC;
    push.BindFlags = D3D11_BIND_CONSTANT_BUFFER;
    push.CPUAccessFlags = D3D11_CPU_ACCESS_WRITE;
    return SUCCEEDED(device_->CreateSamplerState(&sampler, &sampler_)) &&
           SUCCEEDED(device_->CreateBlendState(&blend, &blend_)) &&
           SUCCEEDED(device_->CreateRasterizerState(&raster, &raster_)) &&
           SUCCEEDED(device_->CreateBuffer(&push, nullptr, &push_));
}

ComPtr<ID3D11Texture2D> D3d11Compositor::make_staging(uint32_t width, uint32_t height) const {
    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = width;
    desc.Height = height;
    desc.MipLevels = desc.ArraySize = desc.SampleDesc.Count = 1;
    desc.Format = kFormat;
    desc.Usage = D3D11_USAGE_STAGING;
    desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ;
    ComPtr<ID3D11Texture2D> staging;
    if (FAILED(device_->CreateTexture2D(&desc, nullptr, &staging))) return nullptr;
    return staging;
}

bool D3d11Compositor::resize(uint32_t width, uint32_t height) {
    if (target_view_ && width == width_ && height == height_) return true;
    target_view_.Reset();
    target_.Reset();
    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = width;
    desc.Height = height;
    desc.MipLevels = desc.ArraySize = desc.SampleDesc.Count = 1;
    desc.Format = kFormat;
    desc.Usage = D3D11_USAGE_DEFAULT;
    desc.BindFlags = D3D11_BIND_RENDER_TARGET;
    if (FAILED(device_->CreateTexture2D(&desc, nullptr, &target_)) ||
        FAILED(device_->CreateRenderTargetView(target_.Get(), nullptr, &target_view_))) {
        return false;
    }
    width_ = width;
    height_ = height;
    return true;
}

bool D3d11Compositor::draw(std::span<const D3d11Layer> layers, uint32_t width, uint32_t height,
                           ID3D11Texture2D* staging) {
    if (layers.empty() || !staging || !resize(width, height)) return false;
    ID3D11DeviceContext* const c = context_.Get();
    constexpr float kBlack[4] = {0, 0, 0, 1};
    c->ClearRenderTargetView(target_view_.Get(), kBlack);
    c->OMSetRenderTargets(1, target_view_.GetAddressOf(), nullptr);
    c->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLELIST);
    c->IASetInputLayout(nullptr);
    c->VSSetShader(vertex_.Get(), nullptr, 0);
    c->PSSetShader(pixel_.Get(), nullptr, 0);
    c->PSSetSamplers(0, 1, sampler_.GetAddressOf());
    c->VSSetConstantBuffers(0, 1, push_.GetAddressOf());
    c->PSSetConstantBuffers(0, 1, push_.GetAddressOf());
    c->RSSetState(raster_.Get());
    const uint32_t eye_width = width / 2;
    bool good = true;
    for (size_t i = 0; i < layers.size() && i < kMaxLayers; ++i) {
        c->OMSetBlendState(i == 0 ? nullptr : blend_.Get(), nullptr, 0xFFFFFFFF);
        for (uint32_t eye = 0; eye < 2; ++eye) {
            const D3d11Eye& source = layers[i][eye];
            const Push push{layer_push(source.bounds, source.width, source.height, eye_width, height, i == 0),
                            source.gamma ? 1.0f : 0.0f};
            D3D11_MAPPED_SUBRESOURCE mapped{};
            if (FAILED(c->Map(push_.Get(), 0, D3D11_MAP_WRITE_DISCARD, 0, &mapped))) {
                good = false;
                break;
            }
            std::memcpy(mapped.pData, &push, sizeof push);
            c->Unmap(push_.Get(), 0);
            const D3D11_VIEWPORT viewport{static_cast<float>(eye * eye_width), 0, static_cast<float>(eye_width),
                                          static_cast<float>(height), 0, 1};
            c->RSSetViewports(1, &viewport);
            c->PSSetShaderResources(0, 1, &source.view);
            c->Draw(3, 0);
        }
    }
    // Applications draw into these textures next, and must not find them in use.
    ID3D11ShaderResourceView* const none = nullptr;
    c->PSSetShaderResources(0, 1, &none);
    c->OMSetRenderTargets(0, nullptr, nullptr);
    if (good) c->CopyResource(staging, target_.Get());
    c->Flush();
    return good;
}

}  // namespace ocl::driver
