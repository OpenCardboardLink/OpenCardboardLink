#include "link.h"

#include "ocl/clock.h"

namespace ocl::driver {
namespace {

constexpr auto kRetry = std::chrono::milliseconds(250);
constexpr uint64_t kTrackingTimeoutNs = 500'000'000;

}  // namespace

Link::Link(LinkListener& listener, std::string name) : listener_(listener), name_(std::move(name)) {
    thread_ = std::thread([this] { run(); });
}

Link::~Link() {
    {
        std::lock_guard lock(mutex_);
        stopping_ = true;
        if (client_) client_->close();
    }
    wake_.notify_all();
    thread_.join();
}

bool Link::send(const ipc::ToServer& message) {
    std::lock_guard lock(mutex_);
    return client_ && client_->send(message);
}

bool Link::pause(std::chrono::milliseconds time) {
    std::unique_lock lock(mutex_);
    return wake_.wait_for(lock, time, [this] { return stopping_; });
}

void Link::run() {
    bool absent = false;
    do {
        std::shared_ptr<ipc::DriverEnd> client = ipc::connect(name_.empty() ? ipc::default_name() : name_);
        if (!client) {
            if (!absent) listener_.on_absent();
            absent = true;
            continue;
        }
        absent = false;
        {
            std::lock_guard lock(mutex_);
            if (stopping_) return;
            client_ = client;
        }
        listener_.on_connected(client);
        serve(*client);
        {
            std::lock_guard lock(mutex_);
            client_ = nullptr;
            if (stopping_) return;
        }
        listener_.on_disconnected();
    } while (!pause(kRetry));
}

void Link::serve(ipc::DriverEnd& client) {
    uint64_t last_tracking = now_ns();
    bool stopped = false;
    for (;;) {
        ipc::ToDriver message;
        ipc::Fd fd;
        const ipc::Status status = client.receive(message, fd, std::chrono::milliseconds(100));
        if (status == ipc::Status::Closed) return;
        if (status == ipc::Status::Ok) {
            if (const auto* config = std::get_if<ipc::HmdConfig>(&message)) {
                if (!listener_.on_config(*config)) return;
            } else if (const auto* tracking = std::get_if<ipc::Tracking>(&message)) {
                last_tracking = now_ns();
                stopped = false;
                listener_.on_tracking(*tracking);
            } else if (const auto* done = std::get_if<ipc::FrameDone>(&message)) {
                listener_.on_frame_done(done->slot);
            }
        }
        if (!stopped && now_ns() - last_tracking > kTrackingTimeoutNs) {
            stopped = true;
            listener_.on_tracking_stopped();
        }
    }
}

}  // namespace ocl::driver
