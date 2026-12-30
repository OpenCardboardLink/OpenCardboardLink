#include "driver_link.h"

#include <algorithm>

#include "ocl/log.h"

namespace ocl::server {

using namespace std::chrono_literals;

namespace {

bool same(const ipc::HmdConfig& a, const ipc::HmdConfig& b) {
    const auto same_fov = [](const ipc::EyeFov& x, const ipc::EyeFov& y) {
        return x.left == y.left && x.right == y.right && x.top == y.top && x.bottom == y.bottom;
    };
    return a.eye_width == b.eye_width && a.eye_height == b.eye_height && a.refresh_hz == b.refresh_hz &&
           a.ipd_m == b.ipd_m && same_fov(a.fov[0], b.fov[0]) && same_fov(a.fov[1], b.fov[1]);
}

}  // namespace

void DriverLink::Slots::done(uint32_t slot, uint64_t of_buffers) {
    const std::lock_guard lock(mutex);
    if (!channel || of_buffers != buffers) return;  // the slot no longer exists
    if (!channel->send(ipc::FrameDone{slot}) && std::find(unsent.begin(), unsent.end(), slot) == unsent.end()) {
        unsent.push_back(slot);
    }
}

void DriverLink::Slots::retry() {
    const std::lock_guard lock(mutex);
    while (channel && !unsent.empty() && channel->send(ipc::FrameDone{unsent.back()})) unsent.pop_back();
}

DriverLink::DriverLink(std::unique_ptr<ipc::Listener> listener, OnPicture on_picture, OnHaptic on_haptic)
    : listener_(std::move(listener)), on_picture_(std::move(on_picture)), on_haptic_(std::move(on_haptic)) {}

DriverLink::~DriverLink() { stop(); }

void DriverLink::start() {
    thread_ = std::thread([this] { run(); });
}

void DriverLink::stop() {
    stopping_ = true;
    {
        const std::lock_guard lock(mutex_);
        if (channel_) channel_->close();
    }
    if (thread_.joinable()) thread_.join();
}

void DriverLink::send_hmd_locked() {
    if (channel_ && hmd_ && !hmd_sent_) hmd_sent_ = channel_->send(*hmd_);
}

void DriverLink::set_hmd(const ipc::HmdConfig& config) {
    const std::lock_guard lock(mutex_);
    if (hmd_ && same(*hmd_, config)) return;
    hmd_ = config;
    hmd_sent_ = false;
    send_hmd_locked();
}

void DriverLink::send_tracking(const ipc::Tracking& tracking) {
    const std::lock_guard lock(mutex_);
    if (channel_) channel_->send(tracking);  // a lost one is replaced 4 ms later
}

bool DriverLink::connected() const {
    const std::lock_guard lock(mutex_);
    return channel_ != nullptr;
}

void DriverLink::run() {
    while (!stopping_) {
        std::shared_ptr<ipc::ServerEnd> channel = listener_->accept(100ms);
        if (!channel) continue;
        {
            const std::lock_guard lock(mutex_);
            channel_ = channel;
            hmd_sent_ = false;
            send_hmd_locked();
            const std::lock_guard slots_lock(slots_->mutex);
            slots_->channel = channel;
            slots_->unsent.clear();
        }
        serve(*channel);
        {
            const std::lock_guard lock(mutex_);
            channel_.reset();
            const std::lock_guard slots_lock(slots_->mutex);
            slots_->channel.reset();
            slots_->unsent.clear();
            ++slots_->buffers;
        }
    }
}

void DriverLink::serve(ipc::ServerEnd& channel) {
    std::shared_ptr<ipc::FrameMemory> memory;
    uint64_t buffers = 0;
    while (!stopping_) {
        ipc::ToServer message;
        ipc::Fd fd;
        const auto status = channel.receive(message, fd, 20ms);
        if (status == ipc::Status::Closed) return;
        slots_->retry();
        {
            const std::lock_guard lock(mutex_);
            send_hmd_locked();
        }
        if (status == ipc::Status::Timeout) continue;

        if (const auto* layout = std::get_if<ipc::FrameBuffers>(&message)) {
            memory = ipc::FrameMemory::map(*layout, std::move(fd));
            if (!memory) {
                log("The SteamVR driver sent unusable picture buffers");
                return;
            }
            const std::lock_guard lock(slots_->mutex);
            buffers = ++slots_->buffers;
            slots_->unsent.clear();
        } else if (const auto* ready = std::get_if<ipc::FrameReady>(&message)) {
            if (!memory || ready->slot >= ipc::kFrameSlots) {
                log("The SteamVR driver sent a picture that does not exist");
                return;
            }
            Picture picture;
            picture.pixels = memory->slot(ready->slot);
            picture.width = memory->layout().width;
            picture.height = memory->layout().height;
            picture.stride = memory->layout().stride;
            picture.render_time_ns = ready->present_time_ns;
            picture.head_orientation = normalized(ready->head_orientation);
            // Also keeps the memory mapped until the last user is done.
            picture.hold = std::shared_ptr<void>(nullptr, [slots = slots_, memory, slot = ready->slot, buffers](void*) {
                slots->done(slot, buffers);
            });
            on_picture_(std::move(picture));
        } else if (const auto* haptic = std::get_if<Haptic>(&message)) {
            on_haptic_(*haptic);
        }
    }
}

}  // namespace ocl::server
