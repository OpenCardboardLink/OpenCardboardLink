// Sends textures through the built driver library and looks at the pixels the PC client gets. Needs a Vulkan device; a
// software one such as Mesa's lavapipe will do.
#include <unistd.h>

#include <cstring>
#include <thread>

#include "fake_vrserver.h"
#include "ocl/clock.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::test;
using DirectModeApi = vr::IVRDriverDirectModeComponent;

namespace {

constexpr uint32_t kWidth = 64, kHeight = 48;  // of an eye
const std::string kName = "ocl.driver_frames_test." + std::to_string(getpid());

using Color = std::array<uint8_t, 4>;

double to_linear(double v) {
    v /= 255;
    return v <= 0.04045 ? v / 12.92 : std::pow((v + 0.055) / 1.055, 2.4);
}
double to_srgb(double v) { return 255 * (v <= 0.0031308 ? v * 12.92 : 1.055 * std::pow(v, 1 / 2.4) - 0.055); }

struct Session {
    std::unique_ptr<FakeResources> resources = FakeResources::create();
    FakeVrServer server{kName};
    std::unique_ptr<ipc::Listener> listener;
    std::unique_ptr<ipc::ServerEnd> client;
    std::unique_ptr<ipc::FrameMemory> memory;
    DirectModeApi* frames = nullptr;

    Session() {
        server.resources = resources.get();
        std::string error;
        listener = ipc::Listener::open(error, kName);
        std::thread serving([&] { connect(kWidth, kHeight); });
        server.provider->Init(&server);
        serving.join();
        CHECK(server.device_count() == 1);
        frames =
            static_cast<DirectModeApi*>(server.at(0).driver->GetComponent(vr::IVRDriverDirectModeComponent_Version));
    }
    ~Session() {
        server.provider->Cleanup();
        CHECK(resources->alive() == 0);
    }

    void connect(uint32_t width, uint32_t height) {
        client = listener->accept(std::chrono::seconds(5));
        CHECK(client != nullptr);
        ipc::HmdConfig config;
        config.eye_width = width;
        config.eye_height = height;
        client->send(config);
        ipc::ToServer message;
        ipc::Fd fd;
        CHECK(client->receive(message, fd, std::chrono::seconds(5)) == ipc::Status::Ok);
        const auto* buffers = std::get_if<ipc::FrameBuffers>(&message);
        CHECK(buffers != nullptr);
        if (buffers) memory = ipc::FrameMemory::map(*buffers, std::move(fd));
        CHECK(memory != nullptr);
    }

    DirectModeApi::SwapTextureSet_t create(uint32_t width, uint32_t height, uint32_t format, uint32_t pid = 1) {
        const DirectModeApi::SwapTextureSetDesc_t desc{width, height, format, 1};
        DirectModeApi::SwapTextureSet_t set{};
        frames->CreateSwapTextureSet(pid, &desc, &set);
        CHECK(set.rSharedTextureHandles[0] != 0 && set.rSharedTextureHandles[2] != 0);
        return set;
    }

    void submit(uint64_t left, vr::VRTextureBounds_t left_bounds, uint64_t right, vr::VRTextureBounds_t right_bounds,
                Quat head = {}) {
        DirectModeApi::SubmitLayerPerEye_t eyes[2]{};
        eyes[0].hTexture = left;
        eyes[0].bounds = left_bounds;
        eyes[1].hTexture = right;
        eyes[1].bounds = right_bounds;
        const Vec3 columns[3] = {rotate(head, {1, 0, 0}), rotate(head, {0, 1, 0}), rotate(head, {0, 0, 1})};
        for (auto& eye : eyes) {
            for (int c = 0; c < 3; ++c) {
                eye.mHmdPose.m[0][c] = columns[c].x;
                eye.mHmdPose.m[1][c] = columns[c].y;
                eye.mHmdPose.m[2][c] = columns[c].z;
            }
        }
        frames->SubmitLayer(eyes);
    }

    void present() {
        frames->Present(0);
        frames->PostPresent(nullptr);
    }

    bool next(ipc::FrameReady& frame, int timeout_ms = 5000) {
        ipc::ToServer message;
        ipc::Fd fd;
        if (client->receive(message, fd, std::chrono::milliseconds(timeout_ms)) != ipc::Status::Ok) return false;
        const auto* ready = std::get_if<ipc::FrameReady>(&message);
        CHECK(ready != nullptr);
        if (ready) frame = *ready;
        return ready != nullptr;
    }

    Color pixel(uint32_t slot, uint32_t x, uint32_t y) const {
        Color c;
        std::memcpy(c.data(), memory->slot(slot).data() + y * memory->layout().stride + x * 4, 4);
        return c;
    }
};

constexpr vr::VRTextureBounds_t kFull{0, 0, 1, 1};

void check_color(const char* what, uint32_t x, uint32_t y, Color got, std::array<double, 4> wanted, double tolerance) {
    for (int i = 0; i < 4; ++i) {
        if (std::fabs(got[i] - wanted[i]) <= tolerance) continue;
        test::fail(__FILE__, __LINE__,
                   std::string(what) + " at " + std::to_string(x) + "," + std::to_string(y) + " channel " +
                       std::to_string(i) + ": " + std::to_string(got[i]) + ", expected " + std::to_string(wanted[i]));
        return;
    }
}

}  // namespace

TEST(two_layers_with_bounds_and_flips) {
    Session s;
    // The scene: one texture per eye, the right one upside down like OpenGL's.
    const auto left = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    const auto right = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    const auto scene = [](uint32_t x, uint32_t y, uint8_t eye) {
        return Color{static_cast<uint8_t>(x * 4), static_cast<uint8_t>(y * 5), static_cast<uint8_t>(eye * 200 + 20), 0};
    };
    s.resources->paint(left.rSharedTextureHandles[1], [&](uint32_t x, uint32_t y) { return scene(x, y, 0); });
    s.resources->paint(right.rSharedTextureHandles[1],
                       [&](uint32_t x, uint32_t y) { return scene(x, kHeight - 1 - y, 1); });
    // The overlay: both eyes in one texture, blue and red swapped. Its upper half is clear, the lower one half covered.
    const auto overlay = s.create(kWidth * 2, kHeight, VK_FORMAT_B8G8R8A8_UNORM);
    s.resources->paint(overlay.rSharedTextureHandles[2], [&](uint32_t x, uint32_t y) {
        if (y < kHeight / 2) return Color{0, 0, 0, 0};
        return x < kWidth ? Color{0, 0, 100, 128} : Color{100, 0, 0, 128};
    });

    const Quat head = from_axis_angle({0.2f, 1, 0}, 0.7f);
    const uint64_t before = now_ns();
    s.submit(left.rSharedTextureHandles[1], kFull, right.rSharedTextureHandles[1], {0, 1, 1, 0}, head);
    s.submit(overlay.rSharedTextureHandles[2], {0, 0, 0.5f, 1}, overlay.rSharedTextureHandles[2], {0.5f, 0, 1, 1});
    s.present();
    ipc::FrameReady frame;
    CHECK(s.next(frame));
    CHECK(frame.present_time_ns >= before && frame.present_time_ns <= now_ns());
    CHECK_NEAR(frame.head_orientation.y, head.y, 1e-5);
    CHECK_NEAR(frame.head_orientation.x, head.x, 1e-5);

    for (uint32_t y = 0; y < kHeight; ++y) {
        for (uint32_t x = 0; x < kWidth * 2; ++x) {
            const uint8_t eye = x >= kWidth;
            const Color below = scene(x % kWidth, y, eye);
            std::array<double, 4> wanted{};
            for (int i = 0; i < 3; ++i) {
                wanted[i] = below[i];
                if (y < kHeight / 2) continue;
                const double over = i == (eye ? 2 : 0) ? 100 : 0;
                wanted[i] = to_srgb(to_linear(over) + to_linear(below[i]) * (1 - 128.0 / 255));
            }
            wanted[3] = 255;
            check_color(eye ? "right eye" : "left eye", x, y, s.pixel(frame.slot, x, y), wanted, 1.5);
        }
    }
}

TEST(part_of_a_texture_is_stretched_without_bleeding) {
    Session s;
    // Red and green halves next to each other; each eye must see only its own colour, up to the edge.
    const auto set = s.create(32, 16, VK_FORMAT_R8G8B8A8_SRGB);
    s.resources->paint(set.rSharedTextureHandles[0],
                       [](uint32_t x, uint32_t) { return x < 16 ? Color{255, 0, 0, 255} : Color{0, 255, 0, 255}; });
    s.submit(set.rSharedTextureHandles[0], {0, 0, 0.5f, 1}, set.rSharedTextureHandles[0], {0.5f, 0, 1, 1});
    s.present();
    ipc::FrameReady frame;
    CHECK(s.next(frame));
    for (const uint32_t x : {0u, kWidth - 1}) {
        check_color("left", x, 0, s.pixel(frame.slot, x, 0), {255, 0, 0, 255}, 0.5);
        check_color("right", kWidth + x, kHeight - 1, s.pixel(frame.slot, kWidth + x, kHeight - 1), {0, 255, 0, 255},
                    0.5);
    }
}

TEST(frames_are_dropped_while_the_client_is_busy) {
    Session s;
    const auto set = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    s.resources->paint(set.rSharedTextureHandles[0], [](uint32_t, uint32_t) { return Color{1, 2, 3, 255}; });
    const uint64_t texture = set.rSharedTextureHandles[0];
    std::vector<ipc::FrameReady> got;
    for (uint32_t i = 0; i < ipc::kFrameSlots; ++i) {
        s.submit(texture, kFull, texture, kFull);
        s.present();
        ipc::FrameReady frame;
        CHECK(s.next(frame));
        for (const auto& earlier : got) CHECK(earlier.slot != frame.slot);
        got.push_back(frame);
    }
    s.submit(texture, kFull, texture, kFull);
    s.present();
    ipc::FrameReady frame;
    CHECK(!s.next(frame, 200));
    s.client->send(ipc::FrameDone{999});  // no such slot
    s.client->send(ipc::FrameDone{got[1].slot});
    std::this_thread::sleep_for(std::chrono::milliseconds(50));
    s.submit(texture, kFull, texture, kFull);
    s.present();
    CHECK(s.next(frame) && frame.slot == got[1].slot);
}

TEST(destroyed_textures_are_skipped) {
    Session s;
    const auto scene = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB, 1);
    const auto overlay = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB, 2);
    const auto depth = s.create(kWidth, kHeight, VK_FORMAT_D32_SFLOAT, 1);
    s.resources->paint(scene.rSharedTextureHandles[0], [](uint32_t, uint32_t) { return Color{50, 60, 70, 255}; });
    const auto submit = [&](uint64_t a, uint64_t b) {
        s.submit(a, kFull, a, kFull);
        s.submit(b, kFull, b, kFull);
        s.present();
    };
    s.frames->DestroySwapTextureSet(overlay.rSharedTextureHandles[2]);  // any of its handles
    submit(scene.rSharedTextureHandles[0], overlay.rSharedTextureHandles[0]);
    ipc::FrameReady frame;
    CHECK(s.next(frame));  // the scene is still good
    check_color("scene", 5, 5, s.pixel(frame.slot, 5, 5), {50, 60, 70, 255}, 0.5);

    s.submit(scene.rSharedTextureHandles[0], {0, 0, 0, 0}, scene.rSharedTextureHandles[0], kFull);  // nothing to show
    s.present();
    CHECK(!s.next(frame, 100));
    s.frames->DestroyAllSwapTextureSets(1);
    CHECK(s.resources->alive() == 0);
    submit(scene.rSharedTextureHandles[0], depth.rSharedTextureHandles[0]);
    CHECK(!s.next(frame, 100));
}

TEST(menus_are_shown_without_a_game) {
    Session s;
    const auto menu = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    s.resources->paint(menu.rSharedTextureHandles[0], [](uint32_t, uint32_t) { return Color{50, 60, 70, 255}; });
    const uint64_t texture = menu.rSharedTextureHandles[0];
    s.submit(0, {0, 0, 0, 0}, 0, {0, 0, 0, 0});
    s.submit(texture, kFull, texture, kFull);
    s.present();
    ipc::FrameReady frame;
    CHECK(s.next(frame));
    check_color("menu", 5, 5, s.pixel(frame.slot, 5, 5), {50, 60, 70, 255}, 0.5);
    s.submit(0, kFull, 0, kFull);
    s.present();
    CHECK(!s.next(frame, 100));
}

TEST(the_log_tells_why_the_picture_stops) {
    Session s;
    const auto set = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    for (const uint64_t texture : set.rSharedTextureHandles)
        s.resources->paint(texture, [](uint32_t, uint32_t) { return Color{1, 2, 3, 255}; });
    // SteamVR presents 60 times a second until the driver's log says this.
    const auto until = [&](const char* logged, auto texture) {
        const uint64_t deadline = now_ns() + 10'000'000'000;
        for (uint32_t i = 0; now_ns() < deadline; ++i) {
            if (s.server.logged(logged)) return true;
            s.submit(texture(i), kFull, texture(i), kFull);
            s.present();
            ipc::FrameReady frame;
            if (s.next(frame, 16)) s.client->send(ipc::FrameDone{frame.slot});
        }
        return false;
    };
    CHECK(until("Pictures flow", [&](uint32_t i) { return set.rSharedTextureHandles[i % 3]; }));
    CHECK(until("Picture stands still", [&](uint32_t) { return set.rSharedTextureHandles[0]; }));
    CHECK(until("names no texture", [](uint32_t) { return uint64_t{0}; }));
    std::this_thread::sleep_for(std::chrono::milliseconds(4500));
    CHECK(s.server.logged("SteamVR shows nothing"));
}

TEST(textures_of_others_are_skipped_and_left_alone) {
    Session s;
    vr::SharedTextureHandle_t other = 0;
    CHECK(s.resources->NewSharedVulkanImage(VK_FORMAT_R8G8B8A8_SRGB, kWidth, kHeight, true, false, false, false, true, 1,
                                            1, 0, driver::kSharedImageUsage, &other));
    s.submit(other, kFull, other, kFull);
    s.present();
    ipc::FrameReady frame;
    CHECK(!s.next(frame, 100));
    CHECK(s.resources->alive() == 1);  // looking at it took nothing away
    s.resources->UnrefResource(other);
    CHECK(s.resources->alive() == 0);  // and kept nothing
}

TEST(indices_rotate) {
    Session s;
    const auto a = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    const auto b = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    vr::SharedTextureHandle_t handles[2] = {a.rSharedTextureHandles[0], b.rSharedTextureHandles[0]};
    for (uint32_t i = 0; i < 6; ++i) {
        uint32_t indices[2] = {9, 9};
        s.frames->GetNextSwapTextureSetIndex(handles, &indices);
        CHECK(indices[0] == i % 3 && indices[1] == i % 3);
    }
    handles[1] = handles[0];  // both eyes in one set
    uint32_t indices[2] = {9, 9};
    s.frames->GetNextSwapTextureSetIndex(handles, &indices);
    CHECK(indices[0] == 0 && indices[1] == 0);
}

TEST(a_new_client_gets_frames_in_its_size) {
    Session s;
    const auto set = s.create(kWidth, kHeight, VK_FORMAT_R8G8B8A8_SRGB);
    s.resources->paint(set.rSharedTextureHandles[0], [](uint32_t, uint32_t) { return Color{10, 200, 30, 255}; });
    const uint64_t texture = set.rSharedTextureHandles[0];
    // SteamVR goes on presenting the whole time, as fast as it is allowed to.
    std::atomic<bool> stop{false};
    std::thread steamvr([&] {
        while (!stop) {
            s.submit(texture, kFull, texture, kFull);
            s.present();
        }
    });
    ipc::FrameReady frame;
    CHECK(s.next(frame));
    for (const uint32_t width : {100u, 30u}) {
        s.client = nullptr;
        s.connect(width, 20);
        for (int i = 0; i < 5; ++i) {
            CHECK(s.next(frame));
            check_color("frame", width * 2 - 1, 19, s.pixel(frame.slot, width * 2 - 1, 19), {10, 200, 30, 255}, 1);
            s.client->send(ipc::FrameDone{frame.slot});
        }
    }
    s.frames->DestroySwapTextureSet(texture);  // in the middle of it
    CHECK(s.resources->alive() == 0);
    stop = true;
    steamvr.join();
}

int main() {
    if (!FakeResources::create()) {
        std::printf("skipped: no Vulkan device\n");
        return 77;
    }
    return run_all();
}
