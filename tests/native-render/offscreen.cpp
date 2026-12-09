#include "scene_renderer.h"

#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>

#include <array>
#include <cmath>
#include <fstream>
#include <iostream>
#include <iterator>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

namespace {
constexpr int w = 640, h = 512;
using Matrix = std::array<float, 16>;
using Point = std::array<float, 3>;

void require(bool ok, const char* operation) {
    if (!ok) throw std::runtime_error(operation);
}

void checkGl(const char* operation) {
    const GLenum error = glGetError();
    if (error != GL_NO_ERROR) {
        std::ostringstream message;
        message << operation << " GL error 0x" << std::hex << error;
        throw std::runtime_error(message.str());
    }
}

Matrix view(float x, float yaw=0) {
    const float c=std::cos(yaw), s=std::sin(yaw);
    return {c,0,s,0, 0,1,0,0, -s,0,c,0, -x*c,0,-x*s,1};
}

// Parallel eye axes with an independently supplied horizontal principal point.
Matrix projection(float horizontalOffset) {
    constexpr float near = .025f, far = 100.f;
    return {1.08f,0,0,0, 0,1.08f*w/h,0,0, horizontalOffset,0,-(far+near)/(far-near),-1,
            0,0,-2*far*near/(far-near),0};
}

struct Offscreen {
    EGLDisplay display = EGL_NO_DISPLAY;
    EGLContext context = EGL_NO_CONTEXT;
    EGLSurface surface = EGL_NO_SURFACE;
    GLuint fbo = 0, color = 0, depth = 0;

    Offscreen() {
#if defined(__APPLE__)
        // Android Emulator's host ANGLE has a native Metal backend on macOS.
        constexpr EGLenum platformAngle = 0x3202;
        constexpr EGLint platformType = 0x3203, metal = 0x3489;
        const EGLint platformOptions[] = {platformType, metal, EGL_NONE};
        auto getDisplay = reinterpret_cast<PFNEGLGETPLATFORMDISPLAYEXTPROC>(
            eglGetProcAddress("eglGetPlatformDisplayEXT"));
        require(getDisplay != nullptr, "eglGetPlatformDisplayEXT");
        display = getDisplay(platformAngle, nullptr, platformOptions);
#else
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
#endif
        require(display != EGL_NO_DISPLAY && eglInitialize(display, nullptr, nullptr), "eglInitialize");
        require(eglBindAPI(EGL_OPENGL_ES_API), "eglBindAPI");
        EGLint attrs[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT_KHR, EGL_SURFACE_TYPE,
            EGL_PBUFFER_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
            EGL_ALPHA_SIZE, 8, EGL_NONE};
        EGLConfig config;
        EGLint count = 0;
        require(eglChooseConfig(display, attrs, &config, 1, &count) && count, "eglChooseConfig");
        const EGLint contextAttrs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttrs);
        const EGLint surfaceAttrs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        surface = eglCreatePbufferSurface(display, config, surfaceAttrs);
        require(context != EGL_NO_CONTEXT && surface != EGL_NO_SURFACE &&
                eglMakeCurrent(display, surface, surface, context), "eglMakeCurrent");

        // Same preferred color attachment and depth format as xr_graphics.cpp.
        glGenTextures(1, &color);
        glBindTexture(GL_TEXTURE_2D, color);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_SRGB8_ALPHA8, w, h);
        glBindTexture(GL_TEXTURE_2D, 0);
        glGenRenderbuffers(1, &depth);
        glBindRenderbuffer(GL_RENDERBUFFER, depth);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, w, h);
        glGenFramebuffers(1, &fbo);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, depth);
        require(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "eye framebuffer");
        checkGl("offscreen context");
    }

    void readEye(portal::SceneRenderer& renderer, float eyeX, float horizontalOffset, const std::string& path,
                 bool depthCovered) const {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glViewport(0, 0, w, h);
        glDisable(GL_SCISSOR_TEST);
        glDepthMask(GL_TRUE);
        glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
        glClearColor(0, 0, 0, 0);
        glClearDepthf(depthCovered ? 0.f : 1.f);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        renderer.drawEye(view(eyeX).data(), projection(horizontalOffset).data(), w, h);
        checkGl("drawEye");
        std::vector<uint8_t> rgba(w * h * 4);
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
        checkGl("glReadPixels");
        std::ofstream output(path, std::ios::binary);
        output.write(reinterpret_cast<const char*>(rgba.data()), rgba.size());
        require(output.good(), "write eye pixels");
    }

    ~Offscreen() {
        glDeleteFramebuffers(1, &fbo);
        glDeleteRenderbuffers(1, &depth);
        glDeleteTextures(1, &color);
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(display, surface);
        eglDestroyContext(display, context);
        eglTerminate(display);
    }
};

std::vector<uint8_t> bytes(const std::string& file) {
    std::ifstream input(file, std::ios::binary);
    require(input.good(), "open asset");
    return {std::istreambuf_iterator<char>(input), std::istreambuf_iterator<char>()};
}

void setHand(portal::SceneInput& input, const Point& origin) {
    // Right palm, wrist, thumb and four finger chains in XR_EXT_hand_tracking order.
    // Anatomically ordered synthetic joints in LOCAL metres, indexed as in OpenXR.
    const std::array<Point, 26> offsets = {{
        {0,0,0}, {0,-.055f,.003f},
        {-.028f,-.021f,0}, {-.044f,-.005f,0}, {-.054f,.011f,-.004f}, {-.061f,.025f,-.004f},
        {-.024f,.002f,0}, {-.028f,.029f,0}, {-.031f,.058f,-.002f}, {-.033f,.078f,-.002f}, {-.035f,.091f,-.003f},
        {-.006f,.007f,0}, {-.008f,.037f,0}, {-.009f,.066f,0}, {-.010f,.086f,-.003f}, {-.010f,.102f,-.004f},
        {.010f,.003f,0}, {.012f,.031f,0}, {.015f,.058f,0}, {.017f,.077f,-.002f}, {.019f,.090f,-.004f},
        {.025f,-.005f,0}, {.030f,.019f,0}, {.038f,.039f,0}, {.043f,.054f,-.002f}, {.047f,.067f,-.004f}
    }};
    for (size_t i = 0; i < offsets.size(); ++i) {
        auto& joint = input.joints[1][i];
        for (int axis = 0; axis < 3; ++axis) joint.position[axis] = origin[axis] + offsets[i][axis];
        joint.tracked = true;
        joint.radius = i == 0 ? .032f : i == 1 ? .024f : .008f;
    }
    if (input.selectDown) {
        for (int tip : {5, 10}) {
            auto& joint = input.joints[1][tip];
            for (int axis = 0; axis < 3; ++axis) joint.position[axis] = input.grabPoint[axis];
            joint.position[0] += tip == 5 ? -.0025f : .0025f;
        }
    }
    input.handTracked = true;
}

void run(const std::string& dir) {
    Offscreen graphics;
    portal::SceneRenderer renderer;
    require(renderer.initialize(), "initializing production SceneRenderer");
    constexpr int64_t sceneId = 701;
    int photoWidth, photoHeight;
    portal::CameraIntrinsics camera;
    std::ifstream dimensions(dir + "/dimensions.txt");
    require(bool(dimensions >> photoWidth >> photoHeight >> camera.width >> camera.height >>
                 camera.fx >> camera.fy >> camera.cx >> camera.cy), "asset dimensions");
    portal::submitPhoto(sceneId, photoWidth, photoHeight, bytes(dir + "/photo.rgba"));
    portal::setPhysicalSource(sceneId, true);
    portal::submitSplats(sceneId, bytes(dir + "/scene.splat"), camera);
    portal::OpticalCaptureStage captureStage=portal::OpticalCaptureStage::Off;
    portal::PhonePlane capturePlane;
    int64_t capturedId=0;
    std::cout << "ready " << glGetString(GL_RENDERER) << " | " << glGetString(GL_VERSION) << std::endl;
    std::string line;
    while (std::getline(std::cin, line)) {
        std::istringstream command(line);
        std::string op;
        command >> op;
        if (op == "quit") break;
        if (op == "phase") {
            int phase;
            float progress;
            require(bool(command >> phase >> progress), "phase arguments");
            int64_t target;
            portal::submitPhase(command >> target ? target : sceneId, phase, .5f, .5f, progress);
        } else if (op == "offer") {
            int64_t target;
            int width, height, r, g, b;
            require(bool(command >> target >> width >> height >> r >> g >> b) &&
                    width>0 && height>0 && width<=256 && height<=256, "photo offer arguments");
            std::vector<uint8_t> image(width*height*4,255);
            for (size_t i=0; i<image.size(); i+=4) {
                image[i]=uint8_t(r); image[i+1]=uint8_t(g); image[i+2]=uint8_t(b);
            }
            portal::setPhysicalSource(target,true);
            portal::submitPhoto(target,width,height,std::move(image));
        } else if (op == "splats" || op == "fallback") {
            int64_t target;
            require(bool(command >> target), "splat target");
            auto records=bytes(dir + "/scene.splat");
            if (op=="fallback") {
                for (size_t i=0; i+32<=records.size(); i+=32) {
                    records[i+24]=245; records[i+25]=12; records[i+26]=238;
                }
            }
            portal::submitSplats(target,std::move(records),camera,op=="fallback");
        } else if (op == "clear") {
            int64_t target;
            require(bool(command >> target), "clear target");
            portal::clearPhoto(target);
        } else if (op == "carrier") {
            int64_t target;
            bool fromPhone;
            require(bool(command >> target >> fromPhone), "physical carrier arguments");
            portal::setPhysicalSource(target,fromPhone);
        } else if (op == "begin-source") {
            int64_t target;
            bool physical;
            require(bool(command >> target >> physical),"begin source arguments");
            portal::beginPhotoSource(target,physical);
        } else if (op == "capture") {
            int stage;
            require(bool(command >> stage >> capturedId >> capturePlane.center[0] >> capturePlane.center[1]
                    >> capturePlane.center[2] >> capturePlane.widthM >> capturePlane.heightM) &&
                    stage>=0 && stage<=4,"capture stage and plane");
            captureStage=static_cast<portal::OpticalCaptureStage>(stage);
        } else if (op == "preview") {
            int width,height;
            require(bool(command >> width >> height),"crop dimensions");
            portal::submitOpticalPreview(width,height,width ? bytes(dir+"/preview.rgba") : std::vector<uint8_t>{});
        } else if (op == "align") {
            bool enabled;
            require(bool(command >> enabled), "alignment mode");
            portal::setDisplayAlignment(enabled);
        } else if (op == "guide-image") {
            int width,height;
            require(bool(command >> width >> height), "guide image dimensions");
            portal::submitAlignmentHint(width,height,bytes(dir + "/guide.rgba"));
        } else if (op == "guide") {
            const char* hint=renderer.pollAlignmentHint();
            std::cout << "guide " << (hint ? hint : "") << std::endl;
            continue;
        } else if (op == "frame") {
            double timestamp;
            float head;
            int withHand = 0, aimAtPhone = 0;
            Point jointOrigin{};
            portal::SceneInput input;
            input.opticalCaptureStage=captureStage; input.opticalSceneId=capturedId; input.opticalCapturePlane=capturePlane;
            require(bool(command >> timestamp >> head >> input.passthrough >> input.hasGrabPoint >>
                    input.grabPoint[0] >> input.grabPoint[1] >> input.grabPoint[2] >>
                    withHand >> jointOrigin[0] >> jointOrigin[1] >> jointOrigin[2] >>
                    input.selectDown >> aimAtPhone), "frame arguments");
            if (aimAtPhone) {
                input.hasAim = true;
                input.aimOrigin[0] = head;
                input.aimDirection[0] = -.14f - head;
                input.aimDirection[1] = -.18f;
                input.aimDirection[2] = -.46f;
            }
            float yaw=0;
            bool withPalm=false;
            command >> yaw >> input.syntheticHandset >> withPalm;
            if (withPalm) {
                require(bool(command >> input.sourcePoint[0] >> input.sourcePoint[1] >> input.sourcePoint[2]),"left palm");
                input.hasSourcePoint=input.phoneSupport.tracked=input.joints[0][0].tracked=true;
                std::copy_n(input.sourcePoint,3,input.phoneSupport.position);
                std::copy_n(input.sourcePoint,3,input.joints[0][0].position);
            }
            if (withHand) setHand(input, jointOrigin);
            renderer.beginFrame(view(head,yaw).data(), timestamp, input);
            checkGl("beginFrame");
        } else if (op == "events") {
            portal::SceneGesture event;
            std::cout << "events";
            while (renderer.pollGesture(event)) {
                std::cout << ' ' << event.action << ',' << event.phase << ',' << event.sceneId;
            }
            std::cout << std::endl;
            continue;
        } else if (op == "eye") {
            float x, offset;
            require(bool(command >> x >> offset), "eye arguments");
            bool depthCovered=false;
            command >> depthCovered;
            graphics.readEye(renderer, x, offset, dir + "/eye.rgba",depthCovered);
        } else {
            throw std::runtime_error("unknown frame command");
        }
        std::cout << "ok" << std::endl;
    }
    renderer.shutdown();
}
}  // namespace

int main(int argc, char** argv) {
    try {
        require(argc == 2, "expected the prepared asset directory");
        run(argv[1]);
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
