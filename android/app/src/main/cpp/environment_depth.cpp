#include "environment_depth.h"
#include "scene_math.h"

#include <algorithm>
#include <limits>
#include <new>

namespace portal::xr {
namespace {

// Each depth sample covers its own angular footprint. Adjacent foreground
// and background depths never become an invented triangle across an edge.
constexpr char vertex[] = R"(#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2DArray room;
uniform mat4 clipFromDepth;
uniform vec4 tangents;
uniform vec2 inverseZ;
uniform ivec2 grid;
uniform int eye;
void main() {
    ivec2 cell = ivec2(gl_InstanceID % grid.x, gl_InstanceID / grid.x);
    ivec2 size = textureSize(room, 0).xy;
    vec2 center = (vec2(cell) + 0.5) / vec2(grid);
    float d = texelFetch(room, ivec3(ivec2(center * vec2(size)), eye), 0).r;
    // A saturated far-plane sample supplies no reliable occluding surface.
    if (d >= 1.0) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        return;
    }
    vec2 corner = vec2(gl_VertexID & 1, gl_VertexID >> 1);
    vec2 uv = (vec2(cell) + corner) / vec2(grid);
    vec2 ray = mix(tangents.xz, tangents.yw, uv);
    // OpenGL D16 is linear in reciprocal axial distance. Scaling the entire
    // homogeneous position by 1/Z avoids dividing by very small far depths.
    gl_Position = clipFromDepth * vec4(ray, -1.0, mix(inverseZ.x, inverseZ.y, d));
}
)";
constexpr char fragment[] = R"(#version 300 es
precision mediump float;
out vec4 unusedColor;
void main() { unusedColor = vec4(0.0); }
)";

GLuint compile(GLenum type, const char* source) {
    const GLuint shader = glCreateShader(type);
    if (!shader) return 0;
    glShaderSource(shader, 1, &source, nullptr);
    glCompileShader(shader);
    GLint compiled = GL_FALSE;
    glGetShaderiv(shader, GL_COMPILE_STATUS, &compiled);
    if (compiled) return shader;
    char message[512]{};
    glGetShaderInfoLog(shader, sizeof(message), nullptr, message);
    __android_log_print(ANDROID_LOG_WARN, logTag, "Environment depth shader: %s", message);
    glDeleteShader(shader);
    return 0;
}

bool depthCamera(const XrEnvironmentDepthImageViewMETA& view, Matrix& localFromDepth,
                 std::array<float, 4>& tangents) {
    const XrPosef& pose = view.pose;
    const auto& q = pose.orientation;
    const float norm = q.x*q.x + q.y*q.y + q.z*q.z + q.w*q.w;
    if (!(std::abs(norm - 1.f) < .001f) || !std::isfinite(pose.position.x) ||
        !std::isfinite(pose.position.y) || !std::isfinite(pose.position.z)) return false;
    const auto& f = view.fov;
    constexpr float halfPi = 1.5707963267948966f;
    if (!(f.angleLeft > -halfPi && f.angleLeft < f.angleRight && f.angleRight < halfPi &&
          f.angleDown > -halfPi && f.angleDown < f.angleUp && f.angleUp < halfPi)) return false;
    tangents = {std::tan(f.angleLeft), std::tan(f.angleRight), std::tan(f.angleDown), std::tan(f.angleUp)};
    localFromDepth = viewMatrix(inverse(pose));
    return true;
}

}  // namespace

bool EnvironmentDepth::loadFunctions(XrInstance instance) {
    createProvider_ = resolve<PFN_xrCreateEnvironmentDepthProviderMETA>(instance, "xrCreateEnvironmentDepthProviderMETA");
    destroyProvider_ = resolve<PFN_xrDestroyEnvironmentDepthProviderMETA>(instance, "xrDestroyEnvironmentDepthProviderMETA");
    startProvider_ = resolve<PFN_xrStartEnvironmentDepthProviderMETA>(instance, "xrStartEnvironmentDepthProviderMETA");
    stopProvider_ = resolve<PFN_xrStopEnvironmentDepthProviderMETA>(instance, "xrStopEnvironmentDepthProviderMETA");
    createSwapchain_ = resolve<PFN_xrCreateEnvironmentDepthSwapchainMETA>(instance, "xrCreateEnvironmentDepthSwapchainMETA");
    destroySwapchain_ = resolve<PFN_xrDestroyEnvironmentDepthSwapchainMETA>(instance, "xrDestroyEnvironmentDepthSwapchainMETA");
    getState_ = resolve<PFN_xrGetEnvironmentDepthSwapchainStateMETA>(instance, "xrGetEnvironmentDepthSwapchainStateMETA");
    enumerate_ = resolve<PFN_xrEnumerateEnvironmentDepthSwapchainImagesMETA>(instance, "xrEnumerateEnvironmentDepthSwapchainImagesMETA");
    acquire_ = resolve<PFN_xrAcquireEnvironmentDepthImageMETA>(instance, "xrAcquireEnvironmentDepthImageMETA");
    return createProvider_ && destroyProvider_ && startProvider_ && stopProvider_ && createSwapchain_ &&
           destroySwapchain_ && getState_ && enumerate_ && acquire_;
}

bool EnvironmentDepth::prepareDrawing() {
    const GLuint vs = compile(GL_VERTEX_SHADER, vertex);
    const GLuint fs = compile(GL_FRAGMENT_SHADER, fragment);
    if (vs && fs) {
        program_ = glCreateProgram();
        glAttachShader(program_, vs);
        glAttachShader(program_, fs);
        glLinkProgram(program_);
    }
    if (vs) glDeleteShader(vs);
    if (fs) glDeleteShader(fs);
    if (!program_) return false;
    GLint linked = GL_FALSE;
    glGetProgramiv(program_, GL_LINK_STATUS, &linked);
    if (!linked) return false;
    clip_ = glGetUniformLocation(program_, "clipFromDepth");
    tangents_ = glGetUniformLocation(program_, "tangents");
    inverseZ_ = glGetUniformLocation(program_, "inverseZ");
    eye_ = glGetUniformLocation(program_, "eye");
    grid_ = glGetUniformLocation(program_, "grid");
    glUseProgram(program_);
    glUniform1i(glGetUniformLocation(program_, "room"), 0);
    glUseProgram(0);
    glGenVertexArrays(1, &vao_);
    glGenSamplers(1, &sampler_);
    // Override filtering/compare through our own sampler; the runtime owns
    // the swapchain textures, including their texture parameters and storage.
    glSamplerParameteri(sampler_, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glSamplerParameteri(sampler_, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glSamplerParameteri(sampler_, GL_TEXTURE_COMPARE_MODE, GL_NONE);
    return vao_ && sampler_ && glGetError() == GL_NO_ERROR;
}

bool EnvironmentDepth::fail(const char* operation, int result) {
    __android_log_print(ANDROID_LOG_WARN, logTag, "Environment depth unavailable: %s (%d)", operation, result);
    release();
    // Re-enter on the next explicit lifecycle/permission transition.
    blocked_ = true;
    return false;
}

bool EnvironmentDepth::start(XrInstance instance, XrSession session) {
    if (started_) return true;
    if (blocked_ || !session || !instance) return false;
    if (!loadFunctions(instance)) return fail("extension entry points", XR_ERROR_FUNCTION_UNSUPPORTED);
    XrEnvironmentDepthProviderCreateInfoMETA create{XR_TYPE_ENVIRONMENT_DEPTH_PROVIDER_CREATE_INFO_META};
    XrResult result = createProvider_(session, &create, &provider_);
    if (result != XR_SUCCESS || !provider_) return fail("create provider", result);
    XrEnvironmentDepthSwapchainCreateInfoMETA info{XR_TYPE_ENVIRONMENT_DEPTH_SWAPCHAIN_CREATE_INFO_META};
    result = createSwapchain_(provider_, &info, &swapchain_);
    if (result != XR_SUCCESS || !swapchain_) return fail("create swapchain", result);
    XrEnvironmentDepthSwapchainStateMETA state{XR_TYPE_ENVIRONMENT_DEPTH_SWAPCHAIN_STATE_META};
    result = getState_(swapchain_, &state);
    if (result != XR_SUCCESS || !state.width || !state.height) return fail("swapchain dimensions", result);
    // Bound vertex work independently of the sensor's native resolution.
    // Small depth maps retain one angular footprint per source texel.
    const double scale = std::min(1., 256. / std::max(state.width, state.height));
    columns_ = std::max(1, static_cast<int>(std::lround(state.width * scale)));
    rows_ = std::max(1, static_cast<int>(std::lround(state.height * scale)));
    uint32_t count = 0;
    result = enumerate_(swapchain_, 0, &count, nullptr);
    if (result != XR_SUCCESS || !count) return fail("swapchain image count", result);
    try {
        images_.resize(count, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
    } catch (const std::bad_alloc&) {
        return fail("allocate image handles", XR_ERROR_OUT_OF_MEMORY);
    }
    result = enumerate_(swapchain_, count, &count, reinterpret_cast<XrSwapchainImageBaseHeader*>(images_.data()));
    if (result != XR_SUCCESS || count != images_.size()) return fail("enumerate GLES images", result);
    for (const auto& image : images_) if (!image.image) return fail("missing texture", XR_ERROR_RUNTIME_FAILURE);
    if (!prepareDrawing()) return fail("prepare depth drawing", XR_ERROR_GRAPHICS_DEVICE_INVALID);
    result = startProvider_(provider_);
    // XR_SESSION_LOSS_PENDING still started the provider; stop it on teardown.
    started_ = XR_SUCCEEDED(result);
    if (result != XR_SUCCESS) return fail("start provider", result);
    return true;
}

bool EnvironmentDepth::acquire(XrSpace local, XrTime predictedDisplayTime) {
    frameTexture_ = 0;
    if (!started_ || !local) return false;
    XrEnvironmentDepthImageAcquireInfoMETA info{XR_TYPE_ENVIRONMENT_DEPTH_IMAGE_ACQUIRE_INFO_META};
    info.space = local;
    info.displayTime = predictedDisplayTime;
    XrEnvironmentDepthImageMETA frame{XR_TYPE_ENVIRONMENT_DEPTH_IMAGE_META};
    for (auto& view : frame.views) view.type = XR_TYPE_ENVIRONMENT_DEPTH_IMAGE_VIEW_META;
    const XrResult result = acquire_(provider_, &info, &frame);
    if (result == XR_ENVIRONMENT_DEPTH_NOT_AVAILABLE_META) return false;
    if (result != XR_SUCCESS) return fail("acquire depth image", result);
    if (frame.swapchainIndex >= images_.size() || !(std::isfinite(frame.nearZ) && frame.nearZ > 0) ||
        std::isnan(frame.farZ) || frame.farZ == frame.nearZ) return false;
    // The extension uses far < near as its infinity sentinel. Some runtimes
    // supply positive IEEE infinity, which yields the same reciprocal limit.
    inverseNear_ = 1.f / frame.nearZ;
    inverseFar_ = frame.farZ > frame.nearZ ? 1.f / frame.farZ : 0.f;
    if (!std::isfinite(inverseNear_)) return false;
    for (size_t eye = 0; eye < cameras_.size(); ++eye) {
        if (!depthCamera(frame.views[eye], cameras_[eye].localFromDepth, cameras_[eye].tangents)) return false;
    }
    frameTexture_ = images_[frame.swapchainIndex].image;
    return true;
}

bool EnvironmentDepth::drawEye(size_t eye, const float* eyeView, const float* eyeProjection) {
    if (!frameTexture_ || eye >= cameras_.size() || !eyeView || !eyeProjection) return false;
    const auto& camera = cameras_[eye];
    const auto eyeFromDepth = scene::product(eyeView, camera.localFromDepth.data());
    const auto clipFromDepth = scene::product(eyeProjection, eyeFromDepth.data());
    glEnable(GL_DEPTH_TEST);
    glDepthFunc(GL_LESS);
    glDepthMask(GL_TRUE);
    glColorMask(GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
    glDisable(GL_CULL_FACE);
    glUseProgram(program_);
    glBindVertexArray(vao_);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D_ARRAY, frameTexture_);
    glBindSampler(0, sampler_);
    glUniformMatrix4fv(clip_, 1, GL_FALSE, clipFromDepth.data());
    glUniform4fv(tangents_, 1, camera.tangents.data());
    glUniform2f(inverseZ_, inverseNear_, inverseFar_);
    glUniform2i(grid_, columns_, rows_);
    glUniform1i(eye_, static_cast<GLint>(eye));
    glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, columns_ * rows_);
    gpuUsed_ = true;
    glBindSampler(0, 0);
    glBindTexture(GL_TEXTURE_2D_ARRAY, 0);
    glBindVertexArray(0);
    glUseProgram(0);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    const GLenum error = glGetError();
    return error == GL_NO_ERROR || fail("submit depth drawing", static_cast<int>(error));
}

void EnvironmentDepth::release() {
    frameTexture_ = 0;
    if (started_) stopProvider_(provider_);
    // Required by xrDestroyEnvironmentDepthSwapchainMETA. No synchronizing
    // readback or copy occurs on the per-frame path.
    if (gpuUsed_) glFinish();
    if (swapchain_) destroySwapchain_(swapchain_);
    if (provider_) destroyProvider_(provider_);
    if (program_) glDeleteProgram(program_);
    if (sampler_) glDeleteSamplers(1, &sampler_);
    if (vao_) glDeleteVertexArrays(1, &vao_);
    swapchain_ = XR_NULL_HANDLE;
    provider_ = XR_NULL_HANDLE;
    program_ = sampler_ = vao_ = 0;
    images_.clear();
    started_ = gpuUsed_ = blocked_ = false;
}

}  // namespace portal::xr
