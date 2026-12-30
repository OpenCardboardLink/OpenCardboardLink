#version 450

layout(push_constant) uniform Push {
    vec4 bounds;
    vec4 inner;
    vec2 spread;
    float opaque;
} push;

layout(set = 0, binding = 0) uniform sampler2D image;
layout(location = 0) in vec2 uv;
layout(location = 0) out vec4 color;

vec4 at(vec2 offset) {
    return textureLod(image, clamp(uv + offset * push.spread, push.inner.xy, push.inner.zw), 0.0);
}

void main() {
    // Games often render larger than the phone's eye. One bilinear sample skips texels beyond a factor of two.
    if (push.spread == vec2(0.0)) {
        color = at(vec2(0.0));
    } else {
        color = 0.25 * (at(vec2(-1.0, -1.0)) + at(vec2(1.0, -1.0)) + at(vec2(-1.0, 1.0)) + at(vec2(1.0, 1.0)));
    }
    if (push.opaque != 0.0) color.a = 1.0;
}
