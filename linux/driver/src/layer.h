#pragma once

#include <openvr_driver.h>

#include <cstddef>
#include <cstdint>

/** What drawing one eye of one layer takes, whatever draws it. */
namespace ocl::driver {

inline constexpr size_t kMaxLayers = 16;

/** Finite, inside the texture and not empty. Swapped ends are fine and mirror the image. */
bool valid(const vr::VRTextureBounds_t& bounds);

/** What the shaders need to know about one eye of one layer. Same layout as `Push` there. */
struct LayerPush {
    float bounds[4];
    float inner[4];
    float spread[2];
    float opaque;
};
LayerPush layer_push(const vr::VRTextureBounds_t& bounds, uint32_t width, uint32_t height, uint32_t out_width,
                     uint32_t out_height, bool opaque);

}  // namespace ocl::driver
