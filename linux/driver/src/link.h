#pragma once

#include <condition_variable>
#include <memory>
#include <mutex>
#include <string>
#include <thread>

#include "ocl/ipc.h"

namespace ocl::driver {

/** What the PC client says. All calls come from the link's thread. */
class LinkListener {
public:
    virtual ~LinkListener() = default;
    virtual void on_connected(std::shared_ptr<ipc::DriverEnd> client) = 0;
    /** False ends the connection, to start again with a new one. */
    virtual bool on_config(const ipc::HmdConfig& config) = 0;
    virtual void on_tracking(const ipc::Tracking& tracking) = 0;
    /** The client is connected, but sent no tracking for a while. */
    virtual void on_tracking_stopped() = 0;
    virtual void on_frame_done(uint32_t slot) = 0;
    virtual void on_disconnected() = 0;
    /** The PC client is not running. Said once until it is there. */
    virtual void on_absent() = 0;
};

/** Keeps the connection to the PC client, on its own thread, until destroyed. */
class Link {
public:
    Link(LinkListener& listener, std::string name);
    ~Link();

    /** Any thread. False if there is no client. */
    bool send(const ipc::ToServer& message);

private:
    void run();
    void serve(ipc::DriverEnd& client);
    /** True if it is time to stop. */
    bool pause(std::chrono::milliseconds time);

    LinkListener& listener_;
    const std::string name_;
    std::mutex mutex_;
    std::condition_variable wake_;
    bool stopping_ = false;                   // guarded by mutex_
    std::shared_ptr<ipc::DriverEnd> client_;  // guarded by mutex_
    std::thread thread_;
};

}  // namespace ocl::driver
