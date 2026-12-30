#include "frame_sink.h"

#include "ocl/log.h"

namespace ocl::driver {

void FrameSink::connected(std::shared_ptr<ipc::DriverEnd> client) {
    std::lock_guard lock(mutex_);
    client_ = std::move(client);
    memory_ = nullptr;
}

void FrameSink::disconnected() {
    std::lock_guard lock(mutex_);
    client_ = nullptr;
    memory_ = nullptr;
}

bool FrameSink::configure(uint32_t width, uint32_t height) {
    std::lock_guard lock(mutex_);
    if (!client_) return false;
    if (memory_ && memory_->layout().width == width && memory_->layout().height == height) return true;
    memory_ = ipc::FrameMemory::create(width, height);
    busy_ = {};
    if (!memory_) {
        log("No memory for frames of %ux%u; there will be no picture", width, height);
        return true;  // tracking still works, so the connection is worth keeping
    }
    return client_->send(memory_->layout(), memory_->fd());
}

void FrameSink::done(uint32_t slot) {
    std::lock_guard lock(mutex_);
    if (slot < busy_.size()) busy_[slot] = false;
}

bool FrameSink::wanted() const {
    std::lock_guard lock(mutex_);
    return memory_ != nullptr;
}

std::optional<ipc::FrameBuffers> FrameSink::size() const {
    std::lock_guard lock(mutex_);
    if (!memory_) return std::nullopt;
    return memory_->layout();
}

std::optional<FrameSink::Lease> FrameSink::acquire() {
    std::lock_guard lock(mutex_);
    if (!memory_) return std::nullopt;
    for (uint32_t i = 0; i < busy_.size(); ++i) {
        if (busy_[i]) continue;
        busy_[i] = true;
        return Lease{memory_, i};
    }
    return std::nullopt;
}

bool FrameSink::publish(const Lease& lease, ipc::FrameReady frame) {
    std::lock_guard lock(mutex_);
    if (!client_ || lease.memory != memory_) return false;
    frame.slot = lease.slot;
    if (client_->send(frame)) return true;
    busy_[lease.slot] = false;
    return false;
}

void FrameSink::cancel(const Lease& lease) {
    std::lock_guard lock(mutex_);
    if (lease.memory == memory_) busy_[lease.slot] = false;
}

}  // namespace ocl::driver
