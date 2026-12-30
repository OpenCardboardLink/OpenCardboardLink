#include "layer.h"

#include <algorithm>

namespace ocl::driver {

bool valid(const vr::VRTextureBounds_t& b) {
    for (const float v : {b.uMin, b.vMin, b.uMax, b.vMax}) {
        if (!(v >= 0 && v <= 1)) return false;  // NaN too
    }
    return b.uMin != b.uMax && b.vMin != b.vMax;
}

LayerPush layer_push(const vr::VRTextureBounds_t& b, uint32_t width, uint32_t height, uint32_t out_width,
                     uint32_t out_height, bool opaque) {
    LayerPush push{{b.uMin, b.vMin, b.uMax, b.vMax}, {}, {}, opaque ? 1.0f : 0.0f};
    const float size[2] = {static_cast<float>(width), static_cast<float>(height)};
    const float out[2] = {static_cast<float>(out_width), static_cast<float>(out_height)};
    for (int i = 0; i < 2; ++i) {
        const float low = std::min(push.bounds[i], push.bounds[i + 2]),
                    high = std::max(push.bounds[i], push.bounds[i + 2]);
        // Half a texel inside, so that the other eye does not bleed in when both share a texture.
        const float half = std::min(0.5f / size[i], (high - low) / 2);
        push.inner[i] = low + half;
        push.inner[i + 2] = high - half;
        const float texels = (high - low) * size[i] / out[i];  // per pixel
        push.spread[i] = std::max(texels / 2 - 1, 0.0f) / size[i];
    }
    return push;
}

}  // namespace ocl::driver
