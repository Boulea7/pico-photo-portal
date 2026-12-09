#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>

namespace portal::scene {

struct Vec3 {
    float x = 0, y = 0, z = 0;
};

inline Vec3 vec(const float* p) { return {p[0], p[1], p[2]}; }
inline Vec3 operator+(Vec3 a, Vec3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
inline Vec3 operator-(Vec3 a, Vec3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
inline Vec3 operator*(Vec3 a, float s) { return {a.x * s, a.y * s, a.z * s}; }
inline float dot(Vec3 a, Vec3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
inline Vec3 cross(Vec3 a, Vec3 b) {
    return {a.y*b.z - a.z*b.y, a.z*b.x - a.x*b.z, a.x*b.y - a.y*b.x};
}
inline float length(Vec3 a) { return std::sqrt(dot(a, a)); }
inline Vec3 unit(Vec3 a, Vec3 fallback = {0, 0, -1}) {
    const float l = length(a);
    return l > 1e-6f ? a * (1 / l) : fallback;
}
inline Vec3 mix(Vec3 a, Vec3 b, float t) { return a + (b - a) * t; }
inline float sat(float n) { return std::clamp(n, 0.f, 1.f); }
inline float ease(float t) { t = sat(t); return t * t * (3 - 2 * t); }

// OpenGL column-major matrices. Rigid view comes directly from the OpenXR pose.
using Mat4 = std::array<float, 16>;
inline Mat4 axes(Vec3 x, Vec3 y, Vec3 z, Vec3 position) {
    return {x.x,x.y,x.z,0, y.x,y.y,y.z,0, z.x,z.y,z.z,0,
            position.x,position.y,position.z,1};
}
inline Mat4 product(const float* a, const float* b) {
    Mat4 out{};
    for (int column = 0; column < 4; ++column)
        for (int row = 0; row < 4; ++row)
            for (int k = 0; k < 4; ++k)
                out[column*4 + row] += a[k*4 + row] * b[column*4 + k];
    return out;
}
inline Vec3 eyePosition(const float* view) {
    const Vec3 t = vec(view + 12);
    return {-dot(vec(view), t), -dot(vec(view + 4), t), -dot(vec(view + 8), t)};
}
inline Vec3 cameraForward(const float* view) {
    return {-view[2], -view[6], -view[10]};
}
struct Basis {
    Vec3 right{1,0,0}, up{0,1,0}, back{0,0,1};
};
inline Basis billboard(Vec3 towardEye) {
    const Vec3 back = unit(towardEye, {0,0,1});
    const Vec3 right = unit(cross({0,1,0}, back), {1,0,0});
    return {right, cross(back,right), back};
}
inline Mat4 model(const Basis& b, Vec3 at, Vec3 size) {
    return axes(b.right * size.x, b.up * size.y, b.back * size.z, at);
}
inline bool inRangeOfRay(Vec3 origin, Vec3 direction, Vec3 point, float radius) {
    direction = unit(direction);
    const float d = dot(point - origin, direction);
    return d > 0 && length(point - origin - direction*d) <= radius;
}

}  // namespace portal::scene
