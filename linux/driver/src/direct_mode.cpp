// How textures travel through SteamVR's resource manager follows ASVR's Linux driver, see third_party/driver_asvr.
#include "direct_mode.h"

#include <fcntl.h>
#include <linux/dma-buf.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cstring>
#include <fstream>
#include <utility>

#include "convert.h"
#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::driver {
namespace {

constexpr uint64_t kWriterTimeoutNs = 500'000'000;  // a slow game's picture is better than none
constexpr uint64_t kFlowWindowNs = 2'000'000'000;
constexpr uint32_t kFewPictures = 20;  // in such a window
constexpr uint32_t kLoggedFlows = 60;
constexpr uint32_t kLoggedSets = 40;
constexpr size_t kExplainedTextures = 12;

bool is_depth(VkFormat format) { return format >= VK_FORMAT_D16_UNORM && format <= VK_FORMAT_D32_SFLOAT_S8_UINT; }

/** Memory that another driver object exported as dma-buf, as opposed to a handle only the GPU driver understands. */
bool is_dma_buf(int fd) {
    char path[32], target[32] = {};
    std::snprintf(path, sizeof path, "/proc/self/fd/%d", fd);
    const ssize_t size = readlink(path, target, sizeof target - 1);
    return size > 0 && std::strncmp(target, "/dmabuf:", 8) == 0;
}

/**
 * What the GPU has yet to do with this memory at this moment, to be polled like the dma-buf. Polling the dma-buf itself
 * can go on forever: amdgpu notes work a program submits as writing to the memory that program shares, so a game that
 * keeps the GPU busy always has something unfinished there. Empty before Linux 6.0.
 */
ipc::Fd unfinished_work(int dma_buf) {
    dma_buf_export_sync_file request{DMA_BUF_SYNC_READ, -1};
    if (ioctl(dma_buf, DMA_BUF_IOCTL_EXPORT_SYNC_FILE, &request) != 0) return {};
    return ipc::Fd(request.fd);
}

/** Its short name, such as "vrcompositor". */
std::string process_name(uint32_t pid) {
    std::ifstream file("/proc/" + std::to_string(pid) + "/comm");
    std::string name;
    std::getline(file, name);
    return name.empty() ? "unknown" : name;
}

void sleep_until(uint64_t time_ns) {
    const uint64_t now = now_ns();
    if (time_ns > now) std::this_thread::sleep_for(std::chrono::nanoseconds(time_ns - now));
}

}  // namespace

VkFormat swap_format(uint32_t format) {
    switch (format) {
        // DXGI numbers. The Vulkan formats with these numbers are never used for rendering an eye.
        case 10: return VK_FORMAT_R16G16B16A16_SFLOAT;
        case 20: return VK_FORMAT_D32_SFLOAT_S8_UINT;
        case 24: return VK_FORMAT_A2B10G10R10_UNORM_PACK32;
        case 28: return VK_FORMAT_R8G8B8A8_UNORM;
        case 29: return VK_FORMAT_R8G8B8A8_SRGB;
        case 40: return VK_FORMAT_D32_SFLOAT;
        case 45: return VK_FORMAT_D24_UNORM_S8_UINT;
        case 87: return VK_FORMAT_B8G8R8A8_UNORM;
        case 91: return VK_FORMAT_B8G8R8A8_SRGB;
        default: return static_cast<VkFormat>(format);
    }
}

bool DirectMode::Frame::uses(const Set* set) const {
    return std::any_of(layers.begin(), layers.end(), [&](const auto& l) { return l[0].set == set || l[1].set == set; });
}

bool DirectMode::Frame::uses(const Set* set, uint32_t slot) const {
    return std::any_of(layers.begin(), layers.end(), [&](const auto& l) {
        return (l[0].set == set && l[0].slot == slot) || (l[1].set == set && l[1].slot == slot);
    });
}

DirectMode::DirectMode(FrameSink& sink, const Vsync& vsync, std::string gpu, uint32_t unsynced_delay_ms)
    : sink_(sink),
      vsync_(vsync),
      gpu_name_(std::move(gpu)),
      unsynced_delay_ns_(uint64_t{unsynced_delay_ms} * 1'000'000) {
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
    if (sent_ + dropped_ > 0) {
        log("%llu frames sent, %llu dropped", static_cast<unsigned long long>(sent_),
            static_cast<unsigned long long>(dropped_));
    }
    for (const auto& set : sets_) release(*set);
    compositor_.reset();
    if (stuck_) {
        // The GPU never answered. Destroying what it may still use would crash SteamVR on top.
        (void)gpu_.release();
        (void)vulkan_.release();
    }
}

bool DirectMode::import(int fd, const SwapTextureSetDesc_t& desc, VkFormat format, SharedImage& out) {
    if (vulkan_failed_ || disabled_) return false;
    if (gpu_) return import_image(*gpu_, fd, desc.nWidth, desc.nHeight, format, out);
    if (!vulkan_) vulkan_ = Vulkan::open();
    const auto candidates = vulkan_ ? vulkan_->candidates(gpu_name_) : std::vector<Vulkan::Candidate>{};
    vulkan_failed_ = candidates.empty();
    // SteamVR does not say which GPU it uses. A texture of another GPU is normally refused, so the first one decides.
    for (const auto& candidate : candidates) {
        auto gpu = vulkan_->open_gpu(candidate);
        if (!gpu || !import_image(*gpu, fd, desc.nWidth, desc.nHeight, format, out)) continue;
        gpu_ = std::move(gpu);
        log("Taking frames with %s", gpu_->name.c_str());
        return true;
    }
    return false;
}

void DirectMode::CreateSwapTextureSet(uint32_t pid, const SwapTextureSetDesc_t* desc, SwapTextureSet_t* out) {
    *out = {};
    std::lock_guard lock(mutex_);
    // SteamVR sets this up some time after loading the driver, so it is asked for each time.
    auto* manager = vr::VRIPCResourceManager();
    if (!manager) {
        if (!no_manager_logged_) log("No picture: SteamVR offers no shared textures. It must be version 2.5 or newer.");
        no_manager_logged_ = true;
        return;
    }
    // Tells whether a game got as far as asking for its textures. Some make new ones all the time.
    if (created_++ < kLoggedSets) {
        log("Textures for %s (%u): %ux%u, format %u, %u samples", process_name(pid).c_str(), pid, desc->nWidth,
            desc->nHeight, desc->nFormat, desc->nSampleCount);
    }
    const VkFormat format = swap_format(desc->nFormat);
    const bool depth = is_depth(format);
    VkImageUsageFlags usage = kSharedImageUsage;
    if (depth) usage &= ~VkImageUsageFlags{VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT};
    auto set = std::make_unique<Set>();
    set->pid = pid;
    set->last = 2;
    for (Slot& slot : set->slots) {
        if (!manager->NewSharedVulkanImage(format, desc->nWidth, desc->nHeight, true, false, depth, false, true, 1, 1,
                                           0, usage, &slot.handle)) {
            slot.handle = 0;
            log("SteamVR could not make a texture of %ux%u, format %u", desc->nWidth, desc->nHeight, desc->nFormat);
            release(*set);
            return;
        }
        if (depth) continue;  // the application gets it, but nothing here needs depth
        uint64_t ipc_handle = 0;
        int fd = -1;
        if (!manager->RefResource(slot.handle, &ipc_handle)) {
            log("SteamVR does not share its texture");
            continue;
        }
        slot.referenced = true;
        if (!manager->ReceiveSharedFd(ipc_handle, &fd)) fd = -1;
        ipc::Fd owned(fd);
        if (!owned || !import(owned.get(), *desc, format, slot.image)) {
            if (!import_failed_ && !vulkan_failed_) {
                log("No picture: SteamVR's texture (%ux%u, format %u) cannot be read. If this PC has several GPUs, "
                    "name the "
                    "one SteamVR uses in the \"gpu\" setting.",
                    desc->nWidth, desc->nHeight, desc->nFormat);
            }
            import_failed_ = true;
            continue;  // SteamVR and the application still work, and so does tracking
        }
        if (is_dma_buf(owned.get()) && gpu_->implicit_sync) slot.fence = std::move(owned);
    }
    for (size_t i = 0; i < set->slots.size(); ++i) out->rSharedTextureHandles[i] = set->slots[i].handle;
    sets_.push_back(std::move(set));
}

void DirectMode::release(Set& set) {
    auto* manager = vr::VRIPCResourceManager();
    for (Slot& slot : set.slots) {
        if (gpu_ && !stuck_) destroy_image(*gpu_, slot.image);
        slot.fence = {};
        if (slot.handle && manager) {
            if (slot.referenced) manager->UnrefResource(slot.handle);
            manager->UnrefResource(slot.handle);  // creating it made the first reference
        }
        slot.referenced = false;
        slot.handle = 0;
    }
}

void DirectMode::destroy(std::unique_lock<std::mutex>& lock, Sets::iterator position) {
    // Out of the list first, so that nothing new refers to it while the lock is free.
    const std::unique_ptr<Set> set = std::move(*position);
    sets_.erase(position);
    if (pending_ && pending_->uses(set.get())) pending_.reset();
    idle_.wait(lock, [&] { return !active_ || !active_->uses(set.get()); });
    release(*set);
}

void DirectMode::DestroySwapTextureSet(vr::SharedTextureHandle_t handle) {
    std::unique_lock lock(mutex_);
    const auto position = std::find_if(sets_.begin(), sets_.end(), [&](const auto& set) {
        return std::any_of(set->slots.begin(), set->slots.end(), [&](const Slot& s) { return s.handle == handle; });
    });
    if (handle && position != sets_.end()) destroy(lock, position);
}

void DirectMode::DestroyAllSwapTextureSets(uint32_t pid) {
    std::unique_lock lock(mutex_);
    for (;;) {
        // From the start each time, because destroy() lets go of the lock.
        const auto position =
            std::find_if(sets_.begin(), sets_.end(), [&](const auto& set) { return set->pid == pid; });
        if (position == sets_.end()) return;
        destroy(lock, position);
    }
}

DirectMode::Eye DirectMode::find(vr::SharedTextureHandle_t handle) const {
    if (!handle) return {};
    for (const auto& set : sets_) {
        for (uint32_t i = 0; i < set->slots.size(); ++i) {
            if (set->slots[i].handle == handle) return {set.get(), i, {}};
        }
    }
    return {};
}

void DirectMode::GetNextSwapTextureSetIndex(vr::SharedTextureHandle_t handles[2], uint32_t (*indices)[2]) {
    std::lock_guard lock(mutex_);
    const Set* previous = nullptr;
    for (int eye = 0; eye < 2; ++eye) {
        (*indices)[eye] = 0;
        const Eye found = find(handles[eye]);
        if (!found.set) continue;
        const auto set = std::find_if(sets_.begin(), sets_.end(), [&](const auto& s) { return s.get() == found.set; });
        if (found.set != previous) {
            // Around in a circle, but not into a texture that the worker still has to read.
            uint32_t next = ((*set)->last + 1) % 3;
            for (uint32_t step = 0; step < 2; ++step) {
                const uint32_t other = (next + step) % 3;
                if ((pending_ && pending_->uses(found.set, other)) || (active_ && active_->uses(found.set, other)))
                    continue;
                next = other;
                break;
            }
            (*set)->last = next;
        }
        (*indices)[eye] = (*set)->last;
        previous = found.set;
    }
}

void DirectMode::SubmitLayer(const SubmitLayerPerEye_t (&eyes)[2]) {
    std::lock_guard lock(mutex_);
    if (submitted_.size() >= kMaxLayers) return;
    submitted_.push_back({{eyes[0].hTexture, eyes[1].hTexture}, {eyes[0].bounds, eyes[1].bounds}, eyes[0].mHmdPose});
}

void DirectMode::Present(vr::SharedTextureHandle_t) {
    const uint64_t now = now_ns();
    const uint64_t vsync = vsync_.count();
    std::lock_guard lock(mutex_);
    const uint64_t passed = vsync - last_present_vsync_;
    missed_vsyncs_ =
        last_present_vsync_ != 0 && passed > 1 ? static_cast<uint32_t>(std::min<uint64_t>(passed - 1, 1000)) : 0;
    last_present_vsync_ = vsync;
    ++flow_.presents;

    Frame frame;
    frame.present_ns = now;
    for (size_t i = 0; i < submitted_.size(); ++i) {
        const Submitted& layer = submitted_[i];
        std::array<Eye, 2> eyes;
        bool usable = true;
        for (int eye = 0; eye < 2; ++eye) {
            eyes[eye] = find(layer.handles[eye]);
            eyes[eye].bounds = layer.bounds[eye];
            const bool good =
                eyes[eye].set && eyes[eye].set->slots[eyes[eye].slot].image.view && valid(layer.bounds[eye]);
            if (!good) explain(layer.handles[eye], eyes[eye]);
            usable &= good;
        }
        if (usable) {
            if (frame.layers.empty()) frame.head = orientation_of(layer.pose);
            frame.layers.push_back(eyes);
        } else if (i == 0 && (layer.handles[0] || layer.handles[1])) {
            break;  // an application that ends names destroyed textures once more
        }
        // Without any texture there is no application's picture, but SteamVR's own menus may follow.
    }
    submitted_.clear();
    if (frame.layers.empty()) {
        ++flow_.empty;
        return;
    }
    const Eye& first = frame.layers[0][0];
    const auto shown = first.set->slots[first.slot].handle;
    if (shown != last_shown_) ++flow_.fresh;
    last_shown_ = shown;
    if (disabled_ || stopping_) return;
    for (const auto& eyes : frame.layers) {
        for (int eye = 0; eye < 2; ++eye) {
            if (eye == 1 && eyes[1].set == eyes[0].set && eyes[1].slot == eyes[0].slot) continue;
            const int dma_buf = eyes[eye].set->slots[eyes[eye].slot].fence.get();
            if (dma_buf < 0) {
                frame.unsynced = true;
                continue;
            }
            // Now, because the application has submitted its drawing, and what comes later is for other pictures.
            ipc::Fd work = unfinished_work(dma_buf);
            if (work) {
                frame.work.push_back(std::move(work));
            } else {
                frame.dma_bufs.push_back(dma_buf);
            }
        }
    }
    pending_ = std::move(frame);  // a frame that still waits there is older, and nobody needs it any more
    work_.notify_one();
}

void DirectMode::explain(vr::SharedTextureHandle_t handle, const Eye& eye) {
    if (explained_.size() >= kExplainedTextures || std::ranges::find(explained_, handle) != explained_.end()) return;
    explained_.push_back(handle);
    if (!handle) return log("SteamVR has shown a layer without a texture");
    const char* why = !eye.set                              ? "it was not made by this driver, or is gone already"
                      : !eye.set->slots[eye.slot].image.view ? "this driver could not read it"
                                                             : "its bounds make no sense";
    log("Cannot show texture 0x%llx: %s (bounds %g %g %g %g)", static_cast<unsigned long long>(handle), why,
        static_cast<double>(eye.bounds.uMin), static_cast<double>(eye.bounds.vMin),
        static_cast<double>(eye.bounds.uMax), static_cast<double>(eye.bounds.vMax));
    auto* manager = vr::VRIPCResourceManager();
    if (eye.set || !manager) return;
    // On Linux, games are known to show images of their own (openvr issue 1884). Tells whether that is the case here.
    uint64_t ipc_handle = 0;
    if (!manager->RefResource(handle, &ipc_handle)) return log("SteamVR does not know that texture either");
    int fd = -1;
    if (!manager->ReceiveSharedFd(ipc_handle, &fd)) fd = -1;
    const ipc::Fd owned(fd);
    manager->UnrefResource(handle);
    if (!owned) return log("SteamVR knows that texture, but does not share it");
    log("SteamVR shares that texture: %s, %lld bytes", is_dma_buf(owned.get()) ? "dma-buf" : "opaque",
        static_cast<long long>(lseek(owned.get(), 0, SEEK_END)));
}

void DirectMode::PostPresent(const Throttling_t*) {
    // SteamVR takes its rhythm from the vsync events. Holding it here until the next one would make it miss its own
    // deadlines, so this only slows down presents that come much faster than the display.
    sleep_until(last_post_present_ns_ + vsync_.interval_ns() / 2);
    last_post_present_ns_ = now_ns();
}

void DirectMode::GetFrameTiming(vr::DriverDirectMode_FrameTiming* timing) {
    std::lock_guard lock(mutex_);
    if (timing->m_nSize >= sizeof *timing) {
        timing->m_nNumFramePresents = 1;
        timing->m_nNumMisPresented = 0;
        timing->m_nNumDroppedFrames = missed_vsyncs_;
    }
    timing->m_nReprojectionFlags = 0;  // a request came in here, and the header wants it cleared in any case
}

void DirectMode::run() {
    std::unique_lock lock(mutex_);
    for (;;) {
        const uint64_t now = now_ns();
        const uint64_t window_end = flow_.start_ns + kFlowWindowNs;
        if (now >= window_end) {
            report_flow();
            continue;
        }
        const auto changed = [this] { return stopping_ || pending_; };
        if (!work_.wait_for(lock, std::chrono::nanoseconds(window_end - now), changed)) continue;
        if (stopping_) return;
        active_ = std::move(pending_);
        pending_.reset();
        const Gpu& gpu = *gpu_;  // set, or the frame would have no images
        lock.unlock();
        process(*active_, gpu);
        lock.lock();
        active_.reset();
        idle_.notify_all();
    }
}

void DirectMode::dropped(const char* why) {
    if (dropped_++ == 0) log("First dropped frame: %s", why);
    std::lock_guard lock(mutex_);
    ++flow_.dropped;
    flow_.why = why;
}

void DirectMode::report_flow() {
    const Flow flow = std::exchange(flow_, Flow{});
    flow_.start_ns = now_ns();
    if (!sink_.wanted() || sent_ == 0 || flow.start_ns == 0) return;  // nobody looks, or it has not begun
    const char* state = !flow.presents                ? "Picture stopped: SteamVR shows nothing"
                        : flow.empty == flow.presents ? "Picture stopped: SteamVR names no texture to show"
                        : !flow.sent && flow.why      ? flow.why
                        : !flow.sent                  ? "Picture stopped"
                        : !flow.fresh              ? "Picture stands still: SteamVR shows the same one again and again"
                        : flow.sent < kFewPictures ? "Few pictures"
                                                   : "Pictures flow";
    if (state == flow_state_ || flows_logged_ >= kLoggedFlows) return;
    flow_state_ = state;
    ++flows_logged_;
    log("%s (in %.1f s: shown %u times, %u without a texture, %u new; %u sent, %u dropped, slowest wait %.0f ms)",
        state, static_cast<double>(flow_.start_ns - flow.start_ns) / 1e9, flow.presents, flow.empty, flow.fresh,
        flow.sent, flow.dropped, static_cast<double>(flow.slowest_wait_ns) / 1e6);
}

void DirectMode::process(const Frame& frame, const Gpu& gpu) {
    if (!sink_.wanted()) return;
    const auto lease = sink_.acquire();
    if (!lease) return dropped("the PC client has not finished the previous ones");
    const uint64_t waiting_since = now_ns();
    const bool written = wait_until_written(frame);
    {
        std::lock_guard lock(mutex_);
        flow_.slowest_wait_ns = std::max(flow_.slowest_wait_ns, now_ns() - waiting_since);
    }
    if (!written) {
        sink_.cancel(*lease);
        return dropped("the application's GPU work took too long");
    }
    if (!compositor_) compositor_ = Compositor::create(gpu);
    if (!compositor_) {
        std::lock_guard lock(mutex_);
        disabled_ = true;
        sink_.cancel(*lease);
        return;
    }
    std::vector<Layer> layers;
    layers.reserve(frame.layers.size());
    for (const auto& eyes : frame.layers) {
        layers.push_back({LayerEye{&eyes[0].set->slots[eyes[0].slot].image, eyes[0].bounds},
                          LayerEye{&eyes[1].set->slots[eyes[1].slot].image, eyes[1].bounds}});
    }
    const auto& layout = lease->memory->layout();
    const auto result = compositor_->draw(layers, layout.width, layout.height, lease->memory->slot(lease->slot));
    if (result != Compositor::Result::Ok) {
        sink_.cancel(*lease);
        if (result == Compositor::Result::Stuck) {
            log("The GPU does not answer any more; there will be no picture until SteamVR restarts");
            std::lock_guard lock(mutex_);
            disabled_ = stuck_ = true;
        }
        return dropped("drawing failed");
    }
    ipc::FrameReady ready;
    ready.frame_id = sent_ + 1;
    ready.present_time_ns = frame.present_ns;
    ready.head_orientation = frame.head;
    if (!sink_.publish(*lease, ready)) return dropped("the PC client went away or does not read");
    if (sent_++ == 0) log("First frame sent");
    std::lock_guard lock(mutex_);
    ++flow_.sent;
}

bool DirectMode::wait_until_written(const Frame& frame) const {
    // SteamVR presents before the GPU has finished the application's drawing.
    const uint64_t deadline = now_ns() + kWriterTimeoutNs;
    bool unsynced = frame.unsynced;
    const auto wait = [&](int fd) {
        pollfd p{fd, POLLIN, 0};  // readable once all writers are done
        const uint64_t now = now_ns();
        const int n = poll(&p, 1, now < deadline ? static_cast<int>((deadline - now) / 1'000'000) : 0);
        if (n < 0 || (p.revents & (POLLERR | POLLNVAL))) unsynced = true;
        return n != 0;
    };
    for (const ipc::Fd& work : frame.work) {
        if (!wait(work.get())) return false;
    }
    for (const int dma_buf : frame.dma_bufs) {
        if (!wait(dma_buf)) return false;
    }
    // Nothing tells when such a writer is done, so this is a guess that a setting can change.
    if (unsynced) sleep_until(frame.present_ns + unsynced_delay_ns_);
    return true;
}

}  // namespace ocl::driver
