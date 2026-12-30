#include "color.h"

#include <algorithm>
#include <vector>

#if defined(__x86_64__)
#include <immintrin.h>
#endif

namespace ocl::video {
namespace {

// BT.709 (Kr 0.2126, Kb 0.0722) scaled to 219 (luma) and 224 (chroma) steps, times 2^15 so they fit pmaddwd.
// Each chroma row adds up to zero, so gray stays exactly gray.
constexpr int kYr = 5983, kYg = 20127, kYb = 2032;
constexpr int kUr = -3298, kUg = -11094, kUb = 14392;
constexpr int kVr = 14392, kVg = -13073, kVb = -1319;
constexpr int kYShift = 15, kUvShift = 17;  // chroma works on the sum of four pixels
constexpr int kYOffset = (16 << kYShift) + (1 << (kYShift - 1));
constexpr int kUvOffset = (128 << kUvShift) + (1 << (kUvShift - 1));

void luma_row(const uint8_t* __restrict in, uint8_t* __restrict out, uint32_t from, uint32_t width) {
    for (uint32_t x = from; x < width; ++x) {
        const uint8_t* p = in + 4 * x;
        out[x] = static_cast<uint8_t>((kYr * p[0] + kYg * p[1] + kYb * p[2] + kYOffset) >> kYShift);
    }
}

void chroma_row(const uint8_t* __restrict a, const uint8_t* __restrict b, uint8_t* __restrict uv, uint32_t from,
                uint32_t width) {
    for (uint32_t x = from; x < width; x += 2) {
        const uint8_t *p = a + 4 * x, *q = b + 4 * x;
        const int red = p[0] + p[4] + q[0] + q[4];
        const int green = p[1] + p[5] + q[1] + q[5];
        const int blue = p[2] + p[6] + q[2] + q[6];
        uv[x] = static_cast<uint8_t>((kUr * red + kUg * green + kUb * blue + kUvOffset) >> kUvShift);
        uv[x + 1] = static_cast<uint8_t>((kVr * red + kVg * green + kVb * blue + kUvOffset) >> kUvShift);
    }
}

void row_pair(const uint8_t* a, const uint8_t* b, uint8_t* ya, uint8_t* yb, uint8_t* uv, uint32_t width) {
    luma_row(a, ya, 0, width);
    luma_row(b, yb, 0, width);
    chroma_row(a, b, uv, 0, width);
}

#if defined(__x86_64__)

constexpr int pair(int low, int high) {
    return static_cast<int>(static_cast<uint32_t>(low & 0xFFFF) | static_cast<uint32_t>(high) << 16);
}

[[gnu::target("avx2")]] inline __m256i load(const uint8_t* p) {
    return _mm256_loadu_si256(reinterpret_cast<const __m256i*>(p));
}

/** Eight pixels to eight 32-bit luma values. */
[[gnu::target("avx2")]] inline __m256i luma8(const uint8_t* p) {
    const __m256i rgba = load(p), low_bytes = _mm256_set1_epi32(0x00FF00FF);
    const __m256i red_blue = _mm256_and_si256(rgba, low_bytes);
    const __m256i green = _mm256_and_si256(_mm256_srli_epi32(rgba, 8), low_bytes);
    const __m256i sum = _mm256_add_epi32(_mm256_madd_epi16(red_blue, _mm256_set1_epi32(pair(kYr, kYb))),
                                         _mm256_madd_epi16(green, _mm256_set1_epi32(pair(kYg, 0))));
    return _mm256_srli_epi32(_mm256_add_epi32(sum, _mm256_set1_epi32(kYOffset)), kYShift);
}

/** Two rows of 16 pixels to eight U and V pairs of 16 bits each. The 128-bit halves are 0 2 | 1 3 in 4-pixel groups. */
[[gnu::target("avx2")]] inline __m256i chroma16(const uint8_t* a, const uint8_t* b) {
    const __m256i low_bytes = _mm256_set1_epi32(0x00FF00FF);
    const __m256i a0 = load(a), a1 = load(a + 32), b0 = load(b), b1 = load(b + 32);
    const auto even = [&](__m256i p) __attribute__((target("avx2"))) { return _mm256_and_si256(p, low_bytes); };
    const auto odd = [&](__m256i p) __attribute__((target("avx2"))) {
        return _mm256_and_si256(_mm256_srli_epi32(p, 8), low_bytes);
    };
    // The sums stay below 2^16, so adding 32-bit lanes adds both 16-bit values without a carry between them.
    const __m256i red_blue =
        _mm256_hadd_epi32(_mm256_add_epi32(even(a0), even(b0)), _mm256_add_epi32(even(a1), even(b1)));
    const __m256i green = _mm256_hadd_epi32(_mm256_add_epi32(odd(a0), odd(b0)), _mm256_add_epi32(odd(a1), odd(b1)));
    const __m256i offset = _mm256_set1_epi32(kUvOffset);
    const __m256i u = _mm256_add_epi32(_mm256_madd_epi16(red_blue, _mm256_set1_epi32(pair(kUr, kUb))),
                                       _mm256_madd_epi16(green, _mm256_set1_epi32(pair(kUg, 0))));
    const __m256i v = _mm256_add_epi32(_mm256_madd_epi16(red_blue, _mm256_set1_epi32(pair(kVr, kVb))),
                                       _mm256_madd_epi16(green, _mm256_set1_epi32(pair(kVg, 0))));
    return _mm256_or_si256(_mm256_srli_epi32(_mm256_add_epi32(u, offset), kUvShift),
                           _mm256_slli_epi32(_mm256_srli_epi32(_mm256_add_epi32(v, offset), kUvShift), 16));
}

[[gnu::target("avx2")]] void row_pair_avx2(const uint8_t* a, const uint8_t* b, uint8_t* ya, uint8_t* yb, uint8_t* uv,
                                           uint32_t width) {
    const uint32_t whole = width & ~31u;
    const __m256i order = _mm256_setr_epi32(0, 4, 1, 5, 2, 6, 3, 7);  // undoes the packing inside 128-bit halves
    const auto luma32 = [&](const uint8_t* in, uint8_t* out) __attribute__((target("avx2"))) {
        const __m256i bytes = _mm256_packus_epi16(_mm256_packus_epi32(luma8(in), luma8(in + 32)),
                                                  _mm256_packus_epi32(luma8(in + 64), luma8(in + 96)));
        _mm256_storeu_si256(reinterpret_cast<__m256i*>(out), _mm256_permutevar8x32_epi32(bytes, order));
    };
    for (uint32_t x = 0; x < whole; x += 32) {
        luma32(a + 4 * x, ya + x);
        luma32(b + 4 * x, yb + x);
        const uint8_t *p = a + 4 * x, *q = b + 4 * x;
        const __m256i bytes = _mm256_packus_epi16(chroma16(p, q), chroma16(p + 64, q + 64));
        _mm256_storeu_si256(reinterpret_cast<__m256i*>(uv + x), _mm256_permutevar8x32_epi32(bytes, order));
    }
    luma_row(a, ya, whole, width);
    luma_row(b, yb, whole, width);
    chroma_row(a, b, uv, whole, width);
}

#endif

using RowPair = void (*)(const uint8_t*, const uint8_t*, uint8_t*, uint8_t*, uint8_t*, uint32_t);

void convert(RowPair rows, const uint8_t* rgba, size_t stride, uint32_t width, uint32_t height, const YuvPlanes& out) {
    std::vector<uint8_t> interleaved(out.v ? width : 0);
    for (uint32_t row = 0; row + 1 < height; row += 2) {
        const uint8_t* in = rgba + row * stride;
        uint8_t* y = out.y + static_cast<ptrdiff_t>(row) * out.y_stride;
        const ptrdiff_t uv_at = static_cast<ptrdiff_t>(row / 2) * out.uv_stride;
        uint8_t* uv = out.v ? interleaved.data() : out.u + uv_at;
        rows(in, in + stride, y, y + out.y_stride, uv, width);
        if (!out.v) continue;
        uint8_t* __restrict u = out.u + uv_at;
        uint8_t* __restrict v = out.v + uv_at;
        for (uint32_t x = 0; x < width / 2; ++x) {
            u[x] = uv[2 * x];
            v[x] = uv[2 * x + 1];
        }
    }
}

}  // namespace

void rgba_to_yuv420(const uint8_t* rgba, size_t stride, uint32_t width, uint32_t height, const YuvPlanes& out) {
#if defined(__x86_64__)
    if (__builtin_cpu_supports("avx2")) return convert(row_pair_avx2, rgba, stride, width, height, out);
#endif
    convert(row_pair, rgba, stride, width, height, out);
}

void rgba_to_yuv420_portable(const uint8_t* rgba, size_t stride, uint32_t width, uint32_t height,
                             const YuvPlanes& out) {
    convert(row_pair, rgba, stride, width, height, out);
}

}  // namespace ocl::video
