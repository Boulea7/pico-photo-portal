#include "xr_graphics.h"
#include "environment_depth.h"

#include <EGL/eglext.h>
#include <algorithm>

namespace portal::xr {

namespace {
void requireEgl(bool success, const char* operation) {
    if (!success) {
        throw std::runtime_error(std::string(operation) + " (EGL " + std::to_string(eglGetError()) + ")");
    }
}

int64_t colorFormat(XrSession session) {
    uint32_t count = 0;
    check(xrEnumerateSwapchainFormats(session, 0, &count, nullptr), "xrEnumerateSwapchainFormats");
    std::vector<int64_t> formats(count);
    check(xrEnumerateSwapchainFormats(session, count, &count, formats.data()), "xrEnumerateSwapchainFormats");
    for (int64_t requested : {GL_SRGB8_ALPHA8, GL_RGBA8}) {
        if (std::find(formats.begin(), formats.end(), requested) != formats.end()) return requested;
    }
    throw std::runtime_error("The runtime has no RGBA8 projection swapchain format");
}
}  // namespace

void Graphics::createContext(XrInstance instance, XrSystemId system) {
    auto getRequirements = resolve<PFN_xrGetOpenGLESGraphicsRequirementsKHR>(
        instance, "xrGetOpenGLESGraphicsRequirementsKHR");
    if (!getRequirements) throw std::runtime_error("OpenXR has no OpenGL ES graphics requirements");
    XrGraphicsRequirementsOpenGLESKHR requirements{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
    check(getRequirements(instance, system, &requirements), "xrGetOpenGLESGraphicsRequirementsKHR");

    display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    requireEgl(display_ != EGL_NO_DISPLAY && eglInitialize(display_, nullptr, nullptr), "eglInitialize");
    requireEgl(eglBindAPI(EGL_OPENGL_ES_API), "eglBindAPI");
    const EGLint attributes[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR,
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
    EGLint count = 0;
    requireEgl(eglChooseConfig(display_, attributes, &config_, 1, &count) && count > 0, "eglChooseConfig");
    const EGLint contextAttributes[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, contextAttributes);
    requireEgl(context_ != EGL_NO_CONTEXT, "eglCreateContext");
    // The compositor owns the presentation surfaces. A small pbuffer keeps our
    // GL context current while Android recreates or hides its activity window.
    const EGLint pbufferAttributes[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    surface_ = eglCreatePbufferSurface(display_, config_, pbufferAttributes);
    requireEgl(surface_ != EGL_NO_SURFACE, "eglCreatePbufferSurface");
    requireEgl(eglMakeCurrent(display_, surface_, surface_, context_), "eglMakeCurrent");
    GLint major = 0, minor = 0;
    glGetIntegerv(GL_MAJOR_VERSION, &major);
    glGetIntegerv(GL_MINOR_VERSION, &minor);
    if (XR_MAKE_VERSION(major, minor, 0) < requirements.minApiVersionSupported) {
        throw std::runtime_error("OpenGL ES context is older than the runtime minimum");
    }
}

XrGraphicsBindingOpenGLESAndroidKHR Graphics::binding() const {
    XrGraphicsBindingOpenGLESAndroidKHR result{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
    result.display = display_;
    result.config = config_;
    result.context = context_;
    return result;
}

void Graphics::createEyes(XrInstance instance, XrSystemId system, XrSession session) {
    uint32_t count = 0;
    constexpr auto stereo = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
    check(xrEnumerateViewConfigurationViews(instance, system, stereo, 0, &count, nullptr),
          "xrEnumerateViewConfigurationViews");
    if (count != eyes_.size()) throw std::runtime_error("The runtime has no stereo view pair");
    std::array<XrViewConfigurationView, 2> views{};
    for (auto& v : views) v.type = XR_TYPE_VIEW_CONFIGURATION_VIEW;
    check(xrEnumerateViewConfigurationViews(instance, system, stereo, count, &count, views.data()),
          "xrEnumerateViewConfigurationViews");

    const int64_t format = colorFormat(session);
    for (size_t i = 0; i < eyes_.size(); ++i) {
        Eye& eye = eyes_[i];
        eye.width = static_cast<int32_t>(views[i].recommendedImageRectWidth);
        eye.height = static_cast<int32_t>(views[i].recommendedImageRectHeight);
        XrSwapchainCreateInfo info{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        info.usageFlags = XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
        info.format = format;
        info.sampleCount = 1;
        info.width = eye.width;
        info.height = eye.height;
        info.faceCount = info.arraySize = info.mipCount = 1;
        check(xrCreateSwapchain(session, &info, &eye.swapchain), "xrCreateSwapchain");

        uint32_t imageCount = 0;
        check(xrEnumerateSwapchainImages(eye.swapchain, 0, &imageCount, nullptr), "xrEnumerateSwapchainImages");
        if (imageCount == 0) throw std::runtime_error("The runtime supplied an empty swapchain");
        eye.images.resize(imageCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
        check(xrEnumerateSwapchainImages(eye.swapchain, imageCount, &imageCount,
                reinterpret_cast<XrSwapchainImageBaseHeader*>(eye.images.data())), "xrEnumerateSwapchainImages");
        glGenFramebuffers(1, &eye.framebuffer);
        glGenRenderbuffers(1, &eye.depth);
        glBindRenderbuffer(GL_RENDERBUFFER, eye.depth);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, eye.width, eye.height);
        if (glGetError() != GL_NO_ERROR) throw std::runtime_error("Cannot allocate the eye depth buffer");
        __android_log_print(ANDROID_LOG_INFO, logTag, "Eye %zu: %dx%d, %u images, GL format 0x%llx",
                            i, eye.width, eye.height, imageCount, static_cast<long long>(format));
    }
    glBindRenderbuffer(GL_RENDERBUFFER, 0);
}

bool Graphics::drawEye(size_t index, const XrView& view, bool transparent, SceneRenderer& renderer,
                       EnvironmentDepth* environment, XrCompositionLayerProjectionView& layer) {
    Eye& eye = eyes_[index];
    uint32_t image = 0;
    XrSwapchainImageAcquireInfo acquire{XR_TYPE_SWAPCHAIN_IMAGE_ACQUIRE_INFO};
    check(xrAcquireSwapchainImage(eye.swapchain, &acquire, &image), "xrAcquireSwapchainImage");
    XrSwapchainImageWaitInfo wait{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
    wait.timeout = XR_INFINITE_DURATION;
    check(xrWaitSwapchainImage(eye.swapchain, &wait), "xrWaitSwapchainImage");

    glBindFramebuffer(GL_FRAMEBUFFER, eye.framebuffer);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, eye.images.at(image).image, 0);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, eye.depth);
    if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) {
        throw std::runtime_error("Incomplete eye framebuffer");
    }
    glViewport(0, 0, eye.width, eye.height);
    glDisable(GL_SCISSOR_TEST);
    glDepthMask(GL_TRUE);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glClearDepthf(1.f);
    if (transparent) glClearColor(0, 0, 0, 0);
    else glClearColor(.025f, .035f, .045f, 1.f);
    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
    const Matrix eyeView = viewMatrix(view.pose);
    const Matrix projection = projectionMatrix(view.fov);
    // Environment geometry and optical hands both write the same eye depth
    // attachment before virtual content, leaving the passthrough color intact.
    const bool depthSubmitted = environment && environment->drawEye(index, eyeView.data(), projection.data());
    renderer.drawEye(eyeView.data(), projection.data(), eye.width, eye.height);

    glBindFramebuffer(GL_FRAMEBUFFER, eye.framebuffer);
    const GLenum discard = GL_DEPTH_ATTACHMENT;
    glInvalidateFramebuffer(GL_FRAMEBUFFER, 1, &discard);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glFlush();
    XrSwapchainImageReleaseInfo release{XR_TYPE_SWAPCHAIN_IMAGE_RELEASE_INFO};
    check(xrReleaseSwapchainImage(eye.swapchain, &release), "xrReleaseSwapchainImage");

    layer = {XR_TYPE_COMPOSITION_LAYER_PROJECTION_VIEW};
    layer.pose = view.pose;
    layer.fov = view.fov;
    layer.subImage.swapchain = eye.swapchain;
    layer.subImage.imageRect.extent = {eye.width, eye.height};
    return depthSubmitted;
}

void Graphics::releaseEyes() {
    for (Eye& eye : eyes_) {
        if (eye.framebuffer) glDeleteFramebuffers(1, &eye.framebuffer);
        if (eye.depth) glDeleteRenderbuffers(1, &eye.depth);
        if (eye.swapchain) xrDestroySwapchain(eye.swapchain);
        eye = {};
    }
}

Graphics::~Graphics() {
    if (display_ == EGL_NO_DISPLAY) return;
    eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
    if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
    eglTerminate(display_);
}

}  // namespace portal::xr
