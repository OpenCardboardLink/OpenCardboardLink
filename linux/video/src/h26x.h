#pragma once

#include <cstdint>
#include <functional>
#include <optional>
#include <span>
#include <vector>

#include "ocl/video_encoder.h"

/** What this module needs to know about H.264 and H.265 streams, without FFmpeg. */
namespace ocl::video {

struct Level {
    int idc = 0;  // as in the stream: 51 for H.264 level 5.1, 153 for H.265 level 5.1
    bool high_tier = false;
};

/** The lowest level that allows this size, rate and bitrate with one reference frame. Empty: no level does. */
std::optional<Level> find_level(VideoCodec codec, uint32_t width, uint32_t height, uint32_t fps, uint32_t bitrate_kbps);

/** Calls `each` with every NAL unit of an Annex B stream, without start code and trailing zeros. */
void for_each_nal(std::span<const uint8_t> annex_b, const std::function<void(std::span<const uint8_t>)>& each);

struct Rewritten {
    bool keyframe = false;                // has an IDR picture
    bool has_picture = false;
    std::vector<uint8_t> parameter_sets;  // Annex B, if there were any
};

/**
 * Appends the access unit to `out` in the form that goes to the phone: no filler data (some hardware pads to a constant
 * bitrate with it), and every H.264 SPS says that decoders need not hold frames back.
 */
Rewritten rewrite_access_unit(VideoCodec codec, std::span<const uint8_t> annex_b, std::vector<uint8_t>& out);

/**
 * Sets max_num_reorder_frames=0 and the smallest max_dec_frame_buffering in an H.264 SPS NAL unit. Without them, many
 * Android decoders wait for several frames before they return the first. Returned unchanged if already so, or if it
 * cannot be read. Only valid for streams without B-frames.
 */
std::vector<uint8_t> sps_without_reordering(std::span<const uint8_t> sps);

}  // namespace ocl::video
