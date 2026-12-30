#include "hidraw.h"

#include <fcntl.h>

#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <sstream>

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

class HidrawBus : public Bus {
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

    int open(const std::string& path) override {
        const int fd = ::open(path.c_str(), O_RDWR | O_NONBLOCK | O_CLOEXEC);
        return fd >= 0 ? fd : -errno;
    }
};

}  // namespace

std::unique_ptr<Bus> make_hidraw_bus() { return std::make_unique<HidrawBus>(); }

}  // namespace ocl::joycon
