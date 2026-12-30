#include <algorithm>
#include <array>
#include <random>

#include "color.h"
#include "h26x.h"
#include "ocl/test.h"

using namespace ocl;
using namespace ocl::video;

namespace {

using Bytes = std::vector<uint8_t>;

struct Yuv {
    int y, u, v;
};

/** The definition of BT.709 limited range. */
std::array<double, 3> reference(double r, double g, double b) {
    r /= 255, g /= 255, b /= 255;
    const double y = 0.2126 * r + 0.7152 * g + 0.0722 * b;
    return {16 + 219 * y, 128 + 224 * (b - y) / 1.8556, 128 + 224 * (r - y) / 1.5748};
}

Yuv convert_flat(uint8_t r, uint8_t g, uint8_t b) {
    constexpr uint32_t kSide = 34;  // more than one AVX2 step, and a rest
    Bytes rgba, y(kSide * kSide), uv(kSide * kSide / 2);
    for (uint32_t i = 0; i < kSide * kSide; ++i) rgba.insert(rgba.end(), {r, g, b, static_cast<uint8_t>(i)});
    rgba_to_yuv420(rgba.data(), kSide * 4, kSide, kSide, {y.data(), uv.data(), nullptr, kSide, kSide});
    CHECK(std::ranges::count(y, y[0]) == static_cast<ptrdiff_t>(y.size()));
    bool flat = true;
    for (size_t i = 0; i < uv.size(); ++i) flat &= uv[i] == uv[i % 2];
    CHECK(flat);
    return {y[0], uv[0], uv[1]};
}

Bytes annex_b(std::initializer_list<Bytes> nals) {
    Bytes out;
    for (const Bytes& nal : nals) {
        out.insert(out.end(), {0, 0, 0, 1});
        out.insert(out.end(), nal.begin(), nal.end());
    }
    return out;
}

const Bytes kPps{0x68, 0xEE, 0x3C, 0xB0};

/** An SPS without VUI: Main profile, level 3.1, 1280x720, one reference frame. */
Bytes sps_without_vui() {
    // ue(0) ue(0) ue(2) ue(1) 0 ue(79) ue(44) 1 1 0, then no VUI and the end of the data
    return {0x67, 77, 0, 31, 0b11011010, 0b00000001, 0b01000000, 0b00010110, 0b11100100};
}

}  // namespace

TEST(colors_match_bt709) {
    for (const auto& [name, c] : std::initializer_list<std::pair<const char*, std::array<uint8_t, 3>>>{
             {"black", {0, 0, 0}}, {"white", {255, 255, 255}}, {"gray", {128, 128, 128}}, {"red", {255, 0, 0}},
             {"green", {0, 255, 0}}, {"blue", {0, 0, 255}}, {"skin", {224, 172, 105}}}) {
        const Yuv got = convert_flat(c[0], c[1], c[2]);
        const auto want = reference(c[0], c[1], c[2]);
        CHECK_NEAR(got.y, want[0], 0.51);
        CHECK_NEAR(got.u, want[1], 0.51);
        CHECK_NEAR(got.v, want[2], 0.51);
    }
    // Published values for 100% colors.
    const Yuv white = convert_flat(255, 255, 255), red = convert_flat(255, 0, 0), blue = convert_flat(0, 0, 255);
    CHECK(white.y == 235 && white.u == 128 && white.v == 128);
    CHECK(red.y == 63 && red.u == 102 && red.v == 240);
    CHECK(blue.y == 32 && blue.u == 240 && blue.v == 118);
}

TEST(fast_and_portable_conversion_agree) {
    std::mt19937 random(1);
    for (const uint32_t width : {2u, 30u, 32u, 34u, 126u, 256u}) {
        constexpr uint32_t kHeight = 6;
        const uint32_t stride = width * 4 + 12;
        Bytes rgba(size_t{stride} * kHeight);
        for (uint8_t& byte : rgba) byte = static_cast<uint8_t>(random() % 5 ? random() : random() % 2 * 255);
        std::array<Bytes, 2> y, uv;
        for (int i = 0; i < 2; ++i) {
            y[i].assign(width * kHeight, 0);
            uv[i].assign(width * kHeight / 2, 0);
            const YuvPlanes planes{y[i].data(), uv[i].data(), nullptr, width, width};
            (i ? rgba_to_yuv420_portable : rgba_to_yuv420)(rgba.data(), stride, width, kHeight, planes);
        }
        CHECK(y[0] == y[1]);
        CHECK(uv[0] == uv[1]);

        Bytes y3(width * kHeight), u3(width * kHeight / 4), v3(width * kHeight / 4);
        rgba_to_yuv420(rgba.data(), stride, width, kHeight, {y3.data(), u3.data(), v3.data(), width, width / 2});
        CHECK(y3 == y[0]);
        bool same = true;
        for (size_t i = 0; i < u3.size(); ++i) same &= u3[i] == uv[0][2 * i] && v3[i] == uv[0][2 * i + 1];
        CHECK(same);

        double worst = 0;
        for (uint32_t row = 0; row < kHeight; ++row) {
            for (uint32_t x = 0; x < width; ++x) {
                const uint8_t* p = &rgba[row * stride + x * 4];
                worst = std::max(worst, std::fabs(reference(p[0], p[1], p[2])[0] - y[0][row * width + x]));
            }
        }
        CHECK(worst < 0.52);
    }
}

TEST(levels_are_as_low_as_possible) {
    const auto h264 = [](uint32_t w, uint32_t h, uint32_t fps, uint32_t kbps) {
        const auto level = find_level(VideoCodec::H264, w, h, fps, kbps);
        return level ? level->idc : 0;
    };
    CHECK(h264(2560, 1440, 60, 40000) == 51);
    CHECK(h264(2560, 1440, 30, 40000) == 50);
    CHECK(h264(1920, 1080, 60, 40000) == 42);
    CHECK(h264(1920, 1080, 30, 20000) == 40);
    CHECK(h264(1280, 720, 60, 10000) == 32);
    CHECK(h264(2560, 1440, 120, 40000) == 52);
    CHECK(h264(2560, 1440, 60, 299999) == 51);
    CHECK(h264(2560, 1440, 60, 700000) == 62);
    CHECK(h264(8192, 8192, 240, 1000) == 0);

    const auto h265 = find_level(VideoCodec::H265, 2560, 1440, 60, 20000);
    CHECK(h265 && h265->idc == 150 && !h265->high_tier);
    const auto faster = find_level(VideoCodec::H265, 2560, 1440, 60, 40000);
    CHECK(faster && faster->idc == 153 && !faster->high_tier);
    const auto high = find_level(VideoCodec::H265, 2560, 1440, 60, 90000);
    CHECK(high && high->idc == 150 && high->high_tier);
    CHECK(!find_level(VideoCodec::H265, 8192, 8192, 60, 40000));
}

TEST(splits_nal_units) {
    std::vector<Bytes> found;
    const auto split = [&](const Bytes& data) {
        found.clear();
        for_each_nal(data, [&](std::span<const uint8_t> nal) { found.emplace_back(nal.begin(), nal.end()); });
    };
    split({0, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x68, 2, 0, 0, 0, 0, 1, 0x65, 3, 0, 0});
    CHECK((found == std::vector<Bytes>{{0x67, 1}, {0x68, 2}, {0x65, 3}}));
    for (const Bytes& empty : {Bytes{}, Bytes{0, 0, 1}, Bytes{1, 2, 3}, Bytes{0, 0}, Bytes{0, 0, 1, 0, 0, 1}}) {
        split(empty);
        CHECK(found.empty());
    }
}

TEST(sps_gets_a_restriction_without_reordering) {
    const Bytes before = sps_without_vui();
    const Bytes after = sps_without_reordering(before);
    CHECK(after != before);
    CHECK(std::equal(before.begin(), before.end() - 1, after.begin()));  // all but the VUI flag and what follows
    CHECK(sps_without_reordering(after) == after);                       // understood, and nothing left to do

    // Not readable: unchanged, and no crash.
    std::mt19937 random(7);
    for (size_t size = 0; size < after.size(); ++size) {
        const Bytes part(after.begin(), after.begin() + static_cast<ptrdiff_t>(size));
        CHECK(sps_without_reordering(part).size() >= size);
    }
    for (int i = 0; i < 20000; ++i) {
        Bytes noise = after;
        for (int n = 0; n < 4; ++n) noise[1 + random() % (noise.size() - 1)] = static_cast<uint8_t>(random());
        sps_without_reordering(noise);
    }
}

TEST(rewriting_drops_filler_and_finds_parameter_sets) {
    const Bytes sps = sps_without_reordering(sps_without_vui());
    const Bytes idr{0x65, 1, 2, 3}, filler(500, 0xFF);
    Bytes padding = filler;
    padding[0] = 0x0C;
    Bytes out;
    const Rewritten key = rewrite_access_unit(VideoCodec::H264, annex_b({sps, kPps, idr, padding}), out);
    CHECK(key.keyframe && key.has_picture);
    CHECK(out == annex_b({sps, kPps, idr}));
    CHECK(key.parameter_sets == annex_b({sps, kPps}));

    out.clear();
    const Rewritten p = rewrite_access_unit(VideoCodec::H264, annex_b({{0x41, 9}}), out);
    CHECK(!p.keyframe && p.has_picture && p.parameter_sets.empty());

    out.clear();
    const Bytes vps{0x40, 1, 5}, idr265{0x26, 1, 7}, filler265{0x4C, 1, 0xFF, 0x80};
    const Rewritten h265 = rewrite_access_unit(VideoCodec::H265, annex_b({vps, idr265, filler265}), out);
    CHECK(h265.keyframe && h265.parameter_sets == annex_b({vps}));
    CHECK(out == annex_b({vps, idr265}));

    out.clear();
    CHECK(!rewrite_access_unit(VideoCodec::H264, {}, out).has_picture && out.empty());
}

TEST_MAIN()
