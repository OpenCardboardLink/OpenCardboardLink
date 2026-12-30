#include "sender.h"

#include <algorithm>

#include "ocl/clock.h"

namespace ocl::server {

using namespace protocol;

Sender::Sender(Transport& transport, std::chrono::milliseconds write_timeout)
    : transport_(transport), write_timeout_(write_timeout), thread_([this] { run(); }) {}

Sender::~Sender() { stop(); }

bool Sender::send(Message message) {
    const std::lock_guard lock(mutex_);
    if (stopped_ || finishing_) return false;
    if (control_.size() >= kMaxControl) {
        const bool harmless = std::holds_alternative<Ping>(message) || std::holds_alternative<Pong>(message) ||
                              std::holds_alternative<ControllerHaptic>(message);
        if (!harmless) {
            stopped_ = true;
            failure_ = Transport::Status::Timeout;
            changed_.notify_all();
        }
        return false;
    }
    control_.push_back(std::move(message));
    changed_.notify_all();
    return true;
}

bool Sender::send_frame(Frame frame) {
    const std::lock_guard lock(mutex_);
    if (stopped_ || finishing_ || frame_busy_ || frame.data.empty()) return false;
    next_frame_ = std::move(frame);
    frame_queued_at_ = now_ns();
    frame_busy_ = true;
    changed_.notify_all();
    return true;
}

std::optional<Transport::Status> Sender::failure() const {
    const std::lock_guard lock(mutex_);
    return failure_;
}

void Sender::finish(DisconnectReason reason, std::chrono::milliseconds timeout) {
    {
        std::unique_lock lock(mutex_);
        if (!stopped_) {
            control_.push_back(Disconnect{reason});
            finishing_ = true;
            changed_.notify_all();
            changed_.wait_for(lock, timeout, [&] { return stopped_; });
        }
    }
    stop();
}

void Sender::stop() {
    {
        const std::lock_guard lock(mutex_);
        stopped_ = true;
        changed_.notify_all();
    }
    if (!thread_.joinable()) return;  // after finish() the transport may be gone
    transport_.close();               // wakes a write in progress
    thread_.join();
}

bool Sender::write(TransferWriter& writer) {
    const auto status = transport_.write(writer.finish(now_ns()), write_timeout_);
    writer.clear();
    if (status == Transport::Status::Ok) return true;
    const std::lock_guard lock(mutex_);
    if (!failure_) failure_ = status;
    stopped_ = true;
    changed_.notify_all();
    return false;
}

void Sender::run() {
    TransferWriter writer;
    std::optional<Frame> frame;  // being sent
    uint32_t offset = 0;
    uint64_t queued_at = 0;
    for (;;) {
        {
            std::unique_lock lock(mutex_);
            changed_.wait(lock, [&] {
                return stopped_ || finishing_ || !control_.empty() || frame.has_value() || next_frame_.has_value();
            });
            if (stopped_) return;
            while (!control_.empty()) {
                const uint64_t now = now_ns();
                if (auto* ping = std::get_if<Ping>(&control_.front())) ping->sent_ns = now;
                if (auto* pong = std::get_if<Pong>(&control_.front())) pong->sent_ns = now;
                if (!writer.add(control_.front(), now)) break;  // every control message fits into an empty transfer
                control_.pop_front();
            }
            if (writer.empty()) {
                if (finishing_) {
                    stopped_ = true;
                    changed_.notify_all();
                    return;
                }
                if (!frame) {
                    frame = std::move(next_frame_);
                    next_frame_.reset();
                    queued_at = frame_queued_at_;
                    offset = 0;
                }
            }
        }
        if (!writer.empty()) {
            if (!write(writer)) return;
            continue;
        }

        if (frame->config) {
            writer.add(*frame->config, now_ns());
            frame->config.reset();
            if (!write(writer)) return;
            continue;
        }
        const auto size = static_cast<uint32_t>(frame->data.size());
        VideoFrame piece;
        piece.stream = frame->stream;
        piece.frame = frame->frame;
        piece.frame_size = size;
        piece.offset = offset;
        piece.keyframe = frame->keyframe;
        piece.render_time_ns = frame->render_time_ns;
        piece.head_orientation = frame->head_orientation;
        piece.data =
            std::span<const uint8_t>(frame->data).subspan(offset, std::min<size_t>(max_piece(offset), size - offset));
        offset += static_cast<uint32_t>(piece.data.size());
        writer.add(piece, now_ns());
        if (!write(writer)) return;
        if (offset == size) {
            const auto on_sent = std::move(frame->on_sent);
            frame.reset();
            {
                const std::lock_guard lock(mutex_);
                frame_busy_ = false;
            }
            if (on_sent) on_sent(now_ns() - queued_at);  // without the lock: it may call send_frame()
        }
    }
}

}  // namespace ocl::server
