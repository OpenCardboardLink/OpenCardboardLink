#include "test_pattern.h"

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstring>
#include <memory>

#include "decisions.h"
#include "ocl/clock.h"

namespace ocl::server {

namespace {

using Color = std::array<uint8_t, 4>;

/** One eye's part of the picture. Coordinates outside are cut off. */
struct View {
    std::span<uint8_t> rgba;
    int stride, left, width, height;

    void box(int x0, int y0, int x1, int y1, Color color) const {
        x0 = std::clamp(x0, 0, width), x1 = std::clamp(x1, 0, width);
        y0 = std::clamp(y0, 0, height), y1 = std::clamp(y1, 0, height);
        for (int y = y0; y < y1; ++y) {
            uint8_t* row = rgba.data() + y * stride + left * 4;
            for (int x = x0; x < x1; ++x) std::memcpy(row + x * 4, color.data(), 4);
        }
    }
};

/** Four colors for the four quarters of the horizon, so that a wrong axis shows at once. */
Color color_of(int yaw_deg) {
    if (yaw_deg >= -45 && yaw_deg < 45) return {240, 240, 240, 255};   // ahead: white
    if (yaw_deg >= 45 && yaw_deg < 135) return {80, 160, 255, 255};    // left: blue
    if (yaw_deg >= -135 && yaw_deg < -45) return {255, 100, 80, 255};  // right: red
    return {250, 210, 60, 255};                                        // behind: yellow
}

}  // namespace

void draw_test_pattern(const protocol::HmdConfig& hmd, Quat head, double seconds, std::span<uint8_t> rgba) {
    const int width = hmd.eye_width, height = hmd.eye_height, stride = width * 2 * 4;
    if (rgba.size() < static_cast<size_t>(stride) * height) return;
    // Sky and ground follow the horizon only roughly; the markers are what is exact.
    const Vec3 up = rotate(conjugate(head), {0, 1, 0});
    for (int eye = 0; eye < 2; ++eye) {
        const View view{rgba, stride, eye * width, width, height};
        const auto& fov = hmd.fov[eye];
        const float scale_x = static_cast<float>(width) / (fov.left + fov.right);
        const float scale_y = static_cast<float>(height) / (fov.top + fov.bottom);
        const float horizon = std::clamp(fov.top - (up.y > 0.05f ? up.z / up.y : 0.0f), -10.0f, 10.0f) * scale_y;
        view.box(0, 0, width, static_cast<int>(horizon), {24, 30, 52, 255});
        view.box(0, static_cast<int>(horizon), width, height, {30, 44, 30, 255});

        const Vec3 eye_position = rotate(head, {(eye == 0 ? -0.5f : 0.5f) * hmd.ipd_m, 0, 0});
        const auto marker = [&](float yaw, float pitch, float half_w, float half_h, Color color) {
            constexpr float kDistance = 3.0f;
            const Vec3 world = rotate(from_yaw(yaw) * from_axis_angle({1, 0, 0}, pitch), {0, 0, -kDistance});
            const Vec3 p = rotate(conjugate(head), world - eye_position);
            if (p.z > -0.2f) return;
            const float x = (p.x / -p.z + fov.left) * scale_x, y = (fov.top - p.y / -p.z) * scale_y;
            if (std::fabs(x) > 1e5f || std::fabs(y) > 1e5f) return;
            view.box(static_cast<int>(x - half_w * scale_x), static_cast<int>(y - half_h * scale_y),
                     static_cast<int>(x + half_w * scale_x), static_cast<int>(y + half_h * scale_y), color);
        };
        constexpr float kDegree = kPi / 180;
        for (int yaw = -180; yaw < 180; yaw += 15) {
            for (int pitch = -75; pitch <= 75; pitch += 15) {
                const float size = pitch == 0 ? 0.02f : 0.01f;
                marker(static_cast<float>(yaw) * kDegree, static_cast<float>(pitch) * kDegree, size, size,
                       color_of(yaw));
            }
        }
        marker(0, 0, 0.15f, 0.015f, {60, 230, 90, 255});
        marker(0, 0, 0.015f, 0.15f, {60, 230, 90, 255});
        marker(0, 10 * kDegree, 0.03f, 0.03f, {60, 230, 90, 255});  // above the cross, so upside down shows

        const int bar = static_cast<int>(std::fmod(seconds, 2.0) / 2.0 * width);
        view.box(bar, height - height / 16, bar + width / 32 + 1, height, {255, 255, 255, 255});
        view.box(0, 0, width / 16, height / 16, eye == 0 ? Color{40, 80, 255, 255} : Color{255, 40, 40, 255});
    }
}

void add_noise(uint32_t width, uint32_t height, uint32_t frame, std::span<uint8_t> rgba) {
    if (rgba.size() < size_t{width} * height * 4) return;
    uint32_t state = frame * 2654435761u | 1u;
    for (size_t at = size_t{width} * (height - height / 3) * 4; at < size_t{width} * height * 4; at += 4) {
        state ^= state << 13, state ^= state >> 17, state ^= state << 5;
        const uint32_t gray = (state & 0x3F) + 0x40;
        const uint32_t pixel = gray * 0x010101u | 0xFF000000u;
        std::memcpy(&rgba[at], &pixel, 4);
    }
}

TestPattern::TestPattern(std::function<Quat()> head, std::function<void(Picture)> on_picture, bool noise)
    : head_(std::move(head)), on_picture_(std::move(on_picture)), noise_(noise), thread_([this] { run(); }) {}

TestPattern::~TestPattern() {
    {
        const std::lock_guard lock(mutex_);
        stopping_ = true;
        changed_.notify_all();
    }
    thread_.join();
}

void TestPattern::set_hmd(const protocol::HmdConfig& hmd) {
    const std::lock_guard lock(mutex_);
    hmd_ = hmd;
    changed_.notify_all();
}

void TestPattern::set_running(bool on) {
    const std::lock_guard lock(mutex_);
    running_ = on;
    changed_.notify_all();
}

void TestPattern::run() {
    std::array<std::shared_ptr<Buffer>, 3> buffers;
    for (auto& b : buffers) b = std::make_shared<Buffer>();
    const uint64_t begin = now_ns();
    uint64_t next = begin;
    uint32_t frame = 0;
    std::unique_lock lock(mutex_);
    while (!stopping_) {
        if (!running_ || !hmd_) {
            changed_.wait(lock);
            next = now_ns();
            continue;
        }
        const uint64_t now = now_ns();
        if (now < next) {
            changed_.wait_for(lock, std::chrono::nanoseconds(next - now));
            continue;
        }
        const protocol::HmdConfig hmd = *hmd_;
        lock.unlock();

        const uint64_t interval = 1'000'000'000'000ULL / std::max(hmd.refresh_mhz, 1000u);
        next = std::max(next + interval, now);  // after a delay, do not hurry to catch up
        const auto free = std::find_if(buffers.begin(), buffers.end(), [](const auto& b) { return !b->used.load(); });
        if (free != buffers.end()) {
            const std::shared_ptr<Buffer> buffer = *free;
            Picture picture;
            picture.width = hmd.eye_width * 2u;
            picture.height = hmd.eye_height;
            picture.stride = picture.width * 4;
            picture.render_time_ns = now_ns();
            picture.head_orientation = head_();
            buffer->pixels.resize(size_t{picture.stride} * picture.height);
            draw_test_pattern(hmd, picture.head_orientation, static_cast<double>(now - begin) / 1e9, buffer->pixels);
            if (noise_) add_noise(picture.width, picture.height, ++frame, buffer->pixels);
            picture.pixels = buffer->pixels;
            buffer->used = true;
            picture.hold = std::shared_ptr<void>(nullptr, [buffer](void*) { buffer->used = false; });
            on_picture_(std::move(picture));
        }
        lock.lock();
    }
}

}  // namespace ocl::server
