#pragma once

#include "scene_renderer.h"
#include "xr_common.h"

namespace portal::xr {

struct Features {
    bool handJoints = false;
    bool handInteraction = false;
    bool gaze = false;
    bool picoController = false;
    bool ultraController = false;
    bool passthrough = false;
};

class Input {
public:
    void initialize(XrInstance instance, XrSession session, Features features);
    void tryHandTrackers();
    void profileChanged();
    void sample(XrSpace world, XrTime time, const XrPosef& head, bool worldTracked, bool androidSelect,
                SceneInput& output, bool& exitRequested);
    void releaseSession();
    void releaseActions();

private:
    XrPath path(const char* text) const;
    XrAction makeAction(const char* name, const char* label, XrActionType type, bool hands);
    XrSpace makeSpace(XrAction action, XrPath subaction) const;
    bool pose(XrAction action, XrSpace space, XrPath subaction, XrSpace world, XrTime time,
              XrPosef& result, const XrVector3f* fallbackOrigin = nullptr) const;
    void suggestHands(const char* profile, const char* selectInput, bool handInteraction,
                      const char* leftExit, const char* rightExit);
    void sampleJoints(size_t hand, XrSpace world, XrTime time, SceneInput& result);

    XrInstance instance_ = XR_NULL_HANDLE;
    XrSession session_ = XR_NULL_HANDLE;
    Features features_{};
    XrActionSet set_ = XR_NULL_HANDLE;
    std::array<XrPath, 2> hands_{};
    XrAction aim_ = XR_NULL_HANDLE, pinchPose_ = XR_NULL_HANDLE, select_ = XR_NULL_HANDLE;
    XrAction exit_ = XR_NULL_HANDLE, gaze_ = XR_NULL_HANDLE;
    std::array<XrSpace, 2> aimSpace_{};
    XrSpace pinchSpace_ = XR_NULL_HANDLE, gazeSpace_ = XR_NULL_HANDLE;
    PFN_xrCreateHandTrackerEXT createHand_ = nullptr;
    PFN_xrDestroyHandTrackerEXT destroyHand_ = nullptr;
    PFN_xrLocateHandJointsEXT locateHand_ = nullptr;
    std::array<XrHandTrackerEXT, 2> trackers_{};
    bool jointPinched_ = false, actionPressed_ = false;
    bool physicalHold_ = false;
    bool rightHandProfile_ = false;
    bool sawHand_ = false, sawSupport_ = false, sawGaze_ = false;
};

}  // namespace portal::xr
