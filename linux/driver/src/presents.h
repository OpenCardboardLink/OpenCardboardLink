#pragma once

#include <openvr_driver.h>

#include <cstdint>
#include <vector>

#include "vsync.h"

namespace ocl::driver {

/**
 * Follows SteamVR's presents: keeps them from coming too fast, counts missed ones, and tells the log when the pictures
 * stop and why. Not safe for several threads, except pace().
 */
class Presents {
public:
    explicit Presents(const Vsync& vsync) : vsync_(vsync) {}
    ~Presents();

    void begin();
    void shows_nothing() { ++flow_.empty; }
    void shows(vr::SharedTextureHandle_t first);
    void sent();
    void dropped(const char* why);
    void waited(uint64_t ns);
    /** Says once for each texture why it cannot be shown, or else the last picture just stays, as if the game hung.
     *  True if it did. */
    bool explain(vr::SharedTextureHandle_t handle, const vr::VRTextureBounds_t& bounds, const char* why);

    uint64_t next_id() const { return sent_ + 1; }
    void timing(vr::DriverDirectMode_FrameTiming* timing) const;

    /** When report() should be called next. */
    uint64_t window_end() const;
    /** Ends a window of time, and logs when the pictures stop, start again or become few. */
    void report(bool wanted);

    /** For PostPresent, on SteamVR's thread. */
    void pace();

private:
    struct Flow {
        uint64_t start_ns = 0, slowest_wait_ns = 0;
        uint32_t presents = 0, empty = 0, fresh = 0, sent = 0, dropped = 0;
        const char* why = nullptr;  // the last drop
    };

    const Vsync& vsync_;
    Flow flow_;
    const char* flow_state_ = nullptr;
    uint32_t flows_logged_ = 0;
    vr::SharedTextureHandle_t last_shown_ = 0;
    std::vector<vr::SharedTextureHandle_t> explained_;
    uint64_t last_vsync_ = 0;
    uint32_t missed_vsyncs_ = 0;
    uint64_t sent_ = 0, dropped_ = 0;
    uint64_t last_pace_ns_ = 0;  // only SteamVR's present thread
};

}  // namespace ocl::driver
