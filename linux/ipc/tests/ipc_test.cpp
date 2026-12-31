#include "ocl/ipc.h"

#ifdef _WIN32
#include <windows.h>
#else
#include <unistd.h>
#endif

#include <thread>

#include "ocl/clock.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::ipc;
using namespace std::chrono_literals;

namespace {

struct Pair {
    std::unique_ptr<Listener> listener;
    std::unique_ptr<ServerEnd> server;
    std::unique_ptr<DriverEnd> driver;
};

std::string test_name() {
    static int count = 0;
    return "ocl-test." + std::to_string(now_ns()) + "." + std::to_string(count++);
}

Pair make_pair() {
    Pair p;
    std::string error;
    const std::string name = test_name();
    p.listener = Listener::open(error, name);
    std::thread t([&] { p.driver = connect(name); });
    p.server = p.listener->accept(2s);
    t.join();
    return p;
}

}  // namespace

TEST(no_client_means_no_connection) { CHECK(!connect(test_name())); }

TEST(only_one_client) {
#ifdef _WIN32  // Wine 9 lets several programs create the first instance of a pipe
    if (GetProcAddress(GetModuleHandleA("ntdll.dll"), "wine_get_version")) return;
#endif
    std::string error;
    const std::string name = test_name();
    const auto first = Listener::open(error, name);
    CHECK(first && !Listener::open(error, name));
    CHECK(error.find("already running") != std::string::npos);
}

TEST(messages_arrive_both_ways) {
    auto p = make_pair();
    CHECK(p.server && p.driver);
    Tracking tracking;
    tracking.head.pose.orientation = from_yaw(0.5f);
    tracking.hands[1].buttons = 3;
    CHECK(p.server->send(HmdConfig{1280, 1440}));
    CHECK(p.server->send(tracking));
    ToDriver in;
    Fd fd;
    CHECK(p.driver->receive(in, fd, 1s) == Status::Ok && std::get<HmdConfig>(in).eye_height == 1440);
    CHECK(p.driver->receive(in, fd, 1s) == Status::Ok && std::get<Tracking>(in).hands[1].buttons == 3);
    CHECK(p.driver->send(Haptic{Hand::Right, 0.1f, 160, 1}));
    ToServer out;
    CHECK(p.server->receive(out, fd, 1s) == Status::Ok && std::get<Haptic>(out).hand == Hand::Right);
    CHECK(p.server->receive(out, fd, 1ms) == Status::Timeout);
}

TEST(images_are_shared) {
    auto p = make_pair();
    auto memory = FrameMemory::create(640, 360);
    CHECK(p.driver->send(memory->layout(), memory->fd()));
    ToServer out;
    Fd fd;
    CHECK(p.server->receive(out, fd, 1s) == Status::Ok);
    const auto mapped = FrameMemory::map(std::get<FrameBuffers>(out), std::move(fd));
    CHECK(mapped != nullptr);
    memory->slot(2)[5] = 99;
    CHECK(mapped->slot(2)[5] == 99 && mapped->slot(1)[5] == 0);
}

TEST(wrong_image_layouts_are_refused) {
    const auto memory = FrameMemory::create(640, 360);
    auto copy = [&] {
#ifdef _WIN32
        HANDLE handle = nullptr;
        DuplicateHandle(GetCurrentProcess(), memory->fd(), GetCurrentProcess(), &handle, 0, FALSE, DUPLICATE_SAME_ACCESS);
        return Fd(handle);
#else
        return Fd(dup(memory->fd()));
#endif
    };
    FrameBuffers layout = memory->layout();
    CHECK(FrameMemory::map(layout, copy()) != nullptr);
    layout.slot_bytes *= 2;
    CHECK(!FrameMemory::map(layout, copy()));
    layout = memory->layout(), layout.stride = 4;
    CHECK(!FrameMemory::map(layout, copy()));
    layout = memory->layout(), layout.height = 0xFFFFFFFF;
    CHECK(!FrameMemory::map(layout, copy()));
    CHECK(!FrameMemory::map(memory->layout(), Fd()));
}

TEST(closing_wakes_the_reader_and_tells_the_other_end) {
    auto p = make_pair();
    std::thread t([&] {
        std::this_thread::sleep_for(20ms);
        p.server->close();
    });
    ToServer out;
    ToDriver in;
    Fd fd;
    CHECK(p.server->receive(out, fd, 5s) == Status::Closed);
    CHECK(p.driver->receive(in, fd, 1s) == Status::Closed);
    CHECK(!p.server->send(FrameDone{}));
    t.join();
}

TEST(a_reader_that_stops_does_not_block_the_sender) {
    auto p = make_pair();
    int sent = 0;
    while (sent < 100000 && p.server->send(Tracking{})) ++sent;
    CHECK(sent > 0 && sent < 100000);
}

TEST_MAIN()
