#version 450

layout(push_constant) uniform Push {
    vec4 bounds;  // u, v at the left top and right bottom corner; swapped to mirror
    vec4 inner;   // least and greatest u, v that filtering may touch
    vec2 spread;  // distance of the samples from the center
    float opaque;
} push;

layout(location = 0) out vec2 uv;

// One triangle that covers the viewport.
void main() {
    vec2 corner = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    uv = push.bounds.xy + (push.bounds.zw - push.bounds.xy) * corner;
    gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
}
