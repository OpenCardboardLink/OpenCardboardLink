// The way of textures between SteamVR and a driver follows what Valve's header documents for IVRDriverDirectModeComponent.
#include "d3d11_direct_mode.h"

#include <algorithm>
#include <chrono>
#include <cstring>

#include "convert.h"
#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::driver {
namespace {

constexpr uint64_t kGpuTimeoutNs = 500'000'000;
constexpr DWORD kSyncTimeoutMs = 10;  // Present must return quickly
constexpr uint32_t kLoggedSets = 40;

std::string narrow(const wchar_t* text) {
    char result[256] = {};
    WideCharToMultiByte(CP_UTF8, 0, text, -1, result, sizeof result - 1, nullptr, nullptr);
    return result;
}

bool contains(const std::string& text, const std::string& part) {
    const auto same = [](unsigned char a, unsigned char b) { return std::tolower(a) == std::tolower(b); };
    return std::search(text.begin(), text.end(), part.begin(), part.end(), same) != text.end();
}

/** Its file name, such as "vrcompositor.exe". */
std::string process_name(uint32_t pid) {
    const HANDLE process = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!process) return "unknown";
    wchar_t path[MAX_PATH] = {};
    DWORD size = MAX_PATH;
    const bool known = QueryFullProcessImageNameW(process, 0, path, &size);
    CloseHandle(process);
    if (!known) return "unknown";
    const wchar_t* name = std::wcsrchr(path, L'\\');
    return narrow(name ? name + 1 : path);
}

struct Adapter {
    ComPtr<IDXGIAdapter1> adapter;
    std::string name;
    uint64_t luid = 0;
    bool software = false;
};

/** Best first: SteamVR's games belong on the fast GPU, wherever the monitor is. */
std::vector<Adapter> adapters() {
    std::vector<Adapter> result;
    ComPtr<IDXGIFactory1> factory;
    if (FAILED(CreateDXGIFactory1(IID_PPV_ARGS(&factory)))) return result;
    ComPtr<IDXGIFactory6> sorted;
    (void)factory.As(&sorted);
    for (UINT i = 0;; ++i) {
        Adapter a;
        const HRESULT found = sorted ? sorted->EnumAdapterByGpuPreference(i, DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE,
                                                                          IID_PPV_ARGS(&a.adapter))
                                     : factory->EnumAdapters1(i, &a.adapter);
        DXGI_ADAPTER_DESC1 desc;
        if (FAILED(found)) break;
        if (FAILED(a.adapter->GetDesc1(&desc))) continue;
        a.name = narrow(desc.Description);
        std::memcpy(&a.luid, &desc.AdapterLuid, sizeof a.luid);
        a.software = desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE;
        result.push_back(std::move(a));
    }
    std::stable_sort(result.begin(), result.end(), [](const auto& a, const auto& b) { return a.software < b.software; });
    return result;
}

}  // namespace

D3d11Format d3d11_format(uint32_t format) {
    const auto f = static_cast<DXGI_FORMAT>(format);
    // OpenVR takes 8 bit textures as gamma encoded ("ColorSpace_Auto"), and all others as linear.
    switch (f) {
        case DXGI_FORMAT_R8G8B8A8_TYPELESS: return {DXGI_FORMAT_R8G8B8A8_UNORM_SRGB};
        case DXGI_FORMAT_B8G8R8A8_TYPELESS: return {DXGI_FORMAT_B8G8R8A8_UNORM_SRGB};
        case DXGI_FORMAT_B8G8R8X8_TYPELESS: return {DXGI_FORMAT_B8G8R8X8_UNORM_SRGB};
        case DXGI_FORMAT_R16G16B16A16_TYPELESS: return {DXGI_FORMAT_R16G16B16A16_FLOAT};
        case DXGI_FORMAT_R10G10B10A2_TYPELESS: return {DXGI_FORMAT_R10G10B10A2_UNORM};
        case DXGI_FORMAT_R8G8B8A8_UNORM:
        case DXGI_FORMAT_B8G8R8A8_UNORM:
        case DXGI_FORMAT_B8G8R8X8_UNORM: return {f, true};
        case DXGI_FORMAT_R32G8X24_TYPELESS:
        case DXGI_FORMAT_D32_FLOAT_S8X24_UINT:
        case DXGI_FORMAT_R32_TYPELESS:
        case DXGI_FORMAT_D32_FLOAT:
        case DXGI_FORMAT_R24G8_TYPELESS:
        case DXGI_FORMAT_D24_UNORM_S8_UINT:
        case DXGI_FORMAT_R16_TYPELESS:
        case DXGI_FORMAT_D16_UNORM: return {f, false, true};
        default: return {f};
    }
}

DirectMode::DirectMode(FrameSink& sink, const Vsync& vsync, std::string gpu, uint32_t)
    : sink_(sink), presents_(vsync) {
    if (open(gpu)) compositor_ = D3d11Compositor::create(device_.Get(), context_.Get());
    disabled_ = !compositor_;
    thread_ = std::thread([this] { run(); });
}

DirectMode::~DirectMode() {
    {
        std::lock_guard lock(mutex_);
        stopping_ = true;
        pending_.reset();
    }
    work_.notify_all();
    thread_.join();
}

bool DirectMode::open(const std::string& wanted) {
    bool named = false;
    for (const Adapter& a : adapters()) {
        if (!wanted.empty() && !contains(a.name, wanted)) continue;
        named = true;
        constexpr D3D_FEATURE_LEVEL kLevels[] = {D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0};
        const HRESULT result = D3D11CreateDevice(a.adapter.Get(), D3D_DRIVER_TYPE_UNKNOWN, nullptr,
                                                 D3D11_CREATE_DEVICE_BGRA_SUPPORT, kLevels, 2, D3D11_SDK_VERSION,
                                                 &device_, nullptr, &context_);
        if (FAILED(result)) {
            log("%s cannot be used (0x%08lx)", a.name.c_str(), static_cast<unsigned long>(result));
            continue;
        }
        adapter_ = a.luid;
        log("Taking frames with %s", a.name.c_str());
        return true;
    }
    if (!wanted.empty() && !named) {
        log("No picture: no GPU with \"%s\" in its name; check the \"gpu\" setting", wanted.c_str());
    } else {
        log("No picture: no GPU with Direct3D 11");
    }
    return false;
}

void DirectMode::CreateSwapTextureSet(uint32_t pid, const SwapTextureSetDesc_t* desc, SwapTextureSet_t* out) {
    *out = {};
    std::lock_guard lock(mutex_);
    if (!device_) return;
    // Tells whether a game got as far as asking for its textures. Some make new ones all the time.
    if (created_++ < kLoggedSets) {
        log("Textures for %s (%u): %ux%u, format %u, %u samples", process_name(pid).c_str(), pid, desc->nWidth,
            desc->nHeight, desc->nFormat, desc->nSampleCount);
    }
    const D3d11Format format = d3d11_format(desc->nFormat);
    D3D11_TEXTURE2D_DESC texture{};
    texture.Width = desc->nWidth;
    texture.Height = desc->nHeight;
    texture.MipLevels = texture.ArraySize = texture.SampleDesc.Count = 1;
    texture.Format = static_cast<DXGI_FORMAT>(desc->nFormat);
    texture.Usage = D3D11_USAGE_DEFAULT;
    texture.BindFlags = format.depth ? D3D11_BIND_DEPTH_STENCIL : D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;
    texture.MiscFlags = D3D11_RESOURCE_MISC_SHARED;
    auto set = std::make_unique<Set>();
    set->pid = pid;
    set->last = 2;
    set->width = desc->nWidth;
    set->height = desc->nHeight;
    set->gamma = format.gamma;
    for (Slot& slot : set->slots) {
        ComPtr<IDXGIResource> shared;
        HANDLE handle = nullptr;
        HRESULT result = device_->CreateTexture2D(&texture, nullptr, &slot.texture);
        if (SUCCEEDED(result)) result = slot.texture.As(&shared);
        if (SUCCEEDED(result)) result = shared->GetSharedHandle(&handle);
        if (SUCCEEDED(result) && !format.depth) {
            D3D11_SHADER_RESOURCE_VIEW_DESC view{};
            view.Format = format.view;
            view.ViewDimension = D3D11_SRV_DIMENSION_TEXTURE2D;
            view.Texture2D.MipLevels = 1;
            result = device_->CreateShaderResourceView(slot.texture.Get(), &view, &slot.view);
        }
        if (FAILED(result) || !handle) {
            log("Cannot make a texture of %ux%u, format %u (0x%08lx)", desc->nWidth, desc->nHeight, desc->nFormat,
                static_cast<unsigned long>(result));
            return;
        }
        slot.handle = static_cast<vr::SharedTextureHandle_t>(reinterpret_cast<uintptr_t>(handle));
    }
    for (size_t i = 0; i < set->slots.size(); ++i) out->rSharedTextureHandles[i] = set->slots[i].handle;
    sets_.push_back(std::move(set));
}

void DirectMode::DestroySwapTextureSet(vr::SharedTextureHandle_t handle) {
    std::lock_guard lock(mutex_);
    // The GPU driver keeps what it still reads.
    std::erase_if(sets_, [&](const auto& set) {
        return handle && std::ranges::any_of(set->slots, [&](const Slot& s) { return s.handle == handle; });
    });
}

void DirectMode::DestroyAllSwapTextureSets(uint32_t pid) {
    std::lock_guard lock(mutex_);
    std::erase_if(sets_, [&](const auto& set) { return set->pid == pid; });
}

std::pair<DirectMode::Set*, uint32_t> DirectMode::find(vr::SharedTextureHandle_t handle) const {
    if (!handle) return {};
    for (const auto& set : sets_) {
        for (uint32_t i = 0; i < set->slots.size(); ++i) {
            if (set->slots[i].handle == handle) return {set.get(), i};
        }
    }
    return {};
}

void DirectMode::GetNextSwapTextureSetIndex(vr::SharedTextureHandle_t handles[2], uint32_t (*indices)[2]) {
    std::lock_guard lock(mutex_);
    const Set* previous = nullptr;
    for (int eye = 0; eye < 2; ++eye) {
        (*indices)[eye] = 0;
        Set* const set = find(handles[eye]).first;
        if (!set) continue;
        if (set != previous) set->last = (set->last + 1) % 3;
        (*indices)[eye] = set->last;
        previous = set;
    }
}

void DirectMode::SubmitLayer(const SubmitLayerPerEye_t (&eyes)[2]) {
    std::lock_guard lock(mutex_);
    if (submitted_.size() >= kMaxLayers) return;
    submitted_.push_back({{eyes[0].hTexture, eyes[1].hTexture}, {eyes[0].bounds, eyes[1].bounds}, eyes[0].mHmdPose});
}

IDXGIKeyedMutex* DirectMode::open_sync(vr::SharedTextureHandle_t handle) {
    if (handle == sync_handle_) return sync_.Get();
    sync_handle_ = handle;
    sync_.Reset();
    if (!handle) return nullptr;
    ComPtr<ID3D11Texture2D> texture;
    HRESULT result = device_->OpenSharedResource(reinterpret_cast<HANDLE>(static_cast<uintptr_t>(handle)),
                                                 IID_PPV_ARGS(&texture));
    if (SUCCEEDED(result)) result = texture.As(&sync_);
    if (FAILED(result) && !sync_failed_) {
        sync_failed_ = true;
        log("SteamVR's sync texture cannot be opened (0x%08lx), so pictures may tear or stay black. If this PC has "
            "several GPUs, name the one SteamVR uses in the \"gpu\" setting.",
            static_cast<unsigned long>(result));
    }
    return sync_.Get();
}

ComPtr<ID3D11Texture2D> DirectMode::free_staging(uint32_t width, uint32_t height) {
    if (width != staging_width_ || height != staging_height_) {
        staging_ = {};  // the worker keeps the one it reads
        staging_width_ = width;
        staging_height_ = height;
    }
    for (auto& staging : staging_) {
        if (!staging) staging = compositor_->make_staging(width, height);
        if ((!pending_ || pending_->staging != staging) && (!active_ || active_->staging != staging)) return staging;
    }
    return nullptr;
}

bool DirectMode::draw(std::span<const D3d11Layer> layers, vr::SharedTextureHandle_t sync, Frame& frame) {
    IDXGIKeyedMutex* const lock = open_sync(sync);
    if (lock && lock->AcquireSync(0, kSyncTimeoutMs) != S_OK) {  // WAIT_TIMEOUT counts as success too
        presents_.dropped("SteamVR had not finished drawing");
        return false;
    }
    bool drawn = false;
    {
        std::lock_guard context(context_mutex_);
        drawn = compositor_->draw(layers, frame.width, frame.height, frame.staging.Get());
    }
    if (lock) lock->ReleaseSync(0);
    if (drawn) return true;
    if (const HRESULT removed = device_->GetDeviceRemovedReason(); removed != S_OK) {
        log("The GPU was reset (0x%08lx); there will be no picture until SteamVR restarts",
            static_cast<unsigned long>(removed));
        disabled_ = true;
    }
    presents_.dropped("drawing failed");
    return false;
}

void DirectMode::Present(vr::SharedTextureHandle_t sync) {
    Frame frame;
    frame.present_ns = now_ns();
    std::lock_guard lock(mutex_);
    presents_.begin();
    std::vector<D3d11Layer> layers;
    vr::SharedTextureHandle_t first = 0;
    for (size_t i = 0; i < submitted_.size(); ++i) {
        const Submitted& layer = submitted_[i];
        D3d11Layer eyes;
        bool usable = true;
        for (int eye = 0; eye < 2; ++eye) {
            const auto [set, slot] = find(layer.handles[eye]);
            const char* why = !set                          ? "it was not made by this driver, or is gone already"
                              : !set->slots[slot].view      ? "this driver could not read it"
                              : !valid(layer.bounds[eye]) ? "its bounds make no sense"
                                                            : nullptr;
            if (why) {
                presents_.explain(layer.handles[eye], layer.bounds[eye], why);
                usable = false;
                continue;
            }
            eyes[eye] = {set->slots[slot].view.Get(), set->width, set->height, set->gamma, layer.bounds[eye]};
        }
        if (usable) {
            if (layers.empty()) {
                frame.head = orientation_of(layer.pose);
                first = layer.handles[0];
            }
            layers.push_back(eyes);
        } else if (i == 0 && (layer.handles[0] || layer.handles[1])) {
            break;  // an application that ends names destroyed textures once more
        }
        // Without any texture there is no application's picture, but SteamVR's own menus may follow.
    }
    submitted_.clear();
    if (layers.empty()) return presents_.shows_nothing();
    presents_.shows(first);
    const auto size = sink_.size();
    if (disabled_ || stopping_ || !size) return;
    frame.width = size->width;
    frame.height = size->height;
    frame.staging = free_staging(frame.width, frame.height);
    if (!frame.staging) return presents_.dropped("no memory for the picture");
    if (!draw(layers, sync, frame)) return;
    pending_ = std::move(frame);  // a frame that still waits there is older, and nobody needs it any more
    work_.notify_one();
}

void DirectMode::PostPresent(const Throttling_t*) { presents_.pace(); }

void DirectMode::GetFrameTiming(vr::DriverDirectMode_FrameTiming* timing) {
    std::lock_guard lock(mutex_);
    presents_.timing(timing);
}

void DirectMode::run() {
    std::unique_lock lock(mutex_);
    for (;;) {
        const uint64_t now = now_ns();
        const uint64_t window_end = presents_.window_end();
        if (now >= window_end) {
            presents_.report(sink_.size().has_value());
            continue;
        }
        const auto changed = [this] { return stopping_ || pending_; };
        if (!work_.wait_for(lock, std::chrono::nanoseconds(window_end - now), changed)) continue;
        if (stopping_) return;
        active_ = std::move(pending_);
        pending_.reset();
        lock.unlock();
        process(*active_);
        lock.lock();
        active_.reset();
    }
}

void DirectMode::dropped(const char* why) {
    std::lock_guard lock(mutex_);
    presents_.dropped(why);
}

void DirectMode::process(const Frame& frame) {
    const auto lease = sink_.acquire();
    if (!lease) return dropped("the PC client has not finished the previous ones");
    const auto& layout = lease->memory->layout();
    if (layout.width != frame.width || layout.height != frame.height) return sink_.cancel(*lease);  // it just changed

    const uint64_t begin = now_ns();
    D3D11_MAPPED_SUBRESOURCE mapped{};
    HRESULT result = S_OK;
    for (;;) {
        {
            std::lock_guard lock(context_mutex_);
            result = context_->Map(frame.staging.Get(), 0, D3D11_MAP_READ, D3D11_MAP_FLAG_DO_NOT_WAIT, &mapped);
        }
        if (result != DXGI_ERROR_WAS_STILL_DRAWING || now_ns() - begin > kGpuTimeoutNs) break;
        std::this_thread::sleep_for(std::chrono::microseconds(500));
    }
    {
        std::lock_guard lock(mutex_);
        presents_.waited(now_ns() - begin);
    }
    if (FAILED(result)) {
        sink_.cancel(*lease);
        return dropped("the GPU took too long");
    }
    const auto pixels = lease->memory->slot(lease->slot);
    const size_t row = std::min<size_t>(size_t{frame.width} * 4, layout.stride);
    for (uint32_t y = 0; y < frame.height; ++y) {
        std::memcpy(pixels.data() + size_t{y} * layout.stride,
                    static_cast<const uint8_t*>(mapped.pData) + size_t{y} * mapped.RowPitch, row);
    }
    {
        std::lock_guard lock(context_mutex_);
        context_->Unmap(frame.staging.Get(), 0);
    }
    ipc::FrameReady ready;
    {
        std::lock_guard lock(mutex_);
        ready.frame_id = presents_.next_id();
    }
    ready.present_time_ns = frame.present_ns;
    ready.head_orientation = frame.head;
    if (!sink_.publish(*lease, ready)) return dropped("the PC client went away or does not read");
    std::lock_guard lock(mutex_);
    presents_.sent();
}

}  // namespace ocl::driver
