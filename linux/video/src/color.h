#pragma once

#include <cstddef>
#include <cstdint>

namespace ocl::video {

/** Planes of a 4:2:0 picture. Without `v`, `u` holds interleaved U and V (NV12). */
struct YuvPlanes {
    uint8_t* y = nullptr;
    uint8_t* u = nullptr;
    uint8_t* v = nullptr;
    ptrdiff_t y_stride = 0;
    ptrdiff_t uv_stride = 0;
};

/**
 * R8G8B8A8 to BT.709 limited range. Alpha is ignored. Width and height must be even.
 * Chroma is the average of 2x2 pixels, so it sits in their center, where a GPU sampling the decoded picture expects it.
 */
void rgba_to_yuv420(const uint8_t* rgba, size_t stride, uint32_t width, uint32_t height, const YuvPlanes& out);

/** The version without AVX2, which gives the same bytes. For tests. */
void rgba_to_yuv420_portable(const uint8_t* rgba, size_t stride, uint32_t width, uint32_t height, const YuvPlanes& out);

}  // namespace ocl::video
