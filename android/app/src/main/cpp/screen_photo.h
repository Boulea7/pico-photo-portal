#pragma once

#include <array>
#include <cstddef>
#include <cstdint>
#include <optional>
#include <vector>

namespace portal::screenphoto {

struct Point { float x = 0, y = 0; };
struct CameraPoint { float x = 0, y = 0, z = 0; };  // right, down, forward
struct Intrinsics { float fx = 0, fy = 0, cx = 0, cy = 0; };  // pixel centers
enum class PixelFormat { Gray8, RGB24, RGBA32, BGRA32, YUV420 };

struct Plane {
    const uint8_t* data = nullptr;
    size_t size = 0;
    uint32_t rowStride = 0, pixelStride = 0;
};

struct FrameView {
    uint32_t width = 0, height = 0;
    PixelFormat format = PixelFormat::Gray8;
    // One borrowed plane for packed formats, or Y, U, V for limited-range BT.601.
    // Interleaved NV12/NV21 can expose U and V at separate byte offsets with pixelStride=2.
    std::array<Plane, 3> planes{};
    Intrinsics camera{};
    bool rowsBottomUp = false;  // storage order of each plane, intrinsics remain top-left
};

// Coordinates span the single camera image. (0,0) and (1,1) are its first and last pixel centers.
// Order is top-left, top-right, bottom-right, bottom-left in the rectified photo.
using Quad = std::array<Point, 4>;
struct Selection {
    Quad corners{};
    float confidence = 0, aspect = 0;
    bool calibrated = false;
};
struct Photo {
    int width = 0, height = 0;
    std::vector<uint8_t> rgba;  // top row first, tightly packed
    Quad sourceCorners{};      // actual inset/letterbox crop in normalized camera pixels
};

// A single frame proposes a region. A framed print can produce identical pixels.
// The caller checks temporal stability and asks the wearer to confirm the actual cropped region.
std::optional<Selection> detectScreen(const FrameView& frame, Point aim);

// Three measured corners in the same capture-time camera space. The fourth is formed in 3D before projection.
std::optional<Selection> calibratedScreen(const FrameView& frame, Point aim,
        CameraPoint topLeft, CameraPoint topRight, CameraPoint bottomRight);

// Warp only the selected interior. A grayscale-only stream can locate a screen but cannot supply a color photo.
// Both selection and frame must come from the same capture. On failure the output is empty.
bool cropScreen(const FrameView& frame, const Selection& selection, int maxSide, Photo& output);

}  // namespace portal::screenphoto
