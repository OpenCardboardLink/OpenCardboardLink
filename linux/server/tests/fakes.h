#pragma once

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <vector>

#include "ocl/clock.h"
#include "ocl/protocol.h"
#include "ocl/transport.h"
#include "ocl/video_encoder.h"
#include "session.h"

namespace ocl::server::fakes {

using namespace std::chrono_literals;

/** Waits for something another thread does. The limit is only reached when the test fails. */
inline bool eventually(const std::function<bool()>& condition, std::chrono::milliseconds limit = 5s) {
    const auto end = std::chrono::steady_clock::now() + limit;
    while (!condition()) {
        if (std::chrono::steady_clock::now() > end) return false;
        std::this_thread::sleep_for(1ms);
    }
    return true;
}

/** Both directions of a connection in memory. The test plays the phone. */
class Pipe {
public:
    /** What the PC wrote, transfer by transfer. */
    struct Wire {
        std::mutex mutex;
        std::condition_variable changed;
        std::deque<std::vector<uint8_t>> to_phone;
        std::deque<std::vector<uint8_t>> to_pc;
        size_t capacity = SIZE_MAX;  // transfers that fit before write() blocks
        bool closed = false;
    };
    const std::shared_ptr<Wire> wire = std::make_shared<Wire>();

    std::unique_ptr<Transport> pc_end() { return std::make_unique<End>(wire); }

    // The phone's side.

    void set_capacity(size_t transfers) {
        const std::lock_guard lock(wire->mutex);
        wire->capacity = transfers;
        wire->changed.notify_all();
    }

    void send(std::vector<uint8_t> bytes) {
        const std::lock_guard lock(wire->mutex);
        wire->to_pc.push_back(std::move(bytes));
        wire->changed.notify_all();
    }

    void send(const protocol::Message& message) {
        protocol::TransferWriter writer;
        writer.add(message, 0);
        const auto bytes = writer.finish(0);
        send(std::vector<uint8_t>(bytes.begin(), bytes.end()));
    }

    void close() {
        const std::lock_guard lock(wire->mutex);
        wire->closed = true;
        wire->changed.notify_all();
    }

    bool closed() const {
        const std::lock_guard lock(wire->mutex);
        return wire->closed;
    }

    std::optional<std::vector<uint8_t>> next_transfer(std::chrono::milliseconds limit = 3s) {
        std::unique_lock lock(wire->mutex);
        wire->changed.wait_for(lock, limit, [&] { return !wire->to_phone.empty() || wire->closed; });
        if (wire->to_phone.empty()) return std::nullopt;
        auto transfer = std::move(wire->to_phone.front());
        wire->to_phone.pop_front();
        wire->changed.notify_all();
        return transfer;
    }

    /** The next message of that type; others are skipped. VideoFrame::data is not valid. */
    template <class T>
    std::optional<T> expect(std::chrono::milliseconds limit = 3s) {
        const auto end = std::chrono::steady_clock::now() + limit;
        for (;;) {
            while (!messages_.empty()) {
                const protocol::Message message = std::move(messages_.front());
                messages_.pop_front();
                if (const auto* found = std::get_if<T>(&message)) return *found;
            }
            const auto left =
                std::chrono::duration_cast<std::chrono::milliseconds>(end - std::chrono::steady_clock::now());
            if (left <= 0ms) return std::nullopt;
            const auto transfer = next_transfer(left);
            if (!transfer) return std::nullopt;
            reader_.append(*transfer);
            while (const auto item = reader_.next()) {
                protocol::DecodeError error{};
                auto message = protocol::decode(item->header, item->payload, error);
                if (message) messages_.push_back(std::move(*message));
            }
        }
    }

private:
    class End : public Transport {
    public:
        explicit End(std::shared_ptr<Wire> w) : wire_(std::move(w)) {}
        ~End() override { close_wire(); }
        ReadResult read(std::span<uint8_t> buffer, std::chrono::milliseconds timeout) override {
            std::unique_lock lock(wire_->mutex);
            wire_->changed.wait_for(lock, timeout, [&] { return wire_->closed || !wire_->to_pc.empty(); });
            if (!wire_->to_pc.empty()) {
                const auto bytes = std::move(wire_->to_pc.front());
                wire_->to_pc.pop_front();
                std::copy(bytes.begin(), bytes.end(), buffer.begin());
                return {Status::Ok, bytes.size()};
            }
            return {wire_->closed ? Status::Closed : Status::Timeout, 0};
        }
        Status write(std::span<const uint8_t> transfer, std::chrono::milliseconds timeout) override {
            std::unique_lock lock(wire_->mutex);
            wire_->changed.wait_for(lock, timeout,
                                    [&] { return wire_->closed || wire_->to_phone.size() < wire_->capacity; });
            if (wire_->closed) return Status::Closed;
            if (wire_->to_phone.size() >= wire_->capacity) return Status::Timeout;
            wire_->to_phone.emplace_back(transfer.begin(), transfer.end());
            wire_->changed.notify_all();
            return Status::Ok;
        }
        void close() override { close_wire(); }

    private:
        void close_wire() {
            const std::lock_guard lock(wire_->mutex);
            wire_->closed = true;
            wire_->changed.notify_all();
        }
        const std::shared_ptr<Wire> wire_;
    };

    protocol::StreamReader reader_;
    std::deque<protocol::Message> messages_;
};

inline protocol::DeviceInfo note4() {
    protocol::DeviceInfo info;
    info.panel_width = info.max_video_width = 2560;
    info.panel_height = info.max_video_height = 1440;
    info.model = "Test phone";
    return info;
}

/** What the fake encoders of one test did. */
struct EncoderLog {
    std::mutex mutex;
    std::vector<VideoSettings> made;
    std::vector<bool> keyframes;  // whether each frame was asked to be one
    std::atomic<int> frames{0};
    std::atomic<bool> slow{false};      // encode() waits while this is set
    std::atomic<bool> broken{false};    // no encoder can be made
    std::atomic<bool> hardware_h265{false};
    std::atomic<size_t> frame_size{100};
};

class FakeEncoder : public VideoEncoder {
public:
    FakeEncoder(const VideoSettings& settings, std::shared_ptr<EncoderLog> l)
        : settings_(settings), log_(std::move(l)) {}
    bool encode(std::span<const uint8_t>, uint32_t, bool keyframe, EncodedFrame& out, std::string&) override {
        {
            const std::lock_guard lock(log_->mutex);
            log_->keyframes.push_back(keyframe);
        }
        ++log_->frames;
        while (log_->slow) std::this_thread::sleep_for(1ms);
        out.data.assign(log_->frame_size, 0x55);
        out.keyframe = keyframe;
        return true;
    }
    std::span<const uint8_t> codec_config() const override { return config_; }
    const VideoSettings& settings() const override { return settings_; }
    const char* name() const override { return "fake"; }

private:
    VideoSettings settings_;
    std::shared_ptr<EncoderLog> log_;
    std::vector<uint8_t> config_{0, 0, 0, 1, 0x67};
};

inline auto fake_factory(std::shared_ptr<EncoderLog> log) {
    return [log](const VideoSettings& settings, std::string& error) -> std::unique_ptr<VideoEncoder> {
        const std::lock_guard lock(log->mutex);
        const bool hardware = settings.backend == VideoBackend::Nvenc || settings.backend == VideoBackend::Vaapi;
        if (log->broken || (settings.codec == VideoCodec::H265 && !(hardware && log->hardware_h265))) {
            error = "no such encoder";
            return nullptr;
        }
        log->made.push_back(settings);
        return std::make_unique<FakeEncoder>(settings, log);
    };
}

}  // namespace ocl::server::fakes
