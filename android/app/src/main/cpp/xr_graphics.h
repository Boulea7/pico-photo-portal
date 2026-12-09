#pragma once

#include "xr_common.h"
#include "scene_renderer.h"

#include <GLES3/gl3.h>
#include <vector>

namespace portal::xr {

class EnvironmentDepth;

class Graphics {
public:
    ~Graphics();
    void createContext(XrInstance instance, XrSystemId system);
    XrGraphicsBindingOpenGLESAndroidKHR binding() const;
    void createEyes(XrInstance instance, XrSystemId system, XrSession session);
    bool drawEye(size_t index, const XrView& view, bool transparent, SceneRenderer& renderer,
                 EnvironmentDepth* environment, XrCompositionLayerProjectionView& layer);
    void releaseEyes();

private:
    struct Eye {
        XrSwapchain swapchain = XR_NULL_HANDLE;
        GLuint framebuffer = 0;
        GLuint depth = 0;
        int32_t width = 0, height = 0;
        std::vector<XrSwapchainImageOpenGLESKHR> images;
    };
    std::array<Eye, 2> eyes_{};
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLSurface surface_ = EGL_NO_SURFACE;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLConfig config_ = nullptr;
};

}  // namespace portal::xr
