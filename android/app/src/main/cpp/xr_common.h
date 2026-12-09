#pragma once

#include <EGL/egl.h>
#include <android/log.h>
#include <jni.h>
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <array>
#include <cmath>
#include <stdexcept>
#include <string>

namespace portal::xr {

inline constexpr const char* logTag = "PhotoPortalXR";
inline constexpr XrPosef identityPose{{0, 0, 0, 1}, {0, 0, 0}};
inline constexpr auto validPoseBits =
    XR_SPACE_LOCATION_ORIENTATION_VALID_BIT | XR_SPACE_LOCATION_POSITION_VALID_BIT;

class Failure : public std::runtime_error {
public:
    Failure(const char* operation, XrResult value)
        : std::runtime_error(std::string(operation) + " (" + std::to_string(value) + ")"),
          result(value) {}
    XrResult result;
};

inline void check(XrResult result, const char* operation) {
    if (XR_FAILED(result)) throw Failure(operation, result);
}

template<typename Function>
Function resolve(XrInstance instance, const char* name) {
    PFN_xrVoidFunction entry = nullptr;
    if (XR_FAILED(xrGetInstanceProcAddr(instance, name, &entry))) return nullptr;
    return reinterpret_cast<Function>(entry);
}

inline XrVector3f add(XrVector3f a, XrVector3f b) {
    return {a.x + b.x, a.y + b.y, a.z + b.z};
}

inline XrVector3f scale(XrVector3f v, float factor) {
    return {v.x * factor, v.y * factor, v.z * factor};
}

inline XrVector3f cross(XrVector3f a, XrVector3f b) {
    return {a.y*b.z - a.z*b.y, a.z*b.x - a.x*b.z, a.x*b.y - a.y*b.x};
}

inline XrVector3f rotate(XrQuaternionf q, XrVector3f v) {
    const XrVector3f imaginary{q.x, q.y, q.z};
    const XrVector3f twiceCross = scale(cross(imaginary, v), 2);
    return add(v, add(scale(twiceCross, q.w), cross(imaginary, twiceCross)));
}

inline XrQuaternionf multiply(XrQuaternionf a, XrQuaternionf b) {
    return {a.w*b.x + a.x*b.w + a.y*b.z - a.z*b.y,
            a.w*b.y - a.x*b.z + a.y*b.w + a.z*b.x,
            a.w*b.z + a.x*b.y - a.y*b.x + a.z*b.w,
            a.w*b.w - a.x*b.x - a.y*b.y - a.z*b.z};
}

inline XrPosef inverse(const XrPosef& pose) {
    const XrQuaternionf q{-pose.orientation.x, -pose.orientation.y, -pose.orientation.z, pose.orientation.w};
    return {q, rotate(q, scale(pose.position, -1))};
}

inline XrPosef compose(const XrPosef& parent, const XrPosef& child) {
    return {multiply(parent.orientation, child.orientation),
            add(parent.position, rotate(parent.orientation, child.position))};
}

using Matrix = std::array<float, 16>;

inline Matrix viewMatrix(const XrPosef& eye) {
    const XrPosef camera = inverse(eye);
    const XrVector3f x = rotate(camera.orientation, {1, 0, 0});
    const XrVector3f y = rotate(camera.orientation, {0, 1, 0});
    const XrVector3f z = rotate(camera.orientation, {0, 0, 1});
    return {x.x,x.y,x.z,0, y.x,y.y,y.z,0, z.x,z.y,z.z,0,
            camera.position.x,camera.position.y,camera.position.z,1};
}

inline Matrix projectionMatrix(const XrFovf& fov) {
    constexpr float near = 0.025f, far = 100.f;
    const float left = std::tan(fov.angleLeft), right = std::tan(fov.angleRight);
    const float down = std::tan(fov.angleDown), up = std::tan(fov.angleUp);
    return {2/(right-left),0,0,0, 0,2/(up-down),0,0,
            (right+left)/(right-left),(up+down)/(up-down),-(far+near)/(far-near),-1,
            0,0,-2*far*near/(far-near),0};
}

inline void copyVector(XrVector3f src, float (&dest)[3]) {
    dest[0] = src.x;
    dest[1] = src.y;
    dest[2] = src.z;
}

}  // namespace portal::xr
