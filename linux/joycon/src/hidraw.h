#pragma once

#include <memory>
#include <string>
#include <vector>

#include "ocl/hand.h"

namespace ocl::joycon {

struct FoundJoyCon {
    std::string path;
    Hand hand = Hand::Left;
};

/** Where Joy-Cons come from. Tests replace it, with sockets in place of the device files. */
class Bus {
public:
    virtual ~Bus() = default;
    virtual std::vector<FoundJoyCon> scan() = 0;
    /** A nonblocking file descriptor the caller closes, or -errno. One read or write is one report. */
    virtual int open(const std::string& path) = 0;
};

/** The hand if a hidraw device's uevent text belongs to a Joy-Con on Bluetooth. */
bool is_joycon(const std::string& uevent, Hand& hand);

std::unique_ptr<Bus> make_hidraw_bus();

}  // namespace ocl::joycon
