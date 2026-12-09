#pragma once

#include "phone_alignment.h"

#include <cstdint>
#include <memory>
#include <vector>

namespace portal {

struct CameraIntrinsics {
    int width = 0, height = 0;
    float fx = 0, fy = 0, cx = 0, cy = 0;
};

struct SceneJoint {
    float position[3] = {};
    float radius = 0;
    bool tracked = false;
};

struct SceneInput {
    bool hasAim = false;
    bool headAim = false;
    float aimOrigin[3] = {};
    float aimDirection[3] = {0, 0, -1};
    bool selectDown = false;
    bool passthrough = false;
    bool hasGrabPoint = false;
    float grabPoint[3] = {};
    bool handTracked = false;
    bool hasSourcePoint = false;
    float sourcePoint[3] = {};
    SceneJoint joints[2][26] = {};
    PhoneHandPose phoneSupport;
    bool referenceSpaceChanged = false;
    bool worldPoseLost = false;
};

struct SceneGesture {
    int64_t sceneId = 0;
    const char* action = "";
    float x = 0.5f, y = 0.5f, progress = 0;
    int phase = 0;
};

// Asset submissions may arrive on a decoder thread before the GL context exists.
// Rows start at the top. Depth is normalized inverse depth (255 nearest).
void submitPhoto(int64_t sceneId, int width, int height, std::vector<uint8_t> rgba);
void clearPhoto(int64_t sceneId);
void setPhysicalSource(int64_t sceneId, bool physical);
void submitDepth(int64_t sceneId, int width, int height, std::vector<uint8_t> depth);
void submitSplats(int64_t sceneId, std::vector<uint8_t> bytes, CameraIntrinsics camera);
void submitPhase(int64_t sceneId, int phase, float x, float y, float progress);

class SceneRenderer {
public:
    SceneRenderer();
    ~SceneRenderer();
    SceneRenderer(const SceneRenderer&) = delete;
    SceneRenderer& operator=(const SceneRenderer&) = delete;

    // Call on the GL thread. The caller owns the FBO, clear and OpenXR layers.
    bool initialize();
    void shutdown();
    void beginFrame(const float* centerView, double monotonicSeconds, const SceneInput& input);
    void drawEye(const float* view, const float* projection, int width, int height);
    bool pollGesture(SceneGesture& out);
    bool takeGesture(SceneGesture& out) { return pollGesture(out); }
    const char* pollAlignmentHint();

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace portal
