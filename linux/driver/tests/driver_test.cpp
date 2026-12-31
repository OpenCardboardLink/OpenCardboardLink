// Loads the built driver library into a fake vrserver and plays the PC client.
#include <fstream>
#include <sstream>
#include <thread>

#include "fake_vrserver.h"
#include "ocl/clock.h"
#include "ocl/hand.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::test;

namespace {

const std::string kName = "ocl.driver_test." + std::to_string(now_ns());

ipc::HmdConfig a_config() {
    ipc::HmdConfig c;
    c.eye_width = 640;
    c.eye_height = 720;
    c.refresh_hz = 60;
    c.ipd_m = 0.064f;
    c.fov[0] = {1.0f, 0.9f, 0.8f, 1.1f};
    c.fov[1] = {0.9f, 1.0f, 0.8f, 1.1f};
    return c;
}

/** The PC client's end. */
struct Client {
    std::unique_ptr<ipc::Listener> listener;
    std::unique_ptr<ipc::ServerEnd> end;

    Client() {
        std::string error;
        listener = ipc::Listener::open(error, kName);
        if (!listener) test::fail(__FILE__, __LINE__, error);
    }
    bool accept() {
        end = listener ? listener->accept(std::chrono::seconds(5)) : nullptr;
        return end != nullptr;
    }
    template <class T>
    bool wait_for(T& out, ipc::Fd* fd = nullptr) {
        for (;;) {
            ipc::ToServer message;
            ipc::Fd received;
            if (end->receive(message, received, std::chrono::seconds(5)) != ipc::Status::Ok) return false;
            if (const auto* m = std::get_if<T>(&message)) {
                out = *m;
                if (fd) *fd = std::move(received);
                return true;
            }
        }
    }
};

ipc::Tracking tracking() {
    ipc::Tracking t;
    t.head.tracked = true;
    t.head.pose.position = {0, 1.6f, 0};
    t.head.pose.orientation = from_yaw(0.5f);
    t.head.angular_velocity = {0, 1, 0};
    t.head.sample_time_ns = now_ns() - 3'000'000;
    for (auto& hand : t.hands) {
        hand.connected = hand.tracked = true;
        hand.sample_time_ns = now_ns();
    }
    return t;
}

constexpr const char* kPhone = "opencardboardlink_phone";
constexpr const char* kLeft = "opencardboardlink_left";
constexpr const char* kRight = "opencardboardlink_right";

/** Calls RunFrame like vrserver does until the condition holds. */
bool run_until(FakeVrServer& server, const std::function<bool()>& condition) {
    return eventually([&] {
        server.provider->RunFrame();
        return condition();
    });
}

}  // namespace

TEST(phone_present_from_the_start) {
    FakeVrServer server(kName);
    Client client;
    std::thread serving([&] {
        if (client.accept()) client.end->send(a_config());
    });
    CHECK(server.provider->Init(&server) == vr::VRInitError_None);
    serving.join();
    CHECK(server.device_count() == 1);  // in Init already
    const int phone = server.device(kPhone);
    CHECK(phone == 0);
    if (phone != 0) return;

    CHECK_NEAR(server.number(phone, vr::Prop_DisplayFrequency_Float), 60, 1e-6);
    CHECK_NEAR(server.number(phone, vr::Prop_UserIpdMeters_Float), 0.064, 1e-6);
    CHECK(!server.flag(phone, vr::Prop_IsOnDesktop_Bool));
#ifndef _WIN32
    CHECK(server.setting_was_set("enableLinuxVulkanAsync=false"));
#endif
    CHECK(server.render_width == 640 && server.render_height == 720);
    CHECK_NEAR(server.eyes[0].m[0][3], -0.032, 1e-6);
    CHECK_NEAR(server.eyes[1].m[0][3], 0.032, 1e-6);

    auto* display =
        static_cast<vr::IVRDisplayComponent*>(server.at(phone).driver->GetComponent(vr::IVRDisplayComponent_Version));
    CHECK(display != nullptr);
    CHECK(server.at(phone).driver->GetComponent(vr::IVRDriverDirectModeComponent_Version) != nullptr);
    CHECK(server.at(phone).driver->GetComponent("IVRVirtualDisplay_002") == nullptr);
    float left, right, top, bottom;
    display->GetProjectionRaw(vr::Eye_Left, &left, &right, &top, &bottom);
    CHECK_NEAR(left, -1.0, 1e-6);
    CHECK_NEAR(right, 0.9, 1e-6);
    CHECK_NEAR(top, -1.1, 1e-6);
    CHECK_NEAR(bottom, 0.8, 1e-6);
    uint32_t x, y, w, h;
    display->GetEyeOutputViewport(vr::Eye_Right, &x, &y, &w, &h);
    CHECK(x == 640 && y == 0 && w == 640 && h == 720);
    CHECK(!display->IsDisplayOnDesktop());

    // The frame memory comes with the configuration.
    ipc::FrameBuffers buffers;
    ipc::Fd fd;
    CHECK(client.wait_for(buffers, &fd));
    CHECK(buffers.width == 1280 && buffers.height == 720 && fd);
    CHECK(ipc::FrameMemory::map(buffers, std::move(fd)) != nullptr);

    // Poses pass without RunFrame.
    client.end->send(tracking());
    CHECK(eventually([&] { return server.pose(phone).poseIsValid; }));
    const auto pose = server.pose(phone);
    CHECK_NEAR(pose.vecPosition[1], 1.6, 1e-5);
    CHECK_NEAR(pose.qRotation.y, std::sin(0.25), 1e-5);
    CHECK_NEAR(pose.vecAngularVelocity[1], 1, 1e-6);
    CHECK(pose.poseTimeOffset <= -0.003 && pose.poseTimeOffset > -0.1);
    CHECK(eventually([&] { return server.vsyncs() > 5; }));

    // vrcompositor sets 90 Hz behind our back.
    server.set_float(phone, vr::Prop_DisplayFrequency_Float, 90);
    CHECK(run_until(server, [&] { return server.number(phone, vr::Prop_DisplayFrequency_Float) == 60; }));

    // Another configuration while running.
    auto changed = a_config();
    changed.ipd_m = 0.070f;
    changed.eye_width = 480;
    changed.refresh_hz = 50;
    client.end->send(changed);
    CHECK(run_until(server, [&] { return server.render_width == 480; }));
    CHECK_NEAR(server.eyes[1].m[0][3], 0.035, 1e-6);
    CHECK_NEAR(server.number(phone, vr::Prop_DisplayFrequency_Float), 50, 1e-6);
    CHECK(client.wait_for(buffers, &fd) && buffers.width == 960);

    // Nonsense changes nothing.
    changed.eye_width = 0;
    client.end->send(changed);
    CHECK(eventually([&] { return server.logged("makes no sense"); }));
    server.provider->RunFrame();
    CHECK(server.render_width == 480);

    server.provider->Cleanup();
}

TEST(controllers) {
    FakeVrServer server(kName);
    Client client;
    std::thread serving([&] {
        if (client.accept()) client.end->send(a_config());
    });
    server.provider->Init(&server);
    serving.join();

    auto t = tracking();
    t.hands[0].connected = false;
    client.end->send(t);
    CHECK(run_until(server, [&] { return server.device(kRight) >= 0; }));
    CHECK(server.device(kLeft) < 0);  // not before it is there once
    client.end->send(tracking());
    CHECK(run_until(server, [&] { return server.device(kLeft) >= 0; }));
    const int right = server.device(kRight), left = server.device(kLeft);
    if (right < 0 || left < 0) return;
    CHECK(server.text(right, vr::Prop_ControllerType_String) == "opencardboardlink_controller");
    CHECK(!server.flag(right, vr::Prop_DeviceProvidesBatteryStatus_Bool));

    // Every input the driver creates is in the profile, or no game could use it.
    std::stringstream profile;
    profile << std::ifstream(DRIVER_DIR "/resources/input/opencardboardlink_controller_profile.json").rdbuf();
    CHECK(server.components(right).size() == 13);
    for (const auto& path : server.components(right)) {
        const size_t slash = path.find('/', path.find('/', 1) + 1);
        CHECK(profile.str().find('"' + path.substr(0, slash) + '"') != std::string::npos);
    }

    t = tracking();
    t.hands[1].buttons = button::kA | button::kTrigger;
    t.hands[1].trigger = 1;
    t.hands[1].stick_x = -0.5f;
    t.hands[1].stick_y = 7;  // out of range
    t.hands[1].battery = 0.75f;
    t.hands[1].charging = true;
    client.end->send(t);
    CHECK(eventually([&] { return server.input(right, "/input/a/click") == 1; }));
    CHECK(eventually([&] { return server.flag(right, vr::Prop_DeviceIsCharging_Bool); }));
    CHECK(server.input(right, "/input/trigger/click") == 1);
    CHECK(server.input(right, "/input/trigger/value") == 1);
    CHECK(server.input(right, "/input/joystick/x") == -0.5f);
    CHECK(server.input(right, "/input/joystick/y") == 1);
    CHECK(!(server.input(right, "/input/b/click") == 1));
    CHECK(!(server.input(left, "/input/a/click") == 1));
    CHECK_NEAR(server.number(right, vr::Prop_DeviceBatteryPercentage_Float), 0.75, 1e-6);
    CHECK(server.pose(right).poseIsValid);

    server.vibrate(left, 0.2f, 160, 0.5f);
    server.vibrate(right, 0, 160, 0);  // nothing to feel
    server.vibrate(right, 0, 160, 1);
    server.provider->RunFrame();
    Haptic haptic;
    CHECK(client.wait_for(haptic) && haptic.hand == Hand::Left);
    CHECK_NEAR(haptic.duration_s, 0.2, 1e-6);
    CHECK_NEAR(haptic.frequency_hz, 160, 1e-3);
    CHECK_NEAR(haptic.amplitude, 0.5, 1e-6);
    CHECK(client.wait_for(haptic) && haptic.hand == Hand::Right && haptic.amplitude == 1);

    // A controller that goes away lets go of its buttons.
    t.hands[1] = {};
    client.end->send(t);
    CHECK(eventually([&] { return !server.pose(right).deviceIsConnected; }));
    CHECK(eventually([&] { return server.input(right, "/input/trigger/value") == 0; }));
    CHECK(server.input(right, "/input/a/click") == 0);
    CHECK(server.pose(left).deviceIsConnected);
    server.provider->Cleanup();
}

TEST(client_comes_late_and_restarts) {
    FakeVrServer server(kName);
    const uint64_t start = now_ns();
    CHECK(server.provider->Init(&server) == vr::VRInitError_None);
    CHECK(now_ns() - start < 1'500'000'000);  // nobody there, so SteamVR is not held up
    CHECK(server.logged("client is not running"));
    server.provider->RunFrame();
    CHECK(server.device_count() == 0);

    for (int round = 0; round < 2; ++round) {
        Client client;
        CHECK(client.accept());
        if (!client.end) return;
        client.end->send(a_config());
        ipc::FrameBuffers buffers;
        CHECK(client.wait_for(buffers));  // again on each connection
        CHECK(run_until(server, [&] {
            client.end->send(tracking());
            return server.device_count() == 3 && server.pose(0).poseIsValid;
        }));
        if (round == 0) {
            // The client lives, but the phone is quiet.
            CHECK(eventually([&] { return !server.pose(0).poseIsValid; }));
            client.end->send(tracking());
            CHECK(eventually([&] { return server.pose(0).poseIsValid; }));
        }
        client.end = nullptr;
        CHECK(eventually([&] { return !server.pose(0).poseIsValid; }));
        CHECK(server.pose(0).deviceIsConnected);
        CHECK(server.pose(0).result == vr::TrackingResult_Running_OutOfRange);
        CHECK(eventually([&] { return !server.pose(1).deviceIsConnected; }));
        CHECK(server.device_count() == 3);
    }

    const uint64_t stop = now_ns();
    server.provider->Cleanup();
    CHECK(now_ns() - stop < 1'000'000'000);
    CHECK(server.vsyncs() > 0);
}

TEST(another_headset_is_in_use) {
    FakeVrServer server(kName);
    server.accept_hmd = false;
    Client client;
    std::thread serving([&] {
        if (client.accept()) client.end->send(a_config());
    });
    server.provider->Init(&server);
    serving.join();
    CHECK(server.logged("another headset"));
    client.end->send(tracking());
    for (int i = 0; i < 20; ++i) {
        server.provider->RunFrame();
        std::this_thread::sleep_for(std::chrono::milliseconds(5));
    }
    CHECK(server.device_count() == 0);
    server.provider->Cleanup();
}

TEST(starts_again_after_cleanup) {
    FakeVrServer server(kName);
    for (int i = 0; i < 2; ++i) {
        Client client;
        std::thread serving([&] {
            if (client.accept()) client.end->send(a_config());
        });
        server.provider->Init(&server);
        serving.join();
        CHECK(server.device_count() == static_cast<size_t>(i) + 1);
        server.provider->Cleanup();
    }
}

TEST(no_shared_textures) {
    FakeVrServer server(kName);  // without a resource manager, like SteamVR before 2.5
    Client client;
    std::thread serving([&] {
        if (client.accept()) client.end->send(a_config());
    });
    server.provider->Init(&server);
    serving.join();
    auto* frames = static_cast<vr::IVRDriverDirectModeComponent*>(
        server.at(0).driver->GetComponent(vr::IVRDriverDirectModeComponent_Version));
    vr::IVRDriverDirectModeComponent::SwapTextureSetDesc_t desc{64, 64, 29, 1};
    vr::IVRDriverDirectModeComponent::SwapTextureSet_t set{};
    set.rSharedTextureHandles[0] = 5;
    frames->CreateSwapTextureSet(1, &desc, &set);
#ifndef _WIN32  // there the driver makes the textures by itself
    CHECK(set.rSharedTextureHandles[0] == 0);
    CHECK(server.logged("version 2.5"));
#endif
    vr::IVRDriverDirectModeComponent::SubmitLayerPerEye_t eyes[2]{};
    frames->SubmitLayer(eyes);
    frames->Present(0);
    frames->PostPresent(nullptr);
    client.end->send(tracking());
    CHECK(eventually([&] { return server.pose(0).poseIsValid; }));
    server.provider->Cleanup();
}

TEST_MAIN()
