#include "hidraw.h"

#include <fcntl.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <sstream>
#include <thread>

namespace ocl::joycon {

bool is_joycon(const std::string& uevent, Hand& hand) {
    std::istringstream lines(uevent);
    for (std::string line; std::getline(lines, line);) {
        unsigned bus = 0, vendor = 0, product = 0;
        if (std::sscanf(line.c_str(), "HID_ID=%x:%x:%x", &bus, &vendor, &product) != 3) continue;
        if (bus != 5 || vendor != 0x057E || (product != 0x2006 && product != 0x2007)) return false;
        hand = product == 0x2006 ? Hand::Left : Hand::Right;
        return true;
    }
    return false;
}

namespace {

class FdPort : public Port {
public:
    explicit FdPort(int fd) : fd_(fd) {}
    ~FdPort() override { ::close(fd_); }
    int fd() const { return fd_; }

    int read(std::span<uint8_t> buffer) override {
        for (;;) {
            const ssize_t size = ::read(fd_, buffer.data(), buffer.size());
            if (size > 0) return static_cast<int>(size);
            if (size < 0 && errno == EINTR) continue;
            return size < 0 && (errno == EAGAIN || errno == EWOULDBLOCK) ? 0 : -1;
        }
    }

    bool write(std::span<const uint8_t> report) override { return ::write(fd_, report.data(), report.size()) >= 0; }

private:
    const int fd_;
};

class HidrawBus : public FdBus {
public:
    std::vector<FoundJoyCon> scan() override {
        // Readable for everyone, so a Joy-Con is also found when its device file may not be opened.
        std::vector<FoundJoyCon> found;
        std::error_code error;
        std::filesystem::directory_iterator it("/sys/class/hidraw", error), end;
        while (!error && it != end) {
            std::ifstream file(it->path() / "device/uevent");
            const std::string text{std::istreambuf_iterator<char>(file), {}};
            FoundJoyCon joycon{"/dev/" + it->path().filename().string()};
            if (is_joycon(text, joycon.hand)) found.push_back(joycon);
            it.increment(error);
        }
        std::sort(found.begin(), found.end(), [](const auto& a, const auto& b) { return a.path < b.path; });
        return found;
    }

protected:
    int open_fd(const std::string& path) override {
        const int fd = ::open(path.c_str(), O_RDWR | O_NONBLOCK | O_CLOEXEC);
        return fd >= 0 ? fd : -errno;
    }
};

}  // namespace

FdBus::FdBus() : wake_(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)) {}

FdBus::~FdBus() {
    if (wake_ >= 0) ::close(wake_);
}

std::unique_ptr<Port> FdBus::open(const std::string& path, std::string& problem) {
    const int fd = open_fd(path);
    if (fd >= 0) return std::make_unique<FdPort>(fd);
    problem = fd == -EACCES || fd == -EPERM
                  ? "you have no permission to use " + path +
                        ". Install 71-opencardboardlink-joycon.rules in /etc/udev/rules.d, then reconnect it"
                  : path + " cannot be opened: " + std::strerror(-fd);
    return nullptr;
}

void FdBus::wait(const std::array<Port*, 2>& ports, int timeout_ms) {
    std::array<pollfd, 3> polled{{{wake_, POLLIN, 0}, {-1, POLLIN, 0}, {-1, POLLIN, 0}}};
    for (size_t i = 0; i < 2; ++i) {
        if (ports[i]) polled[i + 1].fd = static_cast<const FdPort*>(ports[i])->fd();
    }
    if (poll(polled.data(), polled.size(), timeout_ms) < 0 && errno != EINTR) {
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
    }
}

void FdBus::wake() {
    const uint64_t one = 1;
    (void)!::write(wake_, &one, sizeof one);
}

std::unique_ptr<Bus> make_bus() { return std::make_unique<HidrawBus>(); }

}  // namespace ocl::joycon
