#include "h26x.h"

#include <algorithm>
#include <cstring>

namespace ocl::video {
namespace {

struct H264Level {
    int idc;
    uint32_t blocks_per_second, blocks, kbps;  // table A-1; kbps for Main, High allows 1.25 times that
};
constexpr H264Level kH264Levels[] = {
    {30, 40500, 1620, 10000},      {31, 108000, 3600, 14000},     {32, 216000, 5120, 20000},
    {40, 245760, 8192, 20000},     {41, 245760, 8192, 50000},     {42, 522240, 8704, 50000},
    {50, 589824, 22080, 135000},   {51, 983040, 36864, 240000},   {52, 2073600, 36864, 240000},
    {60, 4177920, 139264, 240000}, {61, 8355840, 139264, 480000}, {62, 16711680, 139264, 800000},
};

struct H265Level {
    int idc;
    uint64_t samples_per_second;
    uint32_t samples, main_kbps, high_kbps;  // tables A.8 and A.9
};
constexpr H265Level kH265Levels[] = {
    {90, 16588800, 552960, 6000, 0},           {93, 33177600, 983040, 10000, 0},
    {120, 66846720, 2228224, 12000, 30000},    {123, 133693440, 2228224, 20000, 50000},
    {150, 267386880, 8912896, 25000, 100000},  {153, 534773760, 8912896, 40000, 160000},
    {156, 1069547520, 8912896, 60000, 240000}, {180, 1069547520, 35651584, 60000, 240000},
    {183, 2139095040, 35651584, 120000, 480000}, {186, 4278190080, 35651584, 240000, 800000},
};

/** Longest side allowed for a picture of `area`: sqrt(8 * area), in the same units. */
bool side_fits(uint64_t side, uint64_t area) { return side * side <= 8 * area; }

constexpr uint8_t kStartCode[] = {0, 0, 0, 1};

void append(std::vector<uint8_t>& out, std::span<const uint8_t> nal) {
    out.insert(out.end(), std::begin(kStartCode), std::end(kStartCode));
    out.insert(out.end(), nal.begin(), nal.end());
}

class BitReader {
public:
    explicit BitReader(std::span<const uint8_t> data) : data_(data) {}

    uint32_t bits(int count) {
        uint32_t value = 0;
        while (count-- > 0) {
            if (position_ >= data_.size() * 8) {
                failed_ = true;
                return 0;
            }
            value = value << 1 | (data_[position_ / 8] >> (7 - position_ % 8) & 1u);
            ++position_;
        }
        return value;
    }
    bool flag() { return bits(1) != 0; }

    /** Exp-Golomb, unsigned. */
    uint32_t ue() {
        int zeros = 0;
        while (!failed_ && bits(1) == 0) {
            if (++zeros > 31) failed_ = true;
        }
        return failed_ ? 0 : (1u << zeros) - 1 + bits(zeros);
    }
    int32_t se() {
        const uint32_t k = ue();
        return static_cast<int32_t>(k & 1 ? k / 2 + 1 : 0u - k / 2);
    }

    bool failed() const { return failed_; }
    size_t position() const { return position_; }

private:
    std::span<const uint8_t> data_;
    size_t position_ = 0;
    bool failed_ = false;
};

class BitWriter {
public:
    void bits(uint32_t value, int count) {
        while (count-- > 0) {
            if (used_ % 8 == 0) data_.push_back(0);
            data_.back() = static_cast<uint8_t>(data_.back() | (value >> count & 1u) << (7 - used_ % 8));
            ++used_;
        }
    }
    void ue(uint32_t value) {
        int length = 0;
        while ((value + 1) >> (length + 1)) ++length;
        bits(0, length);
        bits(value + 1, length + 1);
    }
    /** rbsp_trailing_bits. */
    std::vector<uint8_t> finish() {
        bits(1, 1);
        return std::move(data_);
    }

private:
    std::vector<uint8_t> data_;
    size_t used_ = 0;
};

void skip_scaling_list(BitReader& in, int size) {
    int last = 8, next = 8;
    for (int i = 0; i < size && next != 0 && !in.failed(); ++i) {
        next = (last + in.se()) & 0xFF;
        if (next != 0) last = next;
    }
}

void skip_hrd(BitReader& in) {
    const uint32_t count = in.ue() + 1;
    in.bits(8);
    for (uint32_t i = 0; i < count && !in.failed(); ++i) {
        in.ue();
        in.ue();
        in.bits(1);
    }
    in.bits(20);
}

struct SpsTail {
    size_t restriction_at = 0;  // bit position of bitstream_restriction_flag, or of vui_parameters_present_flag
    bool has_vui = false;
    bool has_restriction = false;
    uint32_t references = 0, reorder = 0, buffering = 0;
};

/** 7.3.2.1.1 and E.1.1 of the H.264 specification. `rbsp` starts after the NAL header. */
std::optional<SpsTail> read_sps(std::span<const uint8_t> rbsp) {
    BitReader in(rbsp);
    SpsTail out;
    const uint32_t profile = in.bits(8);
    in.bits(16);
    in.ue();
    constexpr uint32_t kWithChromaFormat[] = {100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135};
    if (std::ranges::find(kWithChromaFormat, profile) != std::end(kWithChromaFormat)) {
        const uint32_t chroma_format = in.ue();
        if (chroma_format == 3) in.bits(1);
        in.ue();
        in.ue();
        in.bits(1);
        if (in.flag()) {
            for (int i = 0; i < (chroma_format == 3 ? 12 : 8); ++i) {
                if (in.flag()) skip_scaling_list(in, i < 6 ? 16 : 64);
            }
        }
    }
    in.ue();
    const uint32_t order_type = in.ue();
    if (order_type == 0) {
        in.ue();
    } else if (order_type == 1) {
        in.bits(1);
        in.se();
        in.se();
        const uint32_t count = in.ue();
        for (uint32_t i = 0; i < count && !in.failed(); ++i) in.se();
    }
    out.references = in.ue();
    in.bits(1);
    in.ue();
    in.ue();
    if (!in.flag()) in.bits(1);
    in.bits(1);
    if (in.flag()) {
        for (int i = 0; i < 4; ++i) in.ue();
    }

    out.restriction_at = in.position();
    out.has_vui = in.flag();
    if (out.has_vui) {
        if (in.flag() && in.bits(8) == 255) in.bits(32);
        if (in.flag()) in.bits(1);
        if (in.flag()) {
            in.bits(4);
            if (in.flag()) in.bits(24);
        }
        if (in.flag()) {
            in.ue();
            in.ue();
        }
        if (in.flag()) {
            in.bits(32);
            in.bits(32);
            in.bits(1);
        }
        const bool nal_hrd = in.flag();
        if (nal_hrd) skip_hrd(in);
        const bool vcl_hrd = in.flag();
        if (vcl_hrd) skip_hrd(in);
        if (nal_hrd || vcl_hrd) in.bits(1);
        in.bits(1);
        out.restriction_at = in.position();
        out.has_restriction = in.flag();
        if (out.has_restriction) {
            in.bits(1);
            for (int i = 0; i < 4; ++i) in.ue();
            out.reorder = in.ue();
            out.buffering = in.ue();
        }
    }
    if (in.failed() || out.references > 16) return std::nullopt;
    return out;
}

/** Removes the emulation prevention bytes. */
std::vector<uint8_t> unescape(std::span<const uint8_t> data) {
    std::vector<uint8_t> out;
    out.reserve(data.size());
    int zeros = 0;
    for (const uint8_t byte : data) {
        if (zeros >= 2 && byte == 3) {
            zeros = 0;
            continue;
        }
        zeros = byte == 0 ? zeros + 1 : 0;
        out.push_back(byte);
    }
    return out;
}

void append_escaped(std::vector<uint8_t>& out, std::span<const uint8_t> data) {
    int zeros = 0;
    for (const uint8_t byte : data) {
        if (zeros >= 2 && byte <= 3) {
            out.push_back(3);
            zeros = 0;
        }
        zeros = byte == 0 ? zeros + 1 : 0;
        out.push_back(byte);
    }
}

enum class Nal { Other, Idr, Picture, ParameterSet, Filler };

Nal classify(VideoCodec codec, uint8_t header) {
    if (codec == VideoCodec::H264) {
        const int type = header & 0x1F;
        if (type == 5) return Nal::Idr;
        if (type >= 1 && type <= 4) return Nal::Picture;
        if (type == 7 || type == 8) return Nal::ParameterSet;
        return type == 12 ? Nal::Filler : Nal::Other;
    }
    const int type = header >> 1 & 0x3F;
    if (type == 19 || type == 20) return Nal::Idr;
    if (type < 32) return Nal::Picture;
    if (type <= 34) return Nal::ParameterSet;
    return type == 38 ? Nal::Filler : Nal::Other;
}

}  // namespace

std::optional<Level> find_level(VideoCodec codec, uint32_t width, uint32_t height, uint32_t fps,
                                uint32_t bitrate_kbps) {
    if (codec == VideoCodec::H264) {
        const uint64_t columns = (uint64_t{width} + 15) / 16, rows = (uint64_t{height} + 15) / 16;
        const uint64_t blocks = columns * rows;
        for (const H264Level& level : kH264Levels) {
            if (blocks <= level.blocks && blocks * fps <= level.blocks_per_second && side_fits(columns, level.blocks) &&
                side_fits(rows, level.blocks) && bitrate_kbps <= uint64_t{level.kbps} * 5 / 4) {
                return Level{level.idc, false};
            }
        }
        return std::nullopt;
    }
    const uint64_t samples = uint64_t{width} * height;
    // A somewhat higher level in the main tier is safer than the high tier: phones mostly announce only the main tier.
    for (const bool high_tier : {false, true}) {
        for (const H265Level& level : kH265Levels) {
            if (!high_tier && level.idc > 156 && samples <= 8912896) break;
            if (samples <= level.samples && samples * fps <= level.samples_per_second &&
                side_fits(width, level.samples) && side_fits(height, level.samples) &&
                bitrate_kbps <= (high_tier ? level.high_kbps : level.main_kbps)) {
                return Level{level.idc, high_tier};
            }
        }
    }
    return std::nullopt;
}

void for_each_nal(std::span<const uint8_t> annex_b, const std::function<void(std::span<const uint8_t>)>& each) {
    static constexpr uint8_t kPrefix[] = {0, 0, 1};
    const uint8_t* const end = annex_b.data() + annex_b.size();
    const auto find = [end](const uint8_t* from) {
        const size_t left = static_cast<size_t>(end - from);
#ifdef _WIN32
        // Looks for the 1, which is rarer than zeros.
        for (const uint8_t* at = from + 2; left > 2 && at < end; ++at) {
            at = static_cast<const uint8_t*>(std::memchr(at, 1, static_cast<size_t>(end - at)));
            if (!at) return end;
            if (at[-1] == 0 && at[-2] == 0) return at - 2;
        }
        return end;
#else
        const void* at = left ? memmem(from, left, kPrefix, sizeof kPrefix) : nullptr;
        return at ? static_cast<const uint8_t*>(at) : end;
#endif
    };
    const uint8_t* at = find(annex_b.data());
    while (at != end) {
        const uint8_t* const begin = at + sizeof kPrefix;
        at = find(begin);
        const uint8_t* last = at;
        while (last > begin && last[-1] == 0) --last;
        if (last > begin) each({begin, last});
    }
}

std::vector<uint8_t> sps_without_reordering(std::span<const uint8_t> sps) {
    std::vector<uint8_t> unchanged(sps.begin(), sps.end());
    if (sps.size() < 4 || (sps[0] & 0x1F) != 7) return unchanged;
    const std::vector<uint8_t> rbsp = unescape(sps.subspan(1));
    const std::optional<SpsTail> tail = read_sps(rbsp);
    if (!tail) return unchanged;
    const uint32_t buffering = std::max(tail->references, 1u);
    if (tail->has_restriction && tail->reorder == 0 && tail->buffering <= buffering) return unchanged;

    // Everything up to the bitstream restriction is copied bit by bit. That is the last part of the VUI and the SPS.
    BitReader in(rbsp);
    BitWriter out;
    for (size_t i = 0; i < tail->restriction_at; ++i) out.bits(in.bits(1), 1);
    if (!tail->has_vui) {
        out.bits(1, 1);  // vui_parameters_present_flag
        out.bits(0, 2);  // aspect ratio, overscan
        out.bits(1, 1);  // video signal type: unspecified format, limited range, BT.709 three times
        out.bits(5, 3);
        out.bits(0, 1);
        out.bits(1, 1);
        out.bits(0x010101, 24);
        out.bits(0, 5);  // chroma location, timing, NAL HRD, VCL HRD, picture structure
    }
    out.bits(1, 1);  // bitstream_restriction_flag
    out.bits(1, 1);  // motion_vectors_over_pic_boundaries_flag
    out.ue(0);       // max_bytes_per_pic_denom: no limit
    out.ue(0);       // max_bits_per_mb_denom: no limit
    out.ue(15);      // log2_max_mv_length_horizontal
    out.ue(15);      // log2_max_mv_length_vertical
    out.ue(0);       // max_num_reorder_frames
    out.ue(buffering);

    std::vector<uint8_t> result{sps[0]};
    append_escaped(result, out.finish());
    return result;
}

Rewritten rewrite_access_unit(VideoCodec codec, std::span<const uint8_t> annex_b, std::vector<uint8_t>& out) {
    Rewritten result;
    for_each_nal(annex_b, [&](std::span<const uint8_t> nal) {
        const Nal kind = classify(codec, nal[0]);
        if (kind == Nal::Filler) return;
        result.keyframe |= kind == Nal::Idr;
        result.has_picture |= kind == Nal::Idr || kind == Nal::Picture;
        if (kind == Nal::ParameterSet) {
            const bool is_h264_sps = codec == VideoCodec::H264 && (nal[0] & 0x1F) == 7;
            const std::vector<uint8_t> set =
                is_h264_sps ? sps_without_reordering(nal) : std::vector<uint8_t>(nal.begin(), nal.end());
            append(result.parameter_sets, set);
            append(out, set);
        } else {
            append(out, nal);
        }
    });
    return result;
}

}  // namespace ocl::video
