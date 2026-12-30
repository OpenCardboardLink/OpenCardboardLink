#include "presents.h"

#include <algorithm>
#include <chrono>
#include <thread>
#include <utility>

#include "ocl/clock.h"
#include "ocl/log.h"

namespace ocl::driver {
namespace {

constexpr uint64_t kWindowNs = 2'000'000'000;
constexpr uint32_t kFewPictures = 20;  // in such a window
constexpr uint32_t kLoggedFlows = 60;
constexpr size_t kExplainedTextures = 12;

}  // namespace

Presents::~Presents() {
    if (sent_ + dropped_ == 0) return;
    log("%llu frames sent, %llu dropped", static_cast<unsigned long long>(sent_),
        static_cast<unsigned long long>(dropped_));
}

void Presents::begin() {
    const uint64_t vsync = vsync_.count();
    const uint64_t passed = vsync - last_vsync_;
    missed_vsyncs_ = last_vsync_ != 0 && passed > 1 ? static_cast<uint32_t>(std::min<uint64_t>(passed - 1, 1000)) : 0;
    last_vsync_ = vsync;
    ++flow_.presents;
}

void Presents::shows(vr::SharedTextureHandle_t first) {
    if (first != last_shown_) ++flow_.fresh;
    last_shown_ = first;
}

void Presents::sent() {
    if (sent_++ == 0) log("First frame sent");
    ++flow_.sent;
}

void Presents::dropped(const char* why) {
    if (dropped_++ == 0) log("First dropped frame: %s", why);
    ++flow_.dropped;
    flow_.why = why;
}

void Presents::waited(uint64_t ns) { flow_.slowest_wait_ns = std::max(flow_.slowest_wait_ns, ns); }

bool Presents::explain(vr::SharedTextureHandle_t handle, const vr::VRTextureBounds_t& bounds, const char* why) {
    if (explained_.size() >= kExplainedTextures || std::ranges::find(explained_, handle) != explained_.end()) {
        return false;
    }
    explained_.push_back(handle);
    if (!handle) {
        log("SteamVR has shown a layer without a texture");
        return true;
    }
    log("Cannot show texture 0x%llx: %s (bounds %g %g %g %g)", static_cast<unsigned long long>(handle), why,
        static_cast<double>(bounds.uMin), static_cast<double>(bounds.vMin), static_cast<double>(bounds.uMax),
        static_cast<double>(bounds.vMax));
    return true;
}

void Presents::timing(vr::DriverDirectMode_FrameTiming* timing) const {
    if (timing->m_nSize >= sizeof *timing) {
        timing->m_nNumFramePresents = 1;
        timing->m_nNumMisPresented = 0;
        timing->m_nNumDroppedFrames = missed_vsyncs_;
    }
    timing->m_nReprojectionFlags = 0;  // a request came in here, and the header wants it cleared in any case
}

uint64_t Presents::window_end() const { return flow_.start_ns + kWindowNs; }

void Presents::report(bool wanted) {
    const Flow flow = std::exchange(flow_, Flow{});
    flow_.start_ns = now_ns();
    if (!wanted || sent_ == 0 || flow.start_ns == 0) return;  // nobody looks, or it has not begun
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

void Presents::pace() {
    // SteamVR takes its rhythm from the vsync events. Holding it here until the next one would make it miss its own
    // deadlines, so this only slows down presents that come much faster than the display.
    const uint64_t now = now_ns(), until = last_pace_ns_ + vsync_.interval_ns() / 2;
    if (until > now) std::this_thread::sleep_for(std::chrono::nanoseconds(until - now));
    last_pace_ns_ = now_ns();
}

}  // namespace ocl::driver
