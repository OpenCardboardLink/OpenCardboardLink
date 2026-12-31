#pragma once

#include <array>
#include <cstdint>
#include <memory>
#include <span>
#include <string>
#include <vector>

#include "ocl/hand.h"

namespace ocl::joycon {

struct FoundJoyCon {
    std::string path;
    Hand hand = Hand::Left;
};

/** An open Joy-Con. Reads and writes whole reports and never waits. */
class Port {
public:
    virtual ~Port() = default;
    /** Size of the report, 0 if there is none now, -1 if the Joy-Con is gone. */
    virtual int read(std::span<uint8_t> buffer) = 0;
    /** False if the report was lost. */
    virtual bool write(std::span<const uint8_t> report) = 0;
};

/** Where Joy-Cons come from. Only wake() may be called by another thread than the others. */
class Bus {
public:
    virtual ~Bus() = default;
    virtual std::vector<FoundJoyCon> scan() = 0;
    /** Null and what is wrong, to be read after "found, but". */
    virtual std::unique_ptr<Port> open(const std::string& path, std::string& problem) = 0;
    /** Until one of these ports (null ones do not count) has something to read or is gone, wake() is called, or time is up. */
    virtual void wait(const std::array<Port*, 2>& ports, int timeout_ms) = 0;
    virtual void wake() = 0;
};

/** The Joy-Cons that this PC's Bluetooth knows. */
std::unique_ptr<Bus> make_bus();

}  // namespace ocl::joycon
