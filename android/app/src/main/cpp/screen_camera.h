#pragma once

#include <openxr/openxr.h>

#include <cstddef>
#include <cstdint>
#include <functional>
#include <memory>

namespace portal::xr {

struct ScreenCameraFrame {
    // The runtime owns these RGBA pixels until the synchronous consumer returns.
    const uint8_t* rgba;
    size_t byteCount;
    uint32_t width, height, rowStride, pixelStride;
    XrTime captureTime;
    // Pixel coordinates use a top-left origin. The row flag describes the borrowed storage.
    XrVector2f focalLength, principalPoint;
    // Left optical camera in the caller's world space, -Z forward and +Y up.
    XrPosef cameraInWorld;
    bool rowsBottomUp;
};

class ScreenCamera {
public:
    ScreenCamera();
    ~ScreenCamera();
    ScreenCamera(const ScreenCamera&) = delete;
    ScreenCamera& operator=(const ScreenCamera&) = delete;

    // Configure after creating an instance with both XR_PICO_camera_image and XR_EXT_future.
    void configure(XrInstance instance, bool cameraAndFutureEnabled);
    bool available() const;
    void request();
    bool active() const;
    void cancel();

    // All methods run on the XR thread. A true consumer result finishes the request.
    // Only errors return a message. The caller cancels before destroying the XR session.
    const char* update(XrSession session, XrSpace viewSpace, XrSpace world, bool cameraGranted,
                       bool focused, const std::function<bool(const ScreenCameraFrame&)>& consume);

private:
    struct State;
    std::unique_ptr<State> state_;
};

}  // namespace portal::xr
