#include "xr_input.h"

#include <algorithm>
#include <cstdio>
#include <vector>

namespace portal::xr {
namespace {
constexpr auto positionTracked = XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_POSITION_TRACKED_BIT;
constexpr auto orientationTracked = XR_SPACE_LOCATION_ORIENTATION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT;

void writeRay(const XrPosef& pose, SceneInput& input) {
    input.hasAim = true;
    copyVector(pose.position, input.aimOrigin);
    copyVector(rotate(pose.orientation, {0, 0, -1}), input.aimDirection);
}
}  // namespace

XrPath Input::path(const char* text) const {
    XrPath value = XR_NULL_PATH;
    check(xrStringToPath(instance_, text, &value), "xrStringToPath");
    return value;
}

XrAction Input::makeAction(const char* name, const char* label, XrActionType type, bool hands) {
    XrActionCreateInfo info{XR_TYPE_ACTION_CREATE_INFO};
    std::snprintf(info.actionName, sizeof(info.actionName), "%s", name);
    std::snprintf(info.localizedActionName, sizeof(info.localizedActionName), "%s", label);
    info.actionType = type;
    if (hands) {
        info.countSubactionPaths = hands_.size();
        info.subactionPaths = hands_.data();
    }
    XrAction result = XR_NULL_HANDLE;
    check(xrCreateAction(set_, &info, &result), "xrCreateAction");
    return result;
}

XrSpace Input::makeSpace(XrAction action, XrPath subaction) const {
    XrActionSpaceCreateInfo info{XR_TYPE_ACTION_SPACE_CREATE_INFO};
    info.action = action;
    info.subactionPath = subaction;
    info.poseInActionSpace = identityPose;
    XrSpace result = XR_NULL_HANDLE;
    check(xrCreateActionSpace(session_, &info, &result), "xrCreateActionSpace");
    return result;
}

void Input::suggestHands(const char* profile, const char* selectInput, bool handInteraction,
                         const char* leftExit, const char* rightExit) {
    std::vector<XrActionSuggestedBinding> bindings;
    for (size_t index = 0; index < hands_.size(); ++index) {
        const std::string prefix = index == 0 ? "/user/hand/left/input/" : "/user/hand/right/input/";
        auto bind = [&](XrAction action, const char* suffix) {
            if (suffix) bindings.push_back({action, path((prefix + suffix).c_str())});
        };
        bind(aim_, "aim/pose");
        bind(select_, selectInput);
        bind(exit_, index == 0 ? leftExit : rightExit);
        if (handInteraction) bind(pinchPose_, "pinch_ext/pose");
    }
    XrInteractionProfileSuggestedBinding info{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
    info.interactionProfile = path(profile);
    info.countSuggestedBindings = static_cast<uint32_t>(bindings.size());
    info.suggestedBindings = bindings.data();
    const XrResult result = xrSuggestInteractionProfileBindings(instance_, &info);
    if (XR_FAILED(result)) {
        __android_log_print(ANDROID_LOG_INFO, logTag, "Interaction profile %s unavailable (%d)", profile, result);
    }
}

void Input::initialize(XrInstance instance, XrSession session, Features features) {
    instance_ = instance;
    session_ = session;
    features_ = features;
    hands_ = {path("/user/hand/left"), path("/user/hand/right")};
    XrActionSetCreateInfo create{XR_TYPE_ACTION_SET_CREATE_INFO};
    std::snprintf(create.actionSetName, sizeof(create.actionSetName), "portal");
    std::snprintf(create.localizedActionSetName, sizeof(create.localizedActionSetName), "Photo Portal");
    check(xrCreateActionSet(instance_, &create, &set_), "xrCreateActionSet");
    aim_ = makeAction("aim", "Aim", XR_ACTION_TYPE_POSE_INPUT, true);
    select_ = makeAction("select", "Grab", XR_ACTION_TYPE_FLOAT_INPUT, true);
    exit_ = makeAction("leave", "Return to photos", XR_ACTION_TYPE_BOOLEAN_INPUT, true);
    suggestHands("/interaction_profiles/khr/simple_controller", "select/click", false, "menu/click", "menu/click");
    suggestHands("/interaction_profiles/oculus/touch_controller", "trigger/value", false, "y/click", "b/click");
    if (features_.picoController) {
        suggestHands("/interaction_profiles/bytedance/pico4_controller", "trigger/value", false, "y/click", "b/click");
        suggestHands("/interaction_profiles/bytedance/pico_neo3_controller", "trigger/value", false, "y/click", "b/click");
    }
    if (features_.ultraController) {
        suggestHands("/interaction_profiles/bytedance/pico_ultra_controller_bd", "trigger/value", false, "y/click", "b/click");
    }
    if (features_.handInteraction) {
        pinchPose_ = makeAction("pinch_pose", "Pinch position", XR_ACTION_TYPE_POSE_INPUT, true);
        suggestHands("/interaction_profiles/ext/hand_interaction_ext", "pinch_ext/value", true, nullptr, nullptr);
    }
    if (features_.gaze) {
        gaze_ = makeAction("eye_gaze", "Look", XR_ACTION_TYPE_POSE_INPUT, false);
        XrActionSuggestedBinding binding{gaze_, path("/user/eyes_ext/input/gaze_ext/pose")};
        XrInteractionProfileSuggestedBinding info{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
        info.interactionProfile = path("/interaction_profiles/ext/eye_gaze_interaction");
        info.countSuggestedBindings = 1;
        info.suggestedBindings = &binding;
        const XrResult result = xrSuggestInteractionProfileBindings(instance_, &info);
        if (XR_FAILED(result)) __android_log_print(ANDROID_LOG_INFO, logTag, "Gaze binding unavailable (%d)", result);
    }
    XrSessionActionSetsAttachInfo attach{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
    attach.countActionSets = 1;
    attach.actionSets = &set_;
    check(xrAttachSessionActionSets(session_, &attach), "xrAttachSessionActionSets");
    for (size_t i = 0; i < hands_.size(); ++i) aimSpace_[i] = makeSpace(aim_, hands_[i]);
    if (pinchPose_) pinchSpace_ = makeSpace(pinchPose_, hands_[1]);
    if (gaze_) gazeSpace_ = makeSpace(gaze_, XR_NULL_PATH);
    if (features_.handJoints) {
        createHand_ = resolve<PFN_xrCreateHandTrackerEXT>(instance_, "xrCreateHandTrackerEXT");
        destroyHand_ = resolve<PFN_xrDestroyHandTrackerEXT>(instance_, "xrDestroyHandTrackerEXT");
        locateHand_ = resolve<PFN_xrLocateHandJointsEXT>(instance_, "xrLocateHandJointsEXT");
        tryHandTrackers();
    }
}

void Input::profileChanged() {
    rightHandProfile_ = false;
    if (!features_.handInteraction) return;
    XrInteractionProfileState state{XR_TYPE_INTERACTION_PROFILE_STATE};
    if (XR_SUCCEEDED(xrGetCurrentInteractionProfile(session_, hands_[1], &state))) {
        rightHandProfile_ = state.interactionProfile == path("/interaction_profiles/ext/hand_interaction_ext");
    }
}

void Input::tryHandTrackers() {
    if (!createHand_ || !destroyHand_ || !locateHand_) return;
    for (size_t hand = 0; hand < trackers_.size(); ++hand) {
        if (trackers_[hand]) continue;
        XrHandTrackerCreateInfoEXT info{XR_TYPE_HAND_TRACKER_CREATE_INFO_EXT};
        info.hand = hand == 0 ? XR_HAND_LEFT_EXT : XR_HAND_RIGHT_EXT;
        info.handJointSet = XR_HAND_JOINT_SET_DEFAULT_EXT;
        XrHandTrackerEXT tracker = XR_NULL_HANDLE;
        XrResult result = createHand_(session_, &info, &tracker);
        if (XR_SUCCEEDED(result)) trackers_[hand] = tracker;
        __android_log_print(ANDROID_LOG_INFO, logTag, "Hand tracker %zu creation: %d", hand, result);
    }
}

bool Input::pose(XrAction action, XrSpace space, XrPath subaction, XrSpace world, XrTime time,
                 XrPosef& result, const XrVector3f* fallbackOrigin) const {
    if (!action || !space) return false;
    XrActionStateGetInfo get{XR_TYPE_ACTION_STATE_GET_INFO};
    get.action = action;
    get.subactionPath = subaction;
    XrActionStatePose state{XR_TYPE_ACTION_STATE_POSE};
    if (XR_FAILED(xrGetActionStatePose(session_, &get, &state)) || !state.isActive) return false;
    XrSpaceLocation location{XR_TYPE_SPACE_LOCATION};
    if (XR_FAILED(xrLocateSpace(space, world, time, &location)) ||
        !(location.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT)) return false;
    if (fallbackOrigin && !(location.locationFlags & XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT)) return false;
    if (!(location.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT) && !fallbackOrigin) return false;
    result = location.pose;
    if (!(location.locationFlags & XR_SPACE_LOCATION_POSITION_VALID_BIT)) result.position = *fallbackOrigin;
    return true;
}

void Input::sampleJoints(size_t hand, XrSpace world, XrTime time, SceneInput& out) {
    if (!trackers_[hand]) return;
    std::array<XrHandJointLocationEXT, XR_HAND_JOINT_COUNT_EXT> joints{};
    XrHandJointLocationsEXT locations{XR_TYPE_HAND_JOINT_LOCATIONS_EXT};
    locations.jointCount = joints.size();
    locations.jointLocations = joints.data();
    XrHandJointsLocateInfoEXT info{XR_TYPE_HAND_JOINTS_LOCATE_INFO_EXT};
    info.baseSpace = world;
    info.time = time;
    if (XR_FAILED(locateHand_(trackers_[hand], &info, &locations)) || !locations.isActive) return;
    for (size_t i = 0; i < joints.size(); ++i) {
        const auto& joint = joints[i];
        if ((joint.locationFlags & positionTracked) != positionTracked) continue;
        auto& target = out.joints[hand][i];
        target.tracked = true;
        target.radius = joint.radius;
        copyVector(joint.pose.position, target.position);
    }
    if (hand == 0) {
        const auto& palm = joints[XR_HAND_JOINT_PALM_EXT];
        if (!out.joints[0][XR_HAND_JOINT_PALM_EXT].tracked) return;
        out.hasSourcePoint = true;
        copyVector(palm.pose.position, out.sourcePoint);
        if ((palm.locationFlags & orientationTracked) != orientationTracked) return;
        out.phoneSupport.tracked = true;
        copyVector(palm.pose.position, out.phoneSupport.position);
        const XrQuaternionf& q = palm.pose.orientation;
        out.phoneSupport.orientation[0] = q.x;
        out.phoneSupport.orientation[1] = q.y;
        out.phoneSupport.orientation[2] = q.z;
        out.phoneSupport.orientation[3] = q.w;
        return;
    }
    if (!out.joints[1][XR_HAND_JOINT_THUMB_TIP_EXT].tracked ||
        !out.joints[1][XR_HAND_JOINT_INDEX_TIP_EXT].tracked) return;
    const auto& thumb = joints[XR_HAND_JOINT_THUMB_TIP_EXT];
    const auto& index = joints[XR_HAND_JOINT_INDEX_TIP_EXT];
    copyVector(scale(add(thumb.pose.position, index.pose.position), .5f), out.grabPoint);
    out.handTracked = out.hasGrabPoint = true;
    const XrVector3f delta = add(index.pose.position, scale(thumb.pose.position, -1));
    const float distance = std::sqrt(delta.x*delta.x + delta.y*delta.y + delta.z*delta.z);
    // Joint centers need not coincide when real fingers touch. Scale the
    // contact radius by the observed fingertips, then hysterese the release.
    const float touch = std::clamp(thumb.radius + index.radius + .006f, .019f, .027f);
    jointPinched_ = distance < (jointPinched_ ? touch + .012f : touch);
    out.selectDown = jointPinched_;
}

void Input::sample(XrSpace world, XrTime time, const XrPosef& head, bool worldTracked, bool androidSelect,
                   SceneInput& out, bool& exitRequested) {
    XrActiveActionSet active{set_, XR_NULL_PATH};
    XrActionsSyncInfo sync{XR_TYPE_ACTIONS_SYNC_INFO};
    sync.countActiveActionSets = 1;
    sync.activeActionSets = &active;
    const XrResult synced = xrSyncActions(session_, &sync);
    writeRay(head, out);
    out.headAim = true;
    if (synced == XR_SESSION_NOT_FOCUSED) {
        out.selectDown = physicalHold_ || actionPressed_;
        return;
    }
    check(synced, "xrSyncActions");
    if (worldTracked) {
        sampleJoints(0, world, time, out);
        sampleJoints(1, world, time, out);
    }
    if (out.handTracked && !sawHand_) {
        sawHand_ = true;
        __android_log_print(ANDROID_LOG_INFO, logTag, "Observed tracked right thumb and index joints");
    }
    if (out.phoneSupport.tracked && !sawSupport_) {
        sawSupport_ = true;
        __android_log_print(ANDROID_LOG_INFO, logTag, "Observed tracked left palm pose");
    }

    XrPosef gaze{}, aim[2]{};
    const bool hasGaze = pose(gaze_, gazeSpace_, XR_NULL_PATH, world, time, gaze, &head.position);
    if (hasGaze && !sawGaze_) {
        sawGaze_ = true;
        __android_log_print(ANDROID_LOG_INFO, logTag, "Observed tracked eye gaze");
    }
    bool hasAim[2]{};
    for (size_t i = 0; i < hands_.size(); ++i)
        hasAim[i] = pose(aim_, aimSpace_[i], hands_[i], world, time, aim[i]);
    // Free up the left hand for the phone. A lone left controller remains
    // usable when no optical left palm is supporting it.
    const size_t pointing = (!hasAim[1] && hasAim[0] && !out.hasSourcePoint) ? 0 : 1;
    if (hasGaze && (out.handTracked || !hasAim[pointing])) {
        writeRay(gaze, out);
        out.headAim = false;
    } else if (hasAim[pointing] && (!out.handTracked || rightHandProfile_)) {
        writeRay(aim[pointing], out);
        out.headAim = false;
    }

    XrActionStateGetInfo get{XR_TYPE_ACTION_STATE_GET_INFO};
    get.action = exit_;
    XrActionStateBoolean leave{XR_TYPE_ACTION_STATE_BOOLEAN};
    if (XR_SUCCEEDED(xrGetActionStateBoolean(session_, &get, &leave)) && leave.isActive &&
        leave.changedSinceLastSync && leave.currentState) exitRequested = true;

    if (out.handTracked) {
        physicalHold_ = jointPinched_;
        actionPressed_ = false;
        return;
    }
    XrPosef handPose{};
    if (worldTracked && pose(pinchPose_, pinchSpace_, hands_[1], world, time, handPose)) {
        out.hasGrabPoint = true;
        copyVector(handPose.position, out.grabPoint);
    }
    get.action = select_;
    get.subactionPath = hands_[pointing];
    XrActionStateFloat select{XR_TYPE_ACTION_STATE_FLOAT};
    const bool activeTrigger = XR_SUCCEEDED(xrGetActionStateFloat(session_, &get, &select)) && select.isActive;
    actionPressed_ = activeTrigger && select.currentState > (actionPressed_ ? .40f : .72f);
    // Keep a held object stationary when either fingertip disappears. A
    // deliberate controller press can take over before the hand reappears.
    if (physicalHold_ && !rightHandProfile_ && actionPressed_ && select.changedSinceLastSync)
        physicalHold_ = false;
    out.selectDown = physicalHold_ || actionPressed_ || androidSelect;
}

void Input::releaseSession() {
    for (XrHandTrackerEXT& hand : trackers_) {
        if (hand && destroyHand_) destroyHand_(hand);
        hand = XR_NULL_HANDLE;
    }
    for (XrSpace& space : aimSpace_) {
        if (space) xrDestroySpace(space);
        space = XR_NULL_HANDLE;
    }
    if (pinchSpace_) xrDestroySpace(pinchSpace_);
    if (gazeSpace_) xrDestroySpace(gazeSpace_);
    pinchSpace_ = gazeSpace_ = XR_NULL_HANDLE;
}

void Input::releaseActions() {
    if (set_) xrDestroyActionSet(set_);
    set_ = XR_NULL_HANDLE;
}

}  // namespace portal::xr
