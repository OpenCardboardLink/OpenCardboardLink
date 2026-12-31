#pragma once

#include <cstdint>
#include <memory>
#include <span>
#include <string>
#include <vector>

namespace ocl {

enum class VideoCodec : uint8_t { H264 = 1, H265 = 2 };  // same numbers as in the OCL Protocol
/** Vaapi is for Linux, Amf (AMD) and Qsv (Intel) are for Windows. */
enum class VideoBackend { Auto, Nvenc, Vaapi, Amf, Qsv, Software };

struct VideoSettings {
    uint32_t width = 0;   // both eyes side by side; even
    uint32_t height = 0;  // even
    uint32_t fps = 60;
    uint32_t bitrate_kbps = 20000;
    VideoCodec codec = VideoCodec::H264;
    VideoBackend backend = VideoBackend::Auto;
    std::string vaapi_device;  // empty: /dev/dri/renderD128 and up, first that works
};

struct EncodedFrame {
    std::vector<uint8_t> data;  // Annex B, one access unit
    bool keyframe = false;
};

/**
 * One frame in, one frame out: no B-frames, no lookahead. Used from one thread.
 * A keyframe is only made when asked for, or for the first frame, since each one is a burst on the USB link.
 */
class VideoEncoder {
public:
    virtual ~VideoEncoder() = default;

    /** `rgba` is R8G8B8A8, sRGB encoded, `stride` bytes per row, settings().height rows. False: recreate the encoder. */
    virtual bool encode(std::span<const uint8_t> rgba, uint32_t stride, bool keyframe, EncodedFrame& out,
                        std::string& error) = 0;

    /** SPS and PPS (and VPS) in Annex B, for VIDEO_CONFIG. Available right after creation. */
    virtual std::span<const uint8_t> codec_config() const = 0;

    virtual const VideoSettings& settings() const = 0;

    /** Name for the log and status, e.g. "h264_vaapi". */
    virtual const char* name() const = 0;
};

/** Auto tries NVENC, then VAAPI or on Windows AMF and QSV, then software. Each is tested with one frame before it is chosen. Null and `error` if none. */
std::unique_ptr<VideoEncoder> make_video_encoder(const VideoSettings& settings, std::string& error);

}  // namespace ocl
