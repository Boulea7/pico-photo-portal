#pragma once

#include "xr_common.h"

#include <GLES3/gl3.h>
#include <vector>

namespace portal::xr {

// All calls use the OpenXR thread and its current GLES context. Call release
// before ending the session, revoking access, or destroying the EGL context.
class EnvironmentDepth {
public:
    EnvironmentDepth() = default;
    EnvironmentDepth(const EnvironmentDepth&) = delete;
    EnvironmentDepth& operator=(const EnvironmentDepth&) = delete;
    ~EnvironmentDepth() { release(); }

    // Caller gates startup on extension, system capability and Android consent.
    bool start(XrInstance instance, XrSession session);
    // Exactly once between xrBeginFrame and xrEndFrame. A false return always
    // invalidates the previous image, including XR_ENVIRONMENT_DEPTH_NOT_AVAILABLE_META.
    bool acquire(XrSpace local, XrTime predictedDisplayTime);
    // The caller has cleared and bound the eye's color and depth attachments.
    bool drawEye(size_t eye, const float* eyeView, const float* eyeProjection);
    void release();

private:
    struct DepthCamera {
        Matrix localFromDepth{};
        std::array<float, 4> tangents{};
    };

    bool loadFunctions(XrInstance instance);
    bool prepareDrawing();
    bool fail(const char* operation, int result);

    PFN_xrCreateEnvironmentDepthProviderMETA createProvider_ = nullptr;
    PFN_xrDestroyEnvironmentDepthProviderMETA destroyProvider_ = nullptr;
    PFN_xrStartEnvironmentDepthProviderMETA startProvider_ = nullptr;
    PFN_xrStopEnvironmentDepthProviderMETA stopProvider_ = nullptr;
    PFN_xrCreateEnvironmentDepthSwapchainMETA createSwapchain_ = nullptr;
    PFN_xrDestroyEnvironmentDepthSwapchainMETA destroySwapchain_ = nullptr;
    PFN_xrGetEnvironmentDepthSwapchainStateMETA getState_ = nullptr;
    PFN_xrEnumerateEnvironmentDepthSwapchainImagesMETA enumerate_ = nullptr;
    PFN_xrAcquireEnvironmentDepthImageMETA acquire_ = nullptr;

    XrEnvironmentDepthProviderMETA provider_ = XR_NULL_HANDLE;
    XrEnvironmentDepthSwapchainMETA swapchain_ = XR_NULL_HANDLE;
    std::vector<XrSwapchainImageOpenGLESKHR> images_;
    std::array<DepthCamera, 2> cameras_{};
    GLuint frameTexture_ = 0, program_ = 0, sampler_ = 0, vao_ = 0;
    GLint clip_ = -1, tangents_ = -1, eye_ = -1, inverseZ_ = -1, grid_ = -1;
    GLsizei columns_ = 0, rows_ = 0;
    float inverseNear_ = 0, inverseFar_ = 0;
    bool started_ = false, blocked_ = false, gpuUsed_ = false;
};

}  // namespace portal::xr
