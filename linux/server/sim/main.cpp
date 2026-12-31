/**
 * Plays the phone for the PC client: ocl-phone-sim --port N, and then opencardboardlink --port N [--test-pattern].
 * Listens on 127.0.0.1 only. Ends with 1 if anything was wrong.
 *
 * Threads: main reads the socket. A sender thread writes poses and pings on time; all writes share one mutex.
 * With --wifi, a second connection carries the same bytes through TLS, on a thread of its own.
 * A decoder thread takes whole frames from a short queue and answers each one with VIDEO_STATS.
 */
#include <openssl/ssl.h>
#include <openssl/x509.h>

#include <algorithm>
#include <atomic>
#include <charconv>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <fstream>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#include "ocl/clock.h"
#include "ocl/log.h"
#include "ocl/posix.h"
#include "ocl/protocol.h"

#ifdef OCL_SIM_DECODES
extern "C" {
#include <libavcodec/avcodec.h>
}
#endif

using namespace ocl;
using namespace ocl::protocol;

namespace {

/** The phone's clock differs from the PC's, so that the PC has to convert. */
constexpr uint64_t kClockOffset = 987'654'321'000'000ULL;
constexpr float kYawAmplitude = 0.8f, kYawRate = 0.7f;  // radians, radians of phase per second

uint64_t phone_now() { return now_ns() + kClockOffset; }

struct Settings {
    uint16_t port = 0;
    double seconds = 0;  // 0: until the PC leaves or Ctrl+C
    uint16_t width = 2560, height = 1440;
    uint16_t fps = 60;
    bool h265 = false;
    bool controllers = false;
    double bandwidth = 0;  // MB/s, 0: unlimited
    uint32_t hold = 0;     // frames
    uint32_t min_frames = 1;
    bool wifi = false;
    uint16_t video_fps = 0;  // 0: as fast as the screen
    std::string save;
};

std::atomic<bool> g_stop{false};

float yaw_at(uint64_t t) {
    // The remainder keeps the precision of float.
    const double period = 2 * double(kPi) / double(kYawRate);
    return kYawAmplitude * static_cast<float>(std::sin(std::fmod(double(t) / 1e9, period) * double(kYawRate)));
}

/** Decodes and counts. Without libavcodec it only says so. */
class Decoder {
public:
    explicit Decoder(const VideoConfig& config) : width_(config.width), height_(config.height) {
#ifdef OCL_SIM_DECODES
        const AVCodec* codec = avcodec_find_decoder(config.codec == Codec::H264 ? AV_CODEC_ID_H264 : AV_CODEC_ID_HEVC);
        context_ = codec ? avcodec_alloc_context3(codec) : nullptr;
        if (!context_) return;
        context_->flags |= AV_CODEC_FLAG_LOW_DELAY;
        context_->thread_type = FF_THREAD_SLICE;
        context_->thread_count = 4;
        context_->err_recognition = AV_EF_EXPLODE;
        if (avcodec_open2(context_, codec, nullptr) < 0) avcodec_free_context(&context_);
        frame_ = av_frame_alloc();
        packet_ = av_packet_alloc();
#endif
    }
    ~Decoder() {
#ifdef OCL_SIM_DECODES
        avcodec_free_context(&context_);
        av_frame_free(&frame_);
        av_packet_free(&packet_);
#endif
    }
    Decoder(const Decoder&) = delete;
    Decoder& operator=(const Decoder&) = delete;

    bool available() const {
#ifdef OCL_SIM_DECODES
        return context_ != nullptr;
#else
        return false;
#endif
    }

    /** Whether exactly one picture of the right size came out. */
    bool decode([[maybe_unused]] const std::vector<uint8_t>& data) {
#ifdef OCL_SIM_DECODES
        std::vector<uint8_t> padded(data);
        padded.resize(data.size() + AV_INPUT_BUFFER_PADDING_SIZE);
        packet_->data = padded.data();
        packet_->size = static_cast<int>(data.size());
        if (avcodec_send_packet(context_, packet_) < 0) return false;
        int pictures = 0;
        while (avcodec_receive_frame(context_, frame_) == 0) {
            ++pictures;
            if (frame_->width != width_ || frame_->height != height_) return false;
        }
        return pictures == 1;
#else
        return true;
#endif
    }

private:
    int width_, height_;
#ifdef OCL_SIM_DECODES
    AVCodecContext* context_ = nullptr;
    AVFrame* frame_ = nullptr;
    AVPacket* packet_ = nullptr;
#endif
};

class Phone {
public:
    Phone(const Settings& settings, int socket) : settings_(settings), socket_(socket) {
        if (!settings_.save.empty()) save_.open(settings_.save, std::ios::binary);
    }

    /** Plays until time is up or the PC leaves. Returns the exit code. */
    int run() {
        std::thread decoder([this] { decode_loop(); });
        std::thread sender([this] { send_loop(); });
        const uint64_t begin = now_ns();
        const uint64_t end =
            settings_.seconds > 0 ? begin + static_cast<uint64_t>(settings_.seconds * 1e9) : UINT64_MAX;
        read_loop(end);
        done_ = true;
        sender.join();
        {
            const std::lock_guard lock(queue_mutex_);
            queue_changed_.notify_all();
        }
        decoder.join();
        if (!pc_left_) send(Disconnect{DisconnectReason::Closing});
        return report(static_cast<double>(now_ns() - begin) / 1e9);
    }

private:
    struct Received {
        FrameAssembler::Frame frame;
        uint64_t received_ns = 0;  // PC clock, which the simulator shares
    };
    struct QueueEntry {
        std::optional<VideoConfig> config;  // either this
        std::optional<Received> frame;      // or this
    };

    void problem(const std::string& text) {
        const std::lock_guard lock(problems_mutex_);
        if (problems_.size() < 20) problems_.push_back(text);
    }

    /** Several messages as one transfer. */
    void send(std::initializer_list<Message> messages) {
        const std::lock_guard lock(write_mutex_);
        for (const Message& m : messages) writer_.add(m, phone_now());
        auto rest = writer_.finish(phone_now());
        while (!rest.empty()) {
            const auto n = ::send(socket_, rest.data(), rest.size(), MSG_NOSIGNAL);
            if (n <= 0) break;  // the reader notices that the connection is gone
            rest = rest.subspan(static_cast<size_t>(n));
        }
        writer_.clear();
    }
    void send(const Message& message) { send({message}); }

    void send_loop() {
        uint64_t next = now_ns();
        for (uint32_t tick = 0; !done_ && !g_stop; ++tick) {
            if (greeted_) {
                const uint64_t now = now_ns();
                HeadPose pose;
                pose.sample_time_ns = phone_now();
                pose.orientation = from_yaw(yaw_at(now));
                pose.angular_velocity = {0, (yaw_at(now + 1'000'000) - yaw_at(now)) * 1000, 0};
                pose.tracked = true;
                send(pose);
                if (settings_.controllers && tick % 4 == 0) {
                    ControllerPose left, right;
                    left.sample_time_ns = right.sample_time_ns = pose.sample_time_ns;
                    right.hand = Hand::Right;
                    left.connected = right.connected = left.tracked = right.tracked = true;
                    left.orientation = right.orientation = pose.orientation;
                    left.battery_percent = right.battery_percent = 80;
                    send({left, right});
                }
                if (tick % 200 == 0) {
                    ++pings_;
                    send(Ping{phone_now()});
                }
            }
            next += 5'000'000;  // 200 Hz
            const uint64_t now = now_ns();
            if (next > now) std::this_thread::sleep_for(std::chrono::nanoseconds(next - now));
            else next = now;
        }
    }

    void read_loop(uint64_t end) {
        std::vector<uint8_t> buffer(16384);
        const uint64_t begin = now_ns();
        uint64_t total = 0, heard_at = begin;
        while (!g_stop && now_ns() < end) {
            if (settings_.bandwidth > 0) {
                // Not reading is what makes the PC's writes slow. USB does not save up unused time either.
                const double allowed_at = double(total) / (settings_.bandwidth * 1e6) * 1e9;
                const double at = double(now_ns() - begin);
                if (allowed_at > at)
                    std::this_thread::sleep_for(std::chrono::nanoseconds(static_cast<int64_t>(allowed_at - at)));
                else if (at - allowed_at > 5e6) total = static_cast<uint64_t>(at * settings_.bandwidth * 1e6 / 1e9);
            }
            pollfd p = posix::readable(socket_);
            if (poll(&p, 1, 100) <= 0) {
                if (greeted_ && now_ns() - heard_at > 3'000'000'000ULL) {
                    problem("the PC was silent for 3 seconds");
                    return;
                }
                continue;
            }
            const auto n = recv(socket_, buffer.data(), buffer.size(), 0);
            if (n <= 0) {
                problem("the PC closed the connection without DISCONNECT");
                pc_left_ = true;
                return;
            }
            heard_at = now_ns();
            total += static_cast<uint64_t>(n);
            bytes_ += static_cast<uint64_t>(n);
            reader_.append(std::span(buffer).first(static_cast<size_t>(n)));
            while (const auto item = reader_.next()) {
                handle(*item);
                if (pc_left_) return;
            }
            if (reader_.skipped_bytes() != 0) {
                problem("bytes that are not OCL Protocol");
                return;
            }
        }
    }

    void handle(const StreamReader::Item& item) {
        const uint64_t now = now_ns();
        DecodeError error{};
        const auto message = decode(item.header, item.payload, error);
        if (!message) {
            problem("a message of type " + std::to_string(item.header.type) + " that cannot be decoded");
            return;
        }
        if (item.header.sequence != next_sequence_++) problem("a message is missing: the sequence numbers have a gap");
        if (const auto* hello = std::get_if<Hello>(&*message)) {
            if (greeted_) return;  // sent again before our answer arrived
            session_ = hello->session;
            DeviceInfo info;
            info.panel_width = settings_.width, info.panel_height = settings_.height;
            info.refresh_mhz = settings_.fps * 1000u;
            info.codecs = kCodecH264 | (settings_.h265 ? kCodecH265 : 0);
            info.max_video_width = settings_.width, info.max_video_height = settings_.height;
            info.max_video_fps = settings_.video_fps != 0 ? settings_.video_fps : settings_.fps;
            info.fov = {Fov{0.9f, 0.8f, 0.9f, 0.9f}, Fov{0.8f, 0.9f, 0.9f, 0.9f}};
            info.model = "Galaxy Note 4 (simulated)";
            send({HelloAck{kVersion, HelloStatus::Ok, hello->session}, info, ModeChange{Mode::Streaming}});
            greeted_ = true;
            log("Handshake done");
        } else if (!greeted_) {
            problem("the PC sent something before HELLO");
        } else if (const auto* ping = std::get_if<Ping>(&*message)) {
            send(Pong{ping->sent_ns, now + kClockOffset, phone_now()});
        } else if (const auto* pong = std::get_if<Pong>(&*message)) {
            ++pongs_;
            const uint64_t took = phone_now() - pong->ping_sent_ns;
            longest_ping_ = std::max(longest_ping_, took);
        } else if (const auto* hmd = std::get_if<HmdConfig>(&*message)) {
            hmd_ = *hmd;
            log("HMD_CONFIG: %ux%u per eye, %.2f Hz", hmd->eye_width, hmd->eye_height, hmd->refresh_mhz / 1000.0);
            if (hmd->eye_width * 2 > settings_.width || hmd->eye_height > settings_.height)
                problem("the eyes are larger than the screen");
        } else if (const auto* status = std::get_if<AppStatus>(&*message)) {
            log("APP_STATUS %d: %s", static_cast<int>(status->state), status->text.c_str());
        } else if (std::holds_alternative<Disconnect>(*message)) {
            log("The PC disconnected");
            pc_left_ = true;
        } else if (const auto* config = std::get_if<VideoConfig>(&*message)) {
            log("VIDEO_CONFIG: stream %u, %s %ux%u at %u fps, %.1f Mbit/s", config->stream,
                config->codec == Codec::H264 ? "H.264" : "H.265", config->width, config->height, config->fps,
                config->bitrate_kbps / 1000.0);
            if (config->width > settings_.width || config->height > settings_.height)
                problem("the video is larger than the phone allows");
            if (config->codec == Codec::H265 && !settings_.h265) problem("H.265 for a phone that cannot decode it");
            if (config->codec_config.empty()) problem("VIDEO_CONFIG without parameter sets");
            stream_ = config->stream;
            first_of_stream_ = true;
            ++streams_;
            enqueue({*config, std::nullopt});
        } else if (const auto* piece = std::get_if<VideoFrame>(&*message)) {
            if (piece->stream != stream_ || stream_ == 0) problem("a frame of a stream without VIDEO_CONFIG");
            if (auto frame = assembler_.add(*piece)) frame_arrived(std::move(*frame), now);
        } else if (std::holds_alternative<ControllerHaptic>(*message)) {
            log("CONTROLLER_HAPTIC");
        }
    }

    void frame_arrived(FrameAssembler::Frame frame, uint64_t now) {
        if (first_of_stream_ && !frame.keyframe) problem("a stream that does not start with a keyframe");
        if (!first_of_stream_ && frame.frame != last_frame_ + 1) problem("a frame is missing");
        first_of_stream_ = false;
        last_frame_ = frame.frame;
        if (frame.render_time_ns > now) problem("a frame from the future");
        else latencies_.push_back(now - frame.render_time_ns);
        ++frames_;
        keyframes_ += frame.keyframe;
        video_bytes_ += frame.data.size();
        if (first_frame_at_ == 0) first_frame_at_ = now;
        last_frame_at_ = now;
        // How old was the head pose the frame was drawn with? The yaw says it, as long as it changes fast enough.
        const float yaw = yaw_of(frame.head_orientation);
        const float speed = (yaw_at(frame.render_time_ns) - yaw_at(frame.render_time_ns - 1'000'000)) * 1000;
        if (std::fabs(speed) > 0.2f) pose_ages_.push_back((yaw_at(frame.render_time_ns) - yaw) / speed * 1000);
        enqueue({std::nullopt, Received{std::move(frame), now}});
    }

    void enqueue(QueueEntry entry) {
        const std::lock_guard lock(queue_mutex_);
        queue_.push_back(std::move(entry));
        queue_peak_ = std::max(queue_peak_, queue_.size());
        // The PC must stop at eight unanswered frames at most, or start again after half a second.
        if (queue_.size() > 32) problem("the PC sends without waiting for VIDEO_STATS");
        queue_changed_.notify_all();
    }

    void decode_loop() {
        std::unique_ptr<Decoder> decoder;
        bool broken = false;
        std::deque<VideoStats> held;
        for (;;) {
            QueueEntry entry;
            {
                std::unique_lock lock(queue_mutex_);
                queue_changed_.wait(lock, [&] { return done_ || !queue_.empty(); });
                if (queue_.empty() || done_) return;
                entry = std::move(queue_.front());
                queue_.pop_front();
            }
            if (entry.config) {
                held.clear();  // the PC has given up on them
                decoder = std::make_unique<Decoder>(*entry.config);
                broken = false;
                if (save_) save_.write(reinterpret_cast<const char*>(entry.config->codec_config.data()),
                                       static_cast<std::streamsize>(entry.config->codec_config.size()));
                if (!entry.config->codec_config.empty()) first_data_ = entry.config->codec_config;
                continue;
            }
            Received& received = *entry.frame;
            if (save_) save_.write(reinterpret_cast<const char*>(received.frame.data.data()),
                                   static_cast<std::streamsize>(received.frame.data.size()));
            VideoStats stats;
            stats.stream = received.frame.stream;
            stats.frame = received.frame.frame;
            stats.received_ns = received.received_ns + kClockOffset;
            if (decoder && decoder->available()) {
                // As MediaCodec gets it: the parameter sets first, then the frames.
                std::vector<uint8_t> data = std::exchange(first_data_, {});
                data.insert(data.end(), received.frame.data.begin(), received.frame.data.end());
                if (broken && !received.frame.keyframe) {
                    ++dropped_;
                } else if (decoder->decode(data)) {
                    broken = false;
                    ++decoded_;
                    stats.decoded_ns = stats.displayed_ns = phone_now();
                    decode_ns_ += now_ns() - received.received_ns;
                } else {
                    problem("frame " + std::to_string(stats.frame) + " does not decode");
                    broken = true;
                    ++dropped_;
                    send(VideoRequest{stats.stream, stats.frame});
                }
            }
            held.push_back(stats);
            if (held.size() <= settings_.hold) continue;
            stats = held.front();
            held.pop_front();
            if (stats.decoded_ns != 0) stats.decoded_ns = stats.displayed_ns = phone_now();
            stats.dropped_total = dropped_;
            send(stats);
        }
    }

    int report(double seconds) {
        if (!greeted_) problem("no PC client came");
        else if (!hmd_) problem("no HMD_CONFIG came");
        if (frames_ < settings_.min_frames) {
            problem("only " + std::to_string(frames_) + " frames came, expected at least " +
                    std::to_string(settings_.min_frames));
        }
        if (assembler_.dropped() != 0) problem("frames came incomplete");
        if (greeted_ && pings_ > 1 && pongs_ == 0) problem("the PC did not answer PING");
        if (!settings_.save.empty() && !save_.good()) problem("cannot write " + settings_.save);
        const auto part = [](auto& values, double share) {
            if (values.empty()) return 0.0;
            std::sort(values.begin(), values.end());
            return static_cast<double>(values[static_cast<size_t>(double(values.size() - 1) * share)]);
        };
        const double video_seconds = static_cast<double>(last_frame_at_ - first_frame_at_) / 1e9;
        log("%u frames (%u keyframes, %u streams) in %.1f s: %.1f fps, %.1f Mbit/s of video, %.2f MB/s in all", frames_,
            keyframes_, streams_, seconds, video_seconds > 0 ? (frames_ - 1) / video_seconds : 0.0,
            video_seconds > 0 ? double(video_bytes_) * 8 / 1e6 / video_seconds : 0.0, double(bytes_) / 1e6 / seconds);
        log("Rendering to arrival: median %.1f ms, 95 %% under %.1f ms. Pose when rendered: median %.1f ms old",
            part(latencies_, 0.5) / 1e6, part(latencies_, 0.95) / 1e6, part(pose_ages_, 0.5));
        log("%u of %u PINGs answered, the slowest after %.1f ms", pongs_, pings_.load(), double(longest_ping_) / 1e6);
#ifdef OCL_SIM_DECODES
        if (decoded_ > 0)
            log("%u frames decoded, %.1f ms after arrival on average; %u dropped", decoded_,
                double(decode_ns_) / decoded_ / 1e6, dropped_);
        if (frames_ > 0 && decoded_ == 0) problem("no frame was decoded");
#else
        log("Built without libavcodec: the video was not decoded");
#endif
        for (const auto& p : problems_) log("PROBLEM: %s", p.c_str());
        log(problems_.empty() ? "Everything as expected" : "Something is wrong");
        return problems_.empty() ? 0 : 1;
    }

    const Settings settings_;
    const int socket_;
    std::ofstream save_;
    std::atomic<bool> done_{false}, greeted_{false};
    std::atomic<uint32_t> pings_{0};

    std::mutex write_mutex_;
    TransferWriter writer_;
    std::mutex problems_mutex_;
    std::vector<std::string> problems_;
    std::mutex queue_mutex_;
    std::condition_variable queue_changed_;
    std::deque<QueueEntry> queue_;
    size_t queue_peak_ = 0;

    // Reader thread, and report() at the end.
    StreamReader reader_;
    FrameAssembler assembler_;
    std::optional<HmdConfig> hmd_;
    bool pc_left_ = false, first_of_stream_ = false;
    uint32_t session_ = 0, next_sequence_ = 0, stream_ = 0, last_frame_ = 0;
    uint32_t frames_ = 0, keyframes_ = 0, streams_ = 0, pongs_ = 0;
    uint64_t bytes_ = 0, video_bytes_ = 0, first_frame_at_ = 0, last_frame_at_ = 0, longest_ping_ = 0;
    std::vector<uint64_t> latencies_;
    std::vector<float> pose_ages_;  // ms

    // Decoder thread, and report() at the end.
    std::vector<uint8_t> first_data_;
    uint32_t decoded_ = 0, dropped_ = 0;
    uint64_t decode_ns_ = 0;
};

class Socket {
public:
    explicit Socket(int fd) : fd_(fd) {}
    ~Socket() {
        if (fd_ >= 0) posix::close_socket(fd_);
    }
    Socket(const Socket&) = delete;
    Socket& operator=(const Socket&) = delete;
    int get() const { return fd_; }

private:
    const int fd_;
};

int connect_to(uint16_t port) {
    const int fd = static_cast<int>(socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0));
    const int on = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(port);
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (connect(fd, reinterpret_cast<const sockaddr*>(&address), sizeof address) == 0) return fd;
    posix::close_socket(fd);
    return -1;
}

/** Asks for a key as the phone does over the cable. */
std::optional<WifiOffer> pair_over(int socket) {
    TransferWriter writer;
    const auto send_all = [&](std::initializer_list<Message> messages) {
        for (const Message& m : messages) writer.add(m, phone_now());
        const auto bytes = writer.finish(phone_now());
        const bool sent = send(socket, bytes.data(), bytes.size(), MSG_NOSIGNAL) == static_cast<int>(bytes.size());
        writer.clear();
        return sent;
    };
    StreamReader reader;
    std::vector<uint8_t> buffer(16384);
    bool greeted = false;
    for (const uint64_t end = now_ns() + 10'000'000'000ULL; now_ns() < end && !g_stop;) {
        pollfd p = posix::readable(socket);
        if (poll(&p, 1, 100) <= 0) continue;
        const auto n = recv(socket, buffer.data(), buffer.size(), 0);
        if (n <= 0) return std::nullopt;
        reader.append(std::span(buffer).first(static_cast<size_t>(n)));
        while (const auto item = reader.next()) {
            DecodeError error{};
            const auto message = decode(item->header, item->payload, error);
            if (!message) return std::nullopt;
            if (const auto* hello = std::get_if<Hello>(&*message); hello && !greeted) {
                DeviceInfo info;
                info.panel_width = info.max_video_width = 2560, info.panel_height = info.max_video_height = 1440;
                info.model = "Galaxy Note 4 (simulated)";
                greeted = send_all({HelloAck{kVersion, HelloStatus::Ok, hello->session}, info, ModeChange{}, WifiRequest{}});
            } else if (const auto* offer = std::get_if<WifiOffer>(&*message)) {
                send_all({Disconnect{DisconnectReason::UserRequest}});
                return *offer;
            }
        }
    }
    return std::nullopt;
}

/** The phone's end of a Wi-Fi connection. socket() carries what goes through it, unencrypted. */
class Radio {
public:
    explicit Radio(const WifiOffer& offer) : context_(SSL_CTX_new(TLS_client_method())) {
        fd_ = connect_to(offer.port);
        ssl_ = SSL_new(context_);
        if (fd_ < 0 || !ssl_ || SSL_set_fd(ssl_, fd_) != 1 || SSL_connect(ssl_) != 1) return;
        Sha256 fingerprint{};
        X509* certificate = SSL_get1_peer_certificate(ssl_);
        if (certificate) X509_digest(certificate, EVP_sha256(), fingerprint.data(), nullptr);
        X509_free(certificate);
        if (fingerprint != offer.certificate) return;
        TransferWriter writer;
        writer.add(WifiLogin{offer.key}, phone_now());
        const auto login = writer.finish(phone_now());
        if (SSL_write(ssl_, login.data(), static_cast<int>(login.size())) <= 0) return;
        int pair[2];
        if (!posix::socket_pair(pair)) return;
        near_ = pair[0], far_ = pair[1];
        thread_ = std::thread([this] { carry(); });
    }
    ~Radio() {
        if (near_ >= 0) shutdown(near_, SHUT_WR);  // carry() still sends what is on its way
        if (thread_.joinable()) thread_.join();
        SSL_free(ssl_);
        SSL_CTX_free(context_);
        for (const int fd : {fd_, near_, far_})
            if (fd >= 0) posix::close_socket(fd);
    }
    Radio(const Radio&) = delete;
    Radio& operator=(const Radio&) = delete;

    /** -1 if the PC let nobody in. */
    int socket() const { return near_; }

private:
    void carry() {
        std::vector<uint8_t> buffer(16384);
        for (;;) {
            pollfd p[] = {posix::readable(fd_), posix::readable(far_)};
            if (SSL_pending(ssl_) == 0 && poll(p, 2, 1000) < 0) break;
            if (SSL_pending(ssl_) > 0 || p[0].revents) {
                const int n = SSL_read(ssl_, buffer.data(), static_cast<int>(buffer.size()));
                if (n <= 0) break;
                if (send(far_, buffer.data(), static_cast<size_t>(n), MSG_NOSIGNAL) != n) break;
            }
            if (p[1].revents) {
                const auto n = recv(far_, buffer.data(), buffer.size(), 0);
                if (n == 0) break;
                if (n > 0 && SSL_write(ssl_, buffer.data(), static_cast<int>(n)) <= 0) break;
            }
        }
        shutdown(far_, SHUT_RDWR);
        shutdown(fd_, SHUT_RDWR);
    }

    SSL_CTX* const context_;
    SSL* ssl_ = nullptr;
    int fd_ = -1, near_ = -1, far_ = -1;
    std::thread thread_;
};

template <class T>
bool parse(const std::string& text, T& value, T low, T high) {
    T parsed{};
    const auto [end, error] = std::from_chars(text.data(), text.data() + text.size(), parsed);
    if (error != std::errc{} || end != text.data() + text.size() || !(parsed >= low && parsed <= high)) return false;
    value = parsed;
    return true;
}

constexpr const char* kUsage = R"(A simulated phone for the OpenCardboardLink PC client

  ocl-phone-sim --port N [options]      then: opencardboardlink --port N [--test-pattern]

  --seconds N       end after that time (default: when the PC client ends)
  --size WxH        screen and decoder size (default 2560x1440, the Galaxy Note 4)
  --fps N           screen refresh rate (default 60)
  --h265            also offer H.265
  --controllers     also send two controllers
  --bandwidth N     read at most N MB/s, like a slow USB connection
  --hold N          show a picture only after N more arrived, like some decoders
  --save FILE       write the video, playable with ffplay
  --video-fps N     fastest video the decoder takes (default: the screen's rate)
  --wifi            pair over that connection, then leave it and come back over Wi-Fi's
  --min-frames N    fail with fewer frames (default 1)

Ends with 0 if everything was as expected, 1 if not, 2 for wrong options, 3 if the port is taken.
)";

bool parse_options(int argc, char** argv, Settings& s) {
    for (int i = 1; i < argc; ++i) {
        const std::string name = argv[i];
        if (name == "--h265") {
            s.h265 = true;
            continue;
        }
        if (name == "--wifi") {
            s.wifi = true;
            continue;
        }
        if (name == "--controllers") {
            s.controllers = true;
            continue;
        }
        if (i + 1 >= argc) return false;
        const std::string value = argv[++i];
        bool good = false;
        if (name == "--port") good = parse<uint16_t>(value, s.port, 1, 65535);
        else if (name == "--seconds") good = parse(value, s.seconds, 0.1, 86400.0);
        else if (name == "--fps") good = parse<uint16_t>(value, s.fps, 20, 240);
        else if (name == "--video-fps") good = parse<uint16_t>(value, s.video_fps, 20, 240);
        else if (name == "--bandwidth") good = parse(value, s.bandwidth, 0.01, 10000.0);
        else if (name == "--hold") good = parse<uint32_t>(value, s.hold, 0, 7);
        else if (name == "--min-frames") good = parse<uint32_t>(value, s.min_frames, 0, 1'000'000);
        else if (name == "--save") good = !(s.save = value).empty();
        else if (name == "--size") {
            const size_t x = value.find('x');
            good = x != std::string::npos && parse<uint16_t>(value.substr(0, x), s.width, 320, 8192) &&
                   parse<uint16_t>(value.substr(x + 1), s.height, 320, 8192);
        }
        if (!good) return false;
    }
    return s.port != 0;
}

}  // namespace

int main(int argc, char** argv) {
    Settings settings;
    if (!parse_options(argc, argv, settings)) {
        std::fputs(kUsage, stderr);
        return 2;
    }
    signal(SIGINT, [](int) { g_stop = true; });
    signal(SIGTERM, [](int) { g_stop = true; });
    signal(SIGPIPE, SIG_IGN);

    const Socket listener(static_cast<int>(socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0)));
    const int on = 1, queue = 64 * 1024;
#ifndef _WIN32  // there it would let two programs share the port
    setsockopt(listener.get(), SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
#endif
    // A long queue would hide a slow connection from the PC. Accepted sockets inherit this.
    if (settings.bandwidth > 0) setsockopt(listener.get(), SOL_SOCKET, SO_RCVBUF, &queue, sizeof queue);
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_port = htons(settings.port);
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    if (listener.get() < 0 || bind(listener.get(), reinterpret_cast<sockaddr*>(&address), sizeof address) != 0 ||
        listen(listener.get(), 1) != 0) {
        log("Cannot listen on 127.0.0.1:%u: %s", settings.port, std::strerror(errno));
        return 3;
    }
    log("Waiting on 127.0.0.1:%u", settings.port);
    const uint64_t give_up = settings.seconds > 0 ? now_ns() + 30'000'000'000ULL : UINT64_MAX;
    while (!g_stop) {
        pollfd p = posix::readable(listener.get());
        if (poll(&p, 1, 200) > 0) break;
        if (now_ns() > give_up) {
            log("PROBLEM: no PC client came within 30 seconds");
            return 1;
        }
    }
    if (g_stop) return 1;
    const Socket connection(static_cast<int>(accept(listener.get(), nullptr, nullptr)));
    if (connection.get() < 0) return 1;
    setsockopt(connection.get(), IPPROTO_TCP, TCP_NODELAY, &on, sizeof on);
    if (!settings.wifi) return Phone(settings, connection.get()).run();

    const auto offer = pair_over(connection.get());
    if (!offer || offer->state != WifiState::Paired) {
        log("PROBLEM: the PC did not pair: %s", offer ? offer->text.c_str() : "no answer");
        return 1;
    }
    const Radio radio(*offer);
    if (radio.socket() < 0) {
        log("PROBLEM: the PC did not let the paired phone in over port %u", offer->port);
        return 1;
    }
    log("Paired, and connected over Wi-Fi's way");
    return Phone(settings, radio.socket()).run();
}
