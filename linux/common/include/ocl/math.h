#pragma once

#include <algorithm>
#include <cmath>

/**
 * World and device axes everywhere on the PC and in the OCL Protocol: +x right, +y up, -z forward, right-handed.
 * Meters, radians, seconds. A pose's quaternion turns device coordinates into world coordinates.
 */
namespace ocl {

inline constexpr float kPi = 3.14159265358979323846f;

struct Vec3 {
    float x = 0, y = 0, z = 0;
};

inline Vec3 operator+(Vec3 a, Vec3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
inline Vec3 operator-(Vec3 a, Vec3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
inline Vec3 operator*(Vec3 a, float s) { return {a.x * s, a.y * s, a.z * s}; }
inline float dot(Vec3 a, Vec3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline Vec3 cross(Vec3 a, Vec3 b) {
    return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x};
}
inline float length(Vec3 a) { return std::sqrt(dot(a, a)); }
inline bool finite(Vec3 a) { return std::isfinite(a.x) && std::isfinite(a.y) && std::isfinite(a.z); }

struct Quat {
    float x = 0, y = 0, z = 0, w = 1;
};

/** (a * b) applies b first, then a. */
inline Quat operator*(Quat a, Quat b) {
    return {a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x,
            a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w,
            a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z};
}

inline Quat conjugate(Quat q) { return {-q.x, -q.y, -q.z, q.w}; }

inline float norm(Quat q) { return std::sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w); }

/** Identity if q has no usable direction, so that untrusted input cannot spread NaN. */
inline Quat normalized(Quat q) {
    const float n = norm(q);
    if (!std::isfinite(n) || n < 1e-6f) return {};
    return {q.x / n, q.y / n, q.z / n, q.w / n};
}

inline Vec3 rotate(Quat q, Vec3 v) {
    const Vec3 u{q.x, q.y, q.z};
    const Vec3 t = cross(u, v) * 2.0f;
    return v + t * q.w + cross(u, t);
}

inline Quat from_axis_angle(Vec3 axis, float angle) {
    const float n = length(axis);
    if (!(n > 1e-9f)) return {};
    const float s = std::sin(angle / 2) / n;
    return {axis.x * s, axis.y * s, axis.z * s, std::cos(angle / 2)};
}

/** The rotation made by turning at `velocity` (rad/s) for `seconds`. */
inline Quat from_angular_velocity(Vec3 velocity, float seconds) {
    return from_axis_angle(velocity, length(velocity) * seconds);
}

/** Yaw of the forward direction: 0 looks along -z, positive turns left (counterclockwise seen from above). */
inline float yaw_of(Quat q) {
    const Vec3 f = rotate(q, {0, 0, -1});
    return std::atan2(-f.x, -f.z);
}

inline Quat from_yaw(float yaw) { return from_axis_angle({0, 1, 0}, yaw); }

struct Pose {
    Quat orientation;
    Vec3 position;
};

}  // namespace ocl
