#pragma once

#include "bus.h"

namespace ocl::joycon {

/** A bus whose Joy-Cons are file descriptors that poll() takes. Tests use it with sockets in place of device files. */
class FdBus : public Bus {
public:
    FdBus();
    ~FdBus() override;
    std::unique_ptr<Port> open(const std::string& path, std::string& problem) override;
    void wait(const std::array<Port*, 2>& ports, int timeout_ms) override;
    void wake() override;

protected:
    /** A nonblocking file descriptor the caller closes, or -errno. One read or write is one report. */
    virtual int open_fd(const std::string& path) = 0;

private:
    const int wake_;
};

}  // namespace ocl::joycon
