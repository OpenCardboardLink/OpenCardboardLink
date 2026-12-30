#include "d3d11_resources.h"

#include <dxgi1_6.h>

#include <cstdio>
#include <cstdlib>
#include <thread>
#include <vector>

using Microsoft::WRL::ComPtr;

namespace ocl::test {
namespace {

[[noreturn]] void give_up(const char* why, HRESULT result) {
    std::fprintf(stderr, "fake textures: %s (0x%08lx)\n", why, static_cast<unsigned long>(result));
    std::exit(1);
}

HANDLE to_handle(vr::SharedTextureHandle_t handle) { return reinterpret_cast<HANDLE>(static_cast<uintptr_t>(handle)); }

}  // namespace

std::unique_ptr<FakeResources> FakeResources::create() {
    // The same choice as the driver's: the fastest, or else a software one.
    ComPtr<IDXGIFactory6> factory;
    ComPtr<IDXGIAdapter1> adapter, best;
    if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) return nullptr;
    for (UINT i = 0; SUCCEEDED(factory->EnumAdapterByGpuPreference(i, DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE,
                                                                   IID_PPV_ARGS(&adapter)));
         ++i) {
        DXGI_ADAPTER_DESC1 desc{};
        adapter->GetDesc1(&desc);
        const bool software = desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE;
        if (!best || !software) best = adapter;
        if (!software) break;
    }
    std::unique_ptr<FakeResources> r(new FakeResources);
    if (!best || FAILED(D3D11CreateDevice(best.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr, 0, nullptr, 0,
                                          D3D11_SDK_VERSION, &r->device_, nullptr, &r->context_))) {
        return nullptr;
    }
    r->sync_ = r->make(1, 1, D3D11_RESOURCE_MISC_SHARED_KEYEDMUTEX);
    return r->sync_ ? std::move(r) : nullptr;
}

vr::SharedTextureHandle_t FakeResources::make(uint32_t width, uint32_t height, UINT flags) {
    D3D11_TEXTURE2D_DESC desc{};
    desc.Width = width;
    desc.Height = height;
    desc.MipLevels = desc.ArraySize = desc.SampleDesc.Count = 1;
    desc.Format = static_cast<DXGI_FORMAT>(kRgba);
    desc.BindFlags = D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;
    desc.MiscFlags = flags;
    Texture texture;
    ComPtr<IDXGIResource> shared;
    HANDLE handle = nullptr;
    if (FAILED(device_->CreateTexture2D(&desc, nullptr, &texture)) || FAILED(texture.As(&shared)) ||
        FAILED(shared->GetSharedHandle(&handle)) || !handle) {
        return 0;
    }
    const auto id = static_cast<vr::SharedTextureHandle_t>(reinterpret_cast<uintptr_t>(handle));
    own_[id] = texture;
    return id;
}

vr::SharedTextureHandle_t FakeResources::make_foreign(uint32_t width, uint32_t height) {
    return make(width, height, D3D11_RESOURCE_MISC_SHARED);
}

void FakeResources::paint(vr::SharedTextureHandle_t handle,
                          const std::function<std::array<uint8_t, 4>(uint32_t, uint32_t)>& pixel) {
    Texture texture;
    HRESULT result = device_->OpenSharedResource(to_handle(handle), IID_PPV_ARGS(&texture));
    if (FAILED(result)) give_up("cannot open the driver's texture", result);
    D3D11_TEXTURE2D_DESC desc;
    texture->GetDesc(&desc);
    std::vector<uint8_t> bytes;
    bytes.reserve(size_t{desc.Width} * desc.Height * 4);
    for (uint32_t y = 0; y < desc.Height; ++y) {
        for (uint32_t x = 0; x < desc.Width; ++x) {
            const auto p = pixel(x, y);
            bytes.insert(bytes.end(), p.begin(), p.end());
        }
    }
    context_->UpdateSubresource(texture.Get(), 0, nullptr, bytes.data(), desc.Width * 4, 0);
    const D3D11_QUERY_DESC event{D3D11_QUERY_EVENT, 0};
    ComPtr<ID3D11Query> done;
    result = device_->CreateQuery(&event, &done);
    if (FAILED(result)) give_up("no query", result);
    context_->End(done.Get());
    context_->Flush();
    while (context_->GetData(done.Get(), nullptr, 0, 0) == S_FALSE) std::this_thread::yield();
}

}  // namespace ocl::test
