#include "environment_depth.h"
#include "xr_passthrough.h"

#include <EGL/eglext.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <iostream>
#include <limits>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
using portal::xr::EnvironmentDepth;
constexpr int depthW = 16, depthH = 12, width = 112, height = 96;
const auto instance = reinterpret_cast<XrInstance>(1);
const auto session = reinterpret_cast<XrSession>(2);
const auto local = reinterpret_cast<XrSpace>(3);
const auto provider = reinterpret_cast<XrEnvironmentDepthProviderMETA>(4);
const auto swapchain = reinterpret_cast<XrEnvironmentDepthSwapchainMETA>(5);
constexpr XrTime timeBase = 1200000000;

void require(bool ok, const std::string& message) {
    if (!ok) throw std::runtime_error(message);
}
void checkGl(const char* message) {
    const GLenum error = glGetError();
    require(error == GL_NO_ERROR, std::string(message) + " GL error " + std::to_string(error));
}

namespace room {
const auto camera = reinterpret_cast<XrPassthroughFB>(6);
const auto layer = reinterpret_cast<XrPassthroughLayerFB>(7);
bool cameraOpen = false, layerOpen = false, layerStyled = false, denyLayer = false, missingLayerFunction = false;
bool missingStyleFunction = false;
XrResult cameraCreateResult = XR_SUCCESS, layerCreateResult = XR_SUCCESS;
XrResult styleResult = XR_SUCCESS;
XrResult submitResult = XR_SUCCESS;
unsigned starts = 0;
XrEnvironmentBlendMode submittedMode{};
std::vector<XrStructureType> submittedLayers;

XrResult XRAPI_CALL create(XrSession s, const XrPassthroughCreateInfoFB* info, XrPassthroughFB* out) {
    require(s == session && !cameraOpen && info->flags == XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB,
            "running passthrough at creation");
    if (XR_FAILED(cameraCreateResult)) return cameraCreateResult;
    *out = camera;
    cameraOpen = true;
    ++starts;
    return XR_SUCCESS;
}
XrResult XRAPI_CALL createLayer(XrSession s, const XrPassthroughLayerCreateInfoFB* info, XrPassthroughLayerFB* out) {
    require(s == session && cameraOpen && info->passthrough == camera &&
            info->purpose == XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB &&
            info->flags == XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB, "running reconstruction layer");
    if (denyLayer) return XR_ERROR_NOT_PERMITTED_PASSTHROUGH_FB;
    if (XR_FAILED(layerCreateResult)) return layerCreateResult;
    *out = layer;
    layerOpen = true;
    return XR_SUCCESS;
}
XrResult XRAPI_CALL setStyle(XrPassthroughLayerFB l, const XrPassthroughStyleFB* style) {
    require(l == layer && layerOpen && style->type == XR_TYPE_PASSTHROUGH_STYLE_FB && !style->next &&
            style->textureOpacityFactor == 1.f && style->edgeColor.a == 0.f,
            "full-opacity reconstruction without edge enhancement");
    if (XR_FAILED(styleResult)) return styleResult;
    layerStyled = true;
    return XR_SUCCESS;
}
XrResult XRAPI_CALL destroyLayer(XrPassthroughLayerFB l) {
    require(l == layer && layerOpen, "destroy the active camera layer");
    layerOpen = false;
    layerStyled = false;
    return XR_SUCCESS;
}
XrResult XRAPI_CALL destroy(XrPassthroughFB p) {
    require(p == camera && cameraOpen && !layerOpen, "destroy camera after layer");
    cameraOpen = false;
    return XR_SUCCESS;
}

void verify() {
    using portal::xr::Passthrough;
    constexpr auto alpha = XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND, opaque = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    XrFrameState frame{XR_TYPE_FRAME_STATE};
    frame.shouldRender = XR_TRUE;
    frame.predictedDisplayTime = timeBase;
    XrCompositionLayerProjection scene{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
    scene.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
    scene.space = local;
    const auto fails = [](auto operation, const char* reason) {
        try { operation(); }
        catch (const std::runtime_error& error) {
            require(std::strstr(error.what(), reason) != nullptr, error.what());
            return;
        }
        throw std::runtime_error("Expected passthrough error");
    };

    Passthrough room;
    fails([&] { room.configure(instance, {opaque}, false); }, "未提供");
    fails([&] { room.configure(instance, {XR_ENVIRONMENT_BLEND_MODE_ADDITIVE}, false); }, "未提供");
    missingLayerFunction = true;
    fails([&] { room.configure(instance, {opaque}, true); }, "未提供");
    room.configure(instance, {opaque, alpha}, true);
    require(room.mode() == alpha && !room.hasUnderlay(), "core alpha when an FB entry point is missing");
    missingLayerFunction = false;
    room.configure(instance, {alpha}, false);
    room.activate(session);
    require(room.endFrame(session, frame, &scene) && submittedMode == alpha &&
            submittedLayers == std::vector<XrStructureType>{scene.type} && !cameraOpen, "core alpha passthrough");
    submitResult = XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED;
    fails([&] { room.endFrame(session, frame, &scene); }, "未能合成");
    submitResult = XR_SUCCESS;

    room.configure(instance, {opaque, alpha}, true);
    room.activate(session);
    require(room.mode() == opaque && room.hasUnderlay() && cameraOpen && layerOpen && layerStyled,
            "Swan must start the reconstruction underlay before its first scene frame");
    require(room.endFrame(session, frame, &scene) && submittedMode == opaque && submittedLayers ==
            std::vector<XrStructureType>{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB, scene.type}, "underlay precedes scene");
    require(room.endFrame(session, frame, nullptr) && submittedLayers ==
            std::vector<XrStructureType>{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB}, "room while waiting for valid views");
    frame.shouldRender = XR_FALSE;
    require(room.endFrame(session, frame, &scene) && submittedLayers.empty(), "no layers when runtime suppresses render");
    frame.shouldRender = XR_TRUE;
    const unsigned startsBeforeInterruption = starts;
    room.restart(session);
    const auto now = std::chrono::steady_clock::now();
    const auto second = std::chrono::seconds(1);
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_RECOVERABLE_ERROR_BIT_FB, true);
    require(!room.canProject(true, now) && room.endFrame(session, frame, &scene) &&
            submittedLayers == std::vector<XrStructureType>{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB},
            "recovering camera preserves the room handle and suppresses virtual objects");
    submitResult = XR_ERROR_LAYER_INVALID;
    require(!room.endFrame(session, frame, &scene), "rejected recovery frame must not tear down the session");
    submitResult = XR_SUCCESS;
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_RESTORED_ERROR_BIT_FB, true);
    require(room.canProject(true, now + second) && room.endFrame(session, frame, &scene) &&
            submittedLayers == std::vector<XrStructureType>{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB, scene.type} &&
            starts == startsBeforeInterruption + 1, "a later RESTORED event resumes the same scene and camera");
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_RECOVERABLE_ERROR_BIT_FB, true);
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_REINIT_REQUIRED_BIT_FB, true);
    require(room.canProject(true) && layerOpen && starts == startsBeforeInterruption + 2,
            "reinit during recovery replaces only the camera");
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_RECOVERABLE_ERROR_BIT_FB, true);
    require(!room.canProject(true, now) && !room.canProject(false, now + second) &&
            !room.canProject(true, now + 30 * second), "time spent in the shell does not expire recovery");
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_RECOVERABLE_ERROR_BIT_FB, true);
    require(!room.canProject(true, now + 33 * second), "allow time for a later RESTORED event");
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_RECOVERABLE_ERROR_BIT_FB |
                               XR_PASSTHROUGH_STATE_CHANGED_REINIT_REQUIRED_BIT_FB, true);
    fails([&] { room.canProject(true, now + 34 * second); }, "未能恢复");
    fails([&] { room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_NON_RECOVERABLE_ERROR_BIT_FB, true); }, "停止");
    room.release();
    require(!cameraOpen && !layerOpen, "release camera and layer");

    room.configure(instance, {opaque, alpha}, true);
    styleResult = XR_ERROR_FEATURE_UNSUPPORTED;
    room.activate(session);
    require(cameraOpen && layerOpen && !layerStyled && room.endFrame(session,frame,&scene) && submittedMode==opaque &&
            submittedLayers==std::vector<XrStructureType>{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB, scene.type},
            "B3110 style -8 must preserve both the running camera and scene in the first frame");
    styleResult = XR_SUCCESS;
    submitResult = XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED;
    require(!room.endFrame(session,frame,&scene) && room.mode()==alpha && !cameraOpen && !layerOpen,
            "compositor rejecting the explicit mode enables its advertised alpha mode");
    submitResult = XR_SUCCESS;
    room.stateChanged(session, XR_PASSTHROUGH_STATE_CHANGED_NON_RECOVERABLE_ERROR_BIT_FB, true);
    require(room.endFrame(session,frame,&scene) && submittedMode==alpha &&
            submittedLayers==std::vector<XrStructureType>{scene.type}, "late FB events cannot end the core scene");

    missingStyleFunction = true;
    room.configure(instance, {opaque}, true);
    room.activate(session);
    require(room.endFrame(session,frame,&scene) && submittedMode==opaque && room.hasUnderlay() && !layerStyled,
            "a runtime with no styling API can still provide real reconstruction");
    room.release();
    missingStyleFunction = false;

    room.configure(instance, {opaque, alpha}, true);
    cameraCreateResult = XR_ERROR_FEATURE_UNSUPPORTED;
    room.activate(session);
    require(room.mode()==alpha && !cameraOpen && room.endFrame(session,frame,&scene), "unsupported feature falls back");
    cameraCreateResult = XR_SUCCESS;
    room.configure(instance, {opaque, alpha}, true);
    layerCreateResult = XR_ERROR_FEATURE_UNSUPPORTED;
    room.activate(session);
    require(!cameraOpen && !layerOpen && room.mode()==alpha && room.endFrame(session,frame,&scene),
            "unsupported reconstruction releases the partial feature and presents the scene");
    room.configure(instance, {opaque}, true);
    fails([&] { room.activate(session); }, "创建环境透视图层");
    require(!cameraOpen && !layerOpen,"no empty opaque frame when core alpha is absent");
    layerCreateResult = XR_SUCCESS;

    room.configure(instance, {opaque, alpha}, true);
    denyLayer = true;
    fails([&] { room.activate(session); }, "拒绝");
    fails([&] { room.endFrame(session, frame, &scene); }, "正在运行");
    require(!room.hasUnderlay() && !cameraOpen && !layerOpen, "clean up partial startup after camera denial");
    denyLayer = false;
    styleResult = XR_ERROR_NOT_PERMITTED_PASSTHROUGH_FB;
    fails([&] { room.activate(session); }, "拒绝");
    fails([&] { room.endFrame(session, frame, &scene); }, "正在运行");
    require(!room.hasUnderlay() && !cameraOpen && !layerOpen, "clean up an unusable reconstruction layer");
    styleResult = XR_SUCCESS;
    room.activate(session);
    require(room.hasUnderlay(), "start cleanly after previous activation failed");
    room.release();
    std::cout << "Explicit FB camera underlay, opacity, composition order, core alpha fallback, denial and recovery passed.\n";
}
}  // namespace room

struct Camera {
    double x, y, z, yaw;
    double left, right, down, up;

    XrPosef pose() const {
        return {{0, float(std::sin(yaw / 2)), 0, float(std::cos(yaw / 2))}, {float(x), float(y), float(z)}};
    }
    XrFovf fov() const {
        return {float(std::atan(left)), float(std::atan(right)), float(std::atan(up)), float(std::atan(down))};
    }
};
const Camera capture[2] = {
    {-.061,.041,.018, .117, -.87,.72,-.75,.67},
    { .053,-.033,-.013,-.084, -.74,.91,-.61,.78}
};
const Camera display[2] = {
    {-.018,.019,.077,-.061, -.83,.87,-.72,.82},
    { .048,.026,.091, .063, -.89,.76,-.8,.73}
};

struct Patch { int x0, y0, x1, y1; double z; };
const Patch patches[2][2] = {
    {{2,6,8,11,.72}, {9,2,14,8,1.55}},
    {{8,1,15,6,.97}, {2,5,7,11,1.42}}
};
struct Mock {
    GLuint textures[2]{};
    std::vector<std::string> lifecycle;
    bool skipMethod = false, deny = false, failImages = false, badPose = false;
    uint32_t index = 1;
    XrResult startResult = XR_SUCCESS;
    XrResult acquireResult = XR_SUCCESS;
    XrTime expectedTime = timeBase;
    float nearZ = .18f, farZ = 2.2f;
} mock;

XrResult XRAPI_CALL create(XrSession s, const XrEnvironmentDepthProviderCreateInfoMETA* info,
                           XrEnvironmentDepthProviderMETA* out) {
    require(s == session && info->type == XR_TYPE_ENVIRONMENT_DEPTH_PROVIDER_CREATE_INFO_META, "create info");
    mock.lifecycle.emplace_back("create");
    if (mock.deny) return XR_ERROR_NOT_PERMITTED_PASSTHROUGH_FB;
    *out = provider;
    return XR_SUCCESS;
}
XrResult XRAPI_CALL createChain(XrEnvironmentDepthProviderMETA p, const XrEnvironmentDepthSwapchainCreateInfoMETA* info,
                                XrEnvironmentDepthSwapchainMETA* out) {
    require(p == provider && info->type == XR_TYPE_ENVIRONMENT_DEPTH_SWAPCHAIN_CREATE_INFO_META, "swapchain info");
    mock.lifecycle.emplace_back("swapchain");
    *out = swapchain;
    return XR_SUCCESS;
}
XrResult XRAPI_CALL state(XrEnvironmentDepthSwapchainMETA sc, XrEnvironmentDepthSwapchainStateMETA* out) {
    require(sc == swapchain && out->type == XR_TYPE_ENVIRONMENT_DEPTH_SWAPCHAIN_STATE_META, "state info");
    out->width = depthW;
    out->height = depthH;
    return XR_SUCCESS;
}
XrResult XRAPI_CALL images(XrEnvironmentDepthSwapchainMETA sc, uint32_t capacity, uint32_t* count,
                           XrSwapchainImageBaseHeader* out) {
    require(sc == swapchain, "image swapchain");
    *count = 2;
    if (capacity) {
        require(capacity == 2 && out, "image count");
        if (mock.failImages) return XR_ERROR_RUNTIME_FAILURE;
        auto* dest = reinterpret_cast<XrSwapchainImageOpenGLESKHR*>(out);
        for (int i = 0; i < 2; ++i) {
            require(dest[i].type == XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR, "typed EGL image");
            dest[i].image = mock.textures[i];
        }
    }
    return XR_SUCCESS;
}
XrResult XRAPI_CALL start(XrEnvironmentDepthProviderMETA p) {
    require(p == provider, "start handle");
    mock.lifecycle.emplace_back("start");
    return mock.startResult;
}
XrResult XRAPI_CALL stop(XrEnvironmentDepthProviderMETA p) {
    require(p == provider, "stop handle");
    mock.lifecycle.emplace_back("stop");
    return XR_SUCCESS;
}
XrResult XRAPI_CALL destroyChain(XrEnvironmentDepthSwapchainMETA sc) {
    require(sc == swapchain, "destroy swapchain handle");
    mock.lifecycle.emplace_back("destroy swapchain");
    return XR_SUCCESS;
}
XrResult XRAPI_CALL destroy(XrEnvironmentDepthProviderMETA p) {
    require(p == provider, "destroy provider handle");
    mock.lifecycle.emplace_back("destroy");
    return XR_SUCCESS;
}
XrResult XRAPI_CALL acquire(XrEnvironmentDepthProviderMETA p, const XrEnvironmentDepthImageAcquireInfoMETA* info,
                            XrEnvironmentDepthImageMETA* frame) {
    require(p == provider && info->type == XR_TYPE_ENVIRONMENT_DEPTH_IMAGE_ACQUIRE_INFO_META &&
            info->space == local && info->displayTime == mock.expectedTime, "LOCAL / predicted display time");
    require(frame->type == XR_TYPE_ENVIRONMENT_DEPTH_IMAGE_META, "image struct");
    if (mock.acquireResult != XR_SUCCESS) return mock.acquireResult;
    frame->swapchainIndex = mock.index;
    frame->nearZ = mock.nearZ;
    frame->farZ = mock.farZ;
    for (int i = 0; i < 2; ++i) {
        require(frame->views[i].type == XR_TYPE_ENVIRONMENT_DEPTH_IMAGE_VIEW_META, "typed eye");
        frame->views[i].fov = capture[i].fov();
        frame->views[i].pose = capture[i].pose();
    }
    if (mock.badPose) frame->views[1].pose.orientation.w = std::numeric_limits<float>::quiet_NaN();
    return XR_SUCCESS;
}

struct Target {
    EGLDisplay egl = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    GLuint fbo = 0, color = 0, depth = 0, virtualProgram = 0;

    Target() {
#ifdef __APPLE__
        auto getDisplay = reinterpret_cast<PFNEGLGETPLATFORMDISPLAYEXTPROC>(eglGetProcAddress("eglGetPlatformDisplayEXT"));
        require(getDisplay, "ANGLE platform extension");
        const EGLint metal[] = {0x3203, 0x3489, EGL_NONE};
        egl = getDisplay(0x3202, nullptr, metal);
#else
        egl = eglGetDisplay(EGL_DEFAULT_DISPLAY);
#endif
        require(egl != EGL_NO_DISPLAY && eglInitialize(egl, nullptr, nullptr) && eglBindAPI(EGL_OPENGL_ES_API),
                "initialize GLES/ANGLE");
        const EGLint configAttr[]{EGL_RENDERABLE_TYPE,EGL_OPENGL_ES3_BIT_KHR,EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_NONE};
        EGLConfig config;
        EGLint count = 0;
        require(eglChooseConfig(egl, configAttr, &config, 1, &count) && count, "choose EGL config");
        const EGLint contextAttr[]{EGL_CONTEXT_CLIENT_VERSION,3,EGL_NONE};
        const EGLint surfaceAttr[]{EGL_WIDTH,8,EGL_HEIGHT,8,EGL_NONE};
        context = eglCreateContext(egl, config, EGL_NO_CONTEXT, contextAttr);
        surface = eglCreatePbufferSurface(egl, config, surfaceAttr);
        require(context && surface && eglMakeCurrent(egl, surface, surface, context), "bind EGL context");
        glGenFramebuffers(1,&fbo);
        glBindFramebuffer(GL_FRAMEBUFFER,fbo);
        glGenRenderbuffers(1,&depth);
        glBindRenderbuffer(GL_RENDERBUFFER,depth);
        glRenderbufferStorage(GL_RENDERBUFFER,GL_DEPTH_COMPONENT24,width,height);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER,GL_DEPTH_ATTACHMENT,GL_RENDERBUFFER,depth);
        glGenTextures(1,&color);
        glBindTexture(GL_TEXTURE_2D,color);
        glTexStorage2D(GL_TEXTURE_2D,1,GL_RGBA8,width,height);
        glFramebufferTexture2D(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_TEXTURE_2D,color,0);
        require(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "eye FBO");
        glGenTextures(2,mock.textures);
        for (GLuint texture : mock.textures) {
            glBindTexture(GL_TEXTURE_2D_ARRAY,texture);
            glTexStorage3D(GL_TEXTURE_2D_ARRAY,1,GL_DEPTH_COMPONENT16,depthW,depthH,2);
            glTexParameteri(GL_TEXTURE_2D_ARRAY,GL_TEXTURE_COMPARE_MODE,GL_COMPARE_REF_TO_TEXTURE);
        }
        glBindTexture(GL_TEXTURE_2D_ARRAY,0);
        const char* vs = R"(#version 300 es
uniform float ndc;
void main() {
    vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    gl_Position = vec4(2.0 * corner - 1.0, ndc, 1.0);
})";
        const char* fs = R"(#version 300 es
precision mediump float;
out vec4 color;
void main() { color = vec4(1.0); })";
        virtualProgram = glCreateProgram();
        for (int i = 0; i != 2; ++i) {
            GLuint shader = glCreateShader(i ? GL_FRAGMENT_SHADER : GL_VERTEX_SHADER);
            glShaderSource(shader,1,i ? &fs : &vs,nullptr);
            glCompileShader(shader);
            glAttachShader(virtualProgram,shader);
            glDeleteShader(shader);
        }
        glLinkProgram(virtualProgram);
        GLint linked = 0;
        glGetProgramiv(virtualProgram,GL_LINK_STATUS,&linked);
        require(linked == GL_TRUE, "synthetic virtual plane program");
        checkGl("test startup");
    }
    void fill() {
        std::vector<GLushort> contents(depthW * depthH * 2, 0);
        // An incorrect swapchain index would occlude the entire eye.
        glBindTexture(GL_TEXTURE_2D_ARRAY,mock.textures[0]);
        glTexSubImage3D(GL_TEXTURE_2D_ARRAY,0,0,0,0,depthW,depthH,2,GL_DEPTH_COMPONENT,GL_UNSIGNED_SHORT,contents.data());
        std::fill(contents.begin(), contents.end(), 65535);
        for (int eye = 0; eye < 2; ++eye) {
            for (const auto& patch : patches[eye]) {
                const double d = (1. / mock.nearZ - 1. / patch.z) /
                                 (1. / mock.nearZ - (mock.farZ > mock.nearZ ? 1. / mock.farZ : 0.));
                for (int y = patch.y0; y < patch.y1; ++y)
                    for (int x = patch.x0; x < patch.x1; ++x)
                        contents[(eye*depthH + y)*depthW + x] = GLushort(std::lround(d*65535));
            }
        }
        glBindTexture(GL_TEXTURE_2D_ARRAY,mock.textures[1]);
        glTexSubImage3D(GL_TEXTURE_2D_ARRAY,0,0,0,0,depthW,depthH,2,GL_DEPTH_COMPONENT,GL_UNSIGNED_SHORT,contents.data());
        glBindTexture(GL_TEXTURE_2D_ARRAY,0);
        checkGl("fill synthetic D16 stereo layers");
    }
    void clear() const {
        glViewport(0,0,width,height);
        glDepthMask(GL_TRUE);
        glColorMask(GL_TRUE,GL_TRUE,GL_TRUE,GL_TRUE);
        glClearColor(.25f,.5f,.75f,0);
        glClearDepthf(1);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
    }
    void paint(float metres) const {
        constexpr float near = .025f, far = 100.f; // xr_common.h display frustum
        const float ndc = (far + near - 2 * near * far / metres) / (far - near);
        glUseProgram(virtualProgram);
        glUniform1f(glGetUniformLocation(virtualProgram,"ndc"),ndc);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);
        glDrawArrays(GL_TRIANGLE_STRIP,0,4);
    }
    std::vector<GLubyte> pixels() const {
        std::vector<GLubyte> rgba(width * height * 4);
        glReadPixels(0,0,width,height,GL_RGBA,GL_UNSIGNED_BYTE,rgba.data());
        checkGl("synthetic eye color read");
        return rgba;
    }
    ~Target() {
        glDeleteTextures(2,mock.textures);
        glDeleteTextures(1,&color);
        glDeleteRenderbuffers(1,&depth);
        glDeleteFramebuffers(1,&fbo);
        glDeleteProgram(virtualProgram);
        eglMakeCurrent(egl,EGL_NO_SURFACE,EGL_NO_SURFACE,EGL_NO_CONTEXT);
        eglDestroySurface(egl,surface);
        eglDestroyContext(egl,context);
        eglTerminate(egl);
    }
};

// Independent oracle: intersect the display eye ray with each physical rectangle
// in the capture camera's coordinates. No production projection math or shader
// code is used to determine which virtual pixels the patch must hide.
bool expectedOcclusion(int eye, int x, int y, double virtualZ, bool& onEdge) {
    const Camera& a = display[eye];
    const Camera& b = capture[eye];
    const double dx = a.left + (x+.5) / width * (a.right-a.left);
    const double dy = a.down + (y+.5) / height * (a.up-a.down);
    const double c = std::cos(a.yaw-b.yaw), s = std::sin(a.yaw-b.yaw);
    const double vx = c*dx-s, vz = -s*dx-c;
    const double cb = std::cos(b.yaw), sb = std::sin(b.yaw);
    const double ox = cb*(a.x-b.x)-sb*(a.z-b.z);
    const double oz = sb*(a.x-b.x)+cb*(a.z-b.z);
    bool covered = false;
    for (const auto& patch : patches[eye]) {
        const double t = (-patch.z-oz) / vz;
        const double u = ((ox+t*vx)/patch.z-b.left) / (b.right-b.left)*depthW;
        const double v = ((a.y-b.y+t*dy)/patch.z-b.down) / (b.up-b.down)*depthH;
        // Guard the half-ULP around D16 capture depths and rasterized boundaries.
        if (std::min({std::abs(u-patch.x0),std::abs(u-patch.x1),std::abs(v-patch.y0),
                      std::abs(v-patch.y1),std::abs(t-virtualZ)}) < .002) onEdge = true;
        if (t > 0 && t < virtualZ && u > patch.x0 && u < patch.x1 && v > patch.y0 && v < patch.y1) covered = true;
    }
    return covered;
}

bool take(EnvironmentDepth& depth) {
    return depth.acquire(local, ++mock.expectedTime);
}
bool draw(EnvironmentDepth& depth, int eye) {
    const auto view = portal::xr::viewMatrix(display[eye].pose());
    const auto projection = portal::xr::projectionMatrix(display[eye].fov());
    return depth.drawEye(eye, view.data(), projection.data());
}
size_t measure(EnvironmentDepth& depth, Target& target) {
    size_t checked = 0, totalCovered = 0;
    for (float depthFar : {2.2f, 0.f, std::numeric_limits<float>::infinity()}) {
        mock.farZ = depthFar;
        target.fill();
        require(take(depth), "acquire finite or infinite depth");
        for (int eye = 0; eye < 2; ++eye) {
            for (float z : {.4f,.85f,1.12f,1.67f,2.8f}) {
                target.clear();
                const auto before = target.pixels();
                require(draw(depth,eye), "draw actual environment depth");
                require(target.pixels() == before, "room pass altered the color / passthrough alpha");
                target.paint(z);
                const auto rgba = target.pixels();
                size_t wrong = 0, covered = 0;
                for (int y = 0; y < height; ++y) for (int x = 0; x < width; ++x) {
                    bool onEdge = false;
                    const bool occluded = expectedOcclusion(eye,x,y,z,onEdge);
                    if (onEdge) continue;
                    const bool visible = rgba[(y*width+x)*4+3] != 0;
                    wrong += occluded == visible;
                    covered += occluded;
                    ++checked;
                }
                require(wrong == 0, std::to_string(wrong) + " incorrect pixels: eye " +
                        std::to_string(eye) + " virtual z " + std::to_string(z) + " far " + std::to_string(depthFar));
                totalCovered += covered;
            }
        }
    }
    require(totalCovered > 40000, "test did not exercise enough occluded pixels");
    std::cout << "D16 stereo / D24 eye: " << checked << " pixel comparisons, " << totalCovered
              << " behind real patches; color and alpha unchanged by every prepass.\n";
    return checked;
}

void verify() {
    Target target;
    EnvironmentDepth depth;
    mock.skipMethod = true;
    require(!depth.start(instance,session) && mock.lifecycle.empty(), "extension without all entry points");
    depth.release();
    mock.skipMethod = false;
    mock.deny = true;
    require(!depth.start(instance,session) && !depth.start(instance,session) &&
            mock.lifecycle == std::vector<std::string>{"create"}, "denied consent and no retry loop");
    depth.release();
    mock.deny = false;
    mock.failImages = true;
    mock.lifecycle.clear();
    require(!depth.start(instance,session) && mock.lifecycle ==
            std::vector<std::string>{"create","swapchain","destroy swapchain","destroy"}, "partial startup cleanup");
    depth.release();
    mock.failImages = false;
    mock.lifecycle.clear();
    mock.startResult = XR_SESSION_LOSS_PENDING;
    require(!depth.start(instance,session) && mock.lifecycle ==
            std::vector<std::string>{"create","swapchain","start","stop","destroy swapchain","destroy"},
            "qualified start success must stop before destruction");
    depth.release();
    mock.startResult = XR_SUCCESS;
    mock.lifecycle.clear();
    require(depth.start(instance,session) && depth.start(instance,session) &&
            mock.lifecycle == std::vector<std::string>{"create","swapchain","start"}, "idempotent provider start");
    measure(depth,target);
    mock.acquireResult = XR_ENVIRONMENT_DEPTH_NOT_AVAILABLE_META;
    require(!take(depth) && !draw(depth,0) && !draw(depth,1), "positive NOT_AVAILABLE reused a stale image");
    target.clear();
    target.paint(2.8f);
    const auto fallback = target.pixels();
    for (size_t offset = 3; offset < fallback.size(); offset += 4) require(fallback[offset] == 255,"fallback drawing");
    mock.acquireResult = XR_SUCCESS;
    mock.index = 2;
    require(!take(depth) && !draw(depth,0), "out-of-range swapchain index");
    mock.index = 1;
    mock.badPose = true;
    require(!take(depth) && !draw(depth,0), "malformed right eye must skip both eyes");
    mock.badPose = false;
    mock.farZ = mock.nearZ;
    require(!take(depth), "equal clip planes");
    mock.farZ = std::numeric_limits<float>::quiet_NaN();
    require(!take(depth), "NaN far clip plane");
    mock.farZ = 2.2f;
    require(take(depth), "frame recovery after malformed metadata");
    mock.acquireResult = XR_ERROR_NOT_PERMITTED_PASSTHROUGH_FB;
    require(!take(depth) && !draw(depth,1) && !depth.start(instance,session) &&
            mock.lifecycle == std::vector<std::string>{"create","swapchain","start","stop","destroy swapchain","destroy"},
            "revocation must stop and release the provider");
    for (GLuint texture : mock.textures) {
        require(glIsTexture(texture), "runtime-owned texture destroyed");
        glBindTexture(GL_TEXTURE_2D_ARRAY,texture);
        GLint compare = GL_NONE;
        glGetTexParameteriv(GL_TEXTURE_2D_ARRAY,GL_TEXTURE_COMPARE_MODE,&compare);
        require(compare == GL_COMPARE_REF_TO_TEXTURE, "runtime texture parameters modified");
    }
    glBindTexture(GL_TEXTURE_2D_ARRAY,0);
    depth.release();
    mock.acquireResult = XR_SUCCESS;
    mock.lifecycle.clear();
    require(depth.start(instance,session) && take(depth) && draw(depth,1), "session restart");
    depth.release();
    depth.release();
    require(mock.lifecycle == std::vector<std::string>{"create","swapchain","start","stop","destroy swapchain","destroy"},
            "restart cleanup order");
    std::cout << "Missing extension entry, denial, partial startup, loss during startup, late image, bad metadata, revocation, "
                 "restart and runtime texture ownership passed.\n";
}
}  // namespace

extern "C" XRAPI_ATTR XrResult XRAPI_CALL xrGetInstanceProcAddr(XrInstance i, const char* name, PFN_xrVoidFunction* out) {
    require(i == instance, "extension resolution instance");
    struct Entry { const char* name; PFN_xrVoidFunction function; };
    const Entry entries[] = {
        {"xrCreateEnvironmentDepthProviderMETA",reinterpret_cast<PFN_xrVoidFunction>(create)},
        {"xrDestroyEnvironmentDepthProviderMETA",reinterpret_cast<PFN_xrVoidFunction>(destroy)},
        {"xrStartEnvironmentDepthProviderMETA",reinterpret_cast<PFN_xrVoidFunction>(start)},
        {"xrStopEnvironmentDepthProviderMETA",reinterpret_cast<PFN_xrVoidFunction>(stop)},
        {"xrCreateEnvironmentDepthSwapchainMETA",reinterpret_cast<PFN_xrVoidFunction>(createChain)},
        {"xrDestroyEnvironmentDepthSwapchainMETA",reinterpret_cast<PFN_xrVoidFunction>(destroyChain)},
        {"xrGetEnvironmentDepthSwapchainStateMETA",reinterpret_cast<PFN_xrVoidFunction>(state)},
        {"xrEnumerateEnvironmentDepthSwapchainImagesMETA",reinterpret_cast<PFN_xrVoidFunction>(images)},
        {"xrAcquireEnvironmentDepthImageMETA",reinterpret_cast<PFN_xrVoidFunction>(acquire)},
        {"xrCreatePassthroughFB",reinterpret_cast<PFN_xrVoidFunction>(room::create)},
        {"xrDestroyPassthroughFB",reinterpret_cast<PFN_xrVoidFunction>(room::destroy)},
        {"xrCreatePassthroughLayerFB",reinterpret_cast<PFN_xrVoidFunction>(room::createLayer)},
        {"xrDestroyPassthroughLayerFB",reinterpret_cast<PFN_xrVoidFunction>(room::destroyLayer)},
        {"xrPassthroughLayerSetStyleFB",reinterpret_cast<PFN_xrVoidFunction>(room::setStyle)}
    };
    for (const auto& entry : entries) {
        if (std::strcmp(entry.name,name) == 0 && !(mock.skipMethod && std::strcmp(name,entries[8].name) == 0) &&
            !(room::missingLayerFunction && std::strcmp(name, "xrCreatePassthroughLayerFB") == 0) &&
            !(room::missingStyleFunction && std::strcmp(name, "xrPassthroughLayerSetStyleFB") == 0)) {
            *out = entry.function;
            return XR_SUCCESS;
        }
    }
    *out = nullptr;
    return XR_ERROR_FUNCTION_UNSUPPORTED;
}
extern "C" XRAPI_ATTR XrResult XRAPI_CALL xrEndFrame(XrSession s, const XrFrameEndInfo* end) {
    require(s == session && end->displayTime == timeBase && end->type == XR_TYPE_FRAME_END_INFO, "frame identity");
    room::submittedMode = end->environmentBlendMode;
    room::submittedLayers.clear();
    for (uint32_t i = 0; i < end->layerCount; ++i) {
        const auto* item = end->layers[i];
        room::submittedLayers.push_back(item->type);
        if (item->type == XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB) {
            const auto* background = reinterpret_cast<const XrCompositionLayerPassthroughFB*>(item);
            require(background->space == XR_NULL_HANDLE && background->layerHandle == room::layer && room::layerOpen &&
                    background->flags == XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT,
                    "runtime-owned reconstruction underlay");
        } else if (item->type == XR_TYPE_COMPOSITION_LAYER_PROJECTION) {
            require(item->space == local, "restored projection keeps its original space");
        }
    }
    return room::submitResult;
}
extern "C" int __android_log_print(int, const char*, const char* format, ...) {
    va_list args;
    va_start(args,format);
    int count = std::vfprintf(stderr,format,args);
    va_end(args);
    std::fputc('\n',stderr);
    return count;
}
void verifyOpticalPickup();
int main() {
    try { room::verify(); verifyOpticalPickup(); verify(); }
    catch (const std::exception& e) { std::cerr << e.what() << '\n'; return 1; }
    return 0;
}
