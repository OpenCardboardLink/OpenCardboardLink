#include <signal.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>

#include "ocl/clock.h"
#include "ocl/joycon.h"

namespace {

volatile sig_atomic_t interrupted = 0;

std::string names_of(uint32_t buttons) {
    static constexpr const char* kNames[] = {"A", "B", "System", "Menu", "Stick", "Trigger", "Grip"};
    std::string text;
    for (size_t i = 0; i < std::size(kNames); ++i) {
        if (buttons & 1u << i) text += (text.empty() ? "" : " ") + std::string(kNames[i]);
    }
    return text;
}

void print(const char* name, const ocl::HandState& h) {
    if (!h.connected) {
        std::printf("%s  not connected\n", name);
        return;
    }
    const ocl::Vec3 forward = rotate(h.pose.orientation, {0, 0, -1});
    const ocl::Vec3 right = rotate(h.pose.orientation, {1, 0, 0});
    const float degrees = 180 / ocl::kPi;
    std::printf("%s %s yaw %+4.0f pitch %+4.0f roll %+4.0f  hand %+.2f %+.2f %+.2f  stick %+.2f %+.2f  %s\n", name,
                h.tracked ? "tracked " : "no pose ", static_cast<double>(yaw_of(h.pose.orientation) * degrees),
                static_cast<double>(std::asin(std::clamp(forward.y, -1.0f, 1.0f)) * degrees),
                static_cast<double>(std::asin(std::clamp(right.y, -1.0f, 1.0f)) * degrees),
                static_cast<double>(h.pose.position.x), static_cast<double>(h.pose.position.y),
                static_cast<double>(h.pose.position.z), static_cast<double>(h.stick_x), static_cast<double>(h.stick_y),
                names_of(h.buttons).c_str());
}

}  // namespace

int main(int argc, char** argv) {
    if (argc > 1) {
        std::printf("Usage: %s\nShows what the Joy-Cons send, as if the head were at 1.6 m looking ahead.\n"
                    "Pulling a trigger vibrates that Joy-Con. Ctrl+C ends.\n", argv[0]);
        return std::strcmp(argv[1], "--help") == 0 ? 0 : 2;
    }
    struct sigaction action {};
    action.sa_handler = [](int) { interrupted = 1; };
    sigaction(SIGINT, &action, nullptr);
    sigaction(SIGTERM, &action, nullptr);

    const auto joycons = ocl::make_joycons(ocl::JoyConSettings{});
    joycons->set_head({{}, {0, 1.6f, 0}});
    bool pulled[2] = {};
    std::string status;
    while (!interrupted) {
        const std::string now = joycons->status();
        if (now != status) std::printf("%s\n", (status = now).c_str());
        const ocl::JoyConOutput out = joycons->sample(ocl::now_ns());
        for (size_t i = 0; i < 2; ++i) {
            const bool pull = out.hands[i].trigger > 0.5f;
            if (pull && !pulled[i]) joycons->rumble({static_cast<ocl::Hand>(i), 0.2f, 160, 0.6f});
            pulled[i] = pull;
        }
        if (out.hands[0].connected || out.hands[1].connected) {
            print("L", out.hands[0]);
            print("R", out.hands[1]);
            std::printf("body %+.2f %+.2f %+.2f\n", static_cast<double>(out.body_offset.x),
                        static_cast<double>(out.body_offset.y), static_cast<double>(out.body_offset.z));
        }
        std::fflush(stdout);
        std::this_thread::sleep_for(std::chrono::milliseconds(200));
    }
}
