#pragma once

#include <array>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <mutex>
#include <optional>
#include <span>
#include <thread>
#include <vector>

#include "ocl/protocol.h"
#include "video_pipeline.h"

namespace ocl::server {

/**
 * Draws both eyes side by side: markers that stay in place in the world while the head turns, a large cross straight
 * ahead of the start, a bar that moves with time, and a corner that is blue for the left eye and red for the right one.
 */
void draw_test_pattern(const protocol::HmdConfig& hmd, Quat head, double seconds, std::span<uint8_t> rgba);

/** Fills the lower third with noise that changes with each frame. It cannot be compressed, so it uses the whole
 * bitrate. */
void add_noise(uint32_t width, uint32_t height, uint32_t frame, std::span<uint8_t> rgba);

/** Takes SteamVR's place. Methods may be called from any thread. */
class TestPattern {
public:
    /** `head` returns the latest head orientation. Both callbacks run on this object's thread. */
    TestPattern(std::function<Quat()> head, std::function<void(Picture)> on_picture, bool noise = false);
    ~TestPattern();

    void set_hmd(const protocol::HmdConfig& hmd);
    void set_running(bool on);

private:
    struct Buffer {
        std::vector<uint8_t> pixels;
        std::atomic<bool> used{false};
    };
    void run();

    const std::function<Quat()> head_;
    const std::function<void(Picture)> on_picture_;
    const bool noise_;

    std::mutex mutex_;  // guards everything below
    std::condition_variable changed_;
    std::optional<protocol::HmdConfig> hmd_;
    bool running_ = false;
    bool stopping_ = false;

    std::thread thread_;
};

}  // namespace ocl::server
