#include "xr_graphics.h"
#include "environment_depth.h"
#include "xr_input.h"
#include "xr_passthrough.h"

#include <android/input.h>
#include <android/keycodes.h>
#include <android/native_activity.h>
#include <android_native_app_glue.h>

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <deque>
#include <memory>
#include <vector>

namespace portal::xr {
namespace {

using Clock = std::chrono::steady_clock;
constexpr auto stereoType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;

class ActivityCallbacks {
public:
    explicit ActivityCallbacks(ANativeActivity* activity) : activity_(activity) {
        if (activity_->vm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6) != JNI_OK) {
            if (activity_->vm->AttachCurrentThread(&env_, nullptr) != JNI_OK)
                throw std::runtime_error("Cannot attach the XR thread to Android");
            attached_ = true;
        }
        jclass cls = env_->GetObjectClass(activity_->clazz);
        gestureMethod_ = method(cls, "onXrGesture", "(JLjava/lang/String;FFF)V");
        errorMethod_ = method(cls, "onXrError", "(Ljava/lang/String;)V");
        hintMethod_ = method(cls, "onAlignmentHint", "(Ljava/lang/String;)V");
        depthPermissionMethod_ = method(cls, "canUseEnvironmentDepth", "()Z");
        depthStatusMethod_ = method(cls, "onEnvironmentDepthStatus", "(Ljava/lang/String;)V");
        env_->DeleteLocalRef(cls);
    }

    ~ActivityCallbacks() {
        if (attached_) activity_->vm->DetachCurrentThread();
    }

    void callbacksFor(SceneRenderer& renderer) {
        SceneGesture gesture;
        while (renderer.pollGesture(gesture)) {
            if (!gestureMethod_) continue;
            jstring action = env_->NewStringUTF(gesture.action);
            if (action) {
                env_->CallVoidMethod(activity_->clazz, gestureMethod_, static_cast<jlong>(gesture.sceneId),
                                     action, gesture.x, gesture.y, gesture.progress);
                env_->DeleteLocalRef(action);
                if (gesture.phase == 1 || gesture.phase == 2)
                    __android_log_print(ANDROID_LOG_INFO, logTag, "Local handoff: %s", gesture.action);
            }
            clearException();
        }
        if (const char* hint = renderer.pollAlignmentHint()) sendText(hintMethod_, hint);
    }

    void error(const char* message) { sendText(errorMethod_, message); }

    void depthStatus(const char* state) {
        if (lastDepthStatus_ == state) return;
        lastDepthStatus_ = state;
        sendText(depthStatusMethod_, state);
    }

    bool canUseEnvironmentDepth() {
        if (!depthPermissionMethod_) return false;
        const jboolean allowed = env_->CallBooleanMethod(activity_->clazz, depthPermissionMethod_);
        if (!env_->ExceptionCheck()) return allowed == JNI_TRUE;
        clearException();
        return false;
    }

private:
    jmethodID method(jclass cls, const char* name, const char* signature) {
        jmethodID result = env_->GetMethodID(cls, name, signature);
        clearException();
        if (!result) __android_log_print(ANDROID_LOG_WARN, logTag, "Activity callback %s unavailable", name);
        return result;
    }

    void clearException() {
        if (env_->ExceptionCheck()) {
            env_->ExceptionClear();
            __android_log_print(ANDROID_LOG_WARN, logTag, "Android rejected a native activity callback");
        }
    }

    void sendText(jmethodID method, const char* value) {
        if (!method) return;
        jstring text = env_->NewStringUTF(value);
        if (text) {
            env_->CallVoidMethod(activity_->clazz, method, text);
            env_->DeleteLocalRef(text);
        }
        clearException();
    }

    ANativeActivity* activity_;
    JNIEnv* env_ = nullptr;
    jmethodID gestureMethod_ = nullptr, hintMethod_ = nullptr, errorMethod_ = nullptr;
    jmethodID depthPermissionMethod_ = nullptr, depthStatusMethod_ = nullptr;
    std::string lastDepthStatus_;
    bool attached_ = false;
};

XrSpace createSpace(XrSession session, XrReferenceSpaceType type, const XrPosef& origin) {
    XrReferenceSpaceCreateInfo info{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
    info.referenceSpaceType = type;
    info.poseInReferenceSpace = origin;
    XrSpace result = XR_NULL_HANDLE;
    check(xrCreateReferenceSpace(session, &info, &result), "xrCreateReferenceSpace");
    return result;
}

struct StereoProjection {
    std::array<XrCompositionLayerProjectionView, 2> views{};
    bool selectedExit = false;
    bool binocularDepth = false;
    bool depthStartFailed = false;
};

class Runtime {
public:
    ~Runtime() {
        if (rendererInitialized_) renderer_.shutdown();
        environmentDepth_.release();
        passthrough_.release();
        graphics_.releaseEyes();
        input_.releaseSession();
        if (viewSpace_) xrDestroySpace(viewSpace_);
        if (world_) xrDestroySpace(world_);
        if (session_) xrDestroySession(session_);
        input_.releaseActions();
        if (instance_) xrDestroyInstance(instance_);
    }

    void createInstance(ANativeActivity* activity) {
        auto initialize = resolve<PFN_xrInitializeLoaderKHR>(XR_NULL_HANDLE, "xrInitializeLoaderKHR");
        if (!initialize) throw std::runtime_error("The Android OpenXR loader cannot initialize");
        XrLoaderInitInfoAndroidKHR loader{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
        loader.applicationVM = activity->vm;
        loader.applicationContext = activity->clazz;
        check(initialize(reinterpret_cast<XrLoaderInitInfoBaseHeaderKHR*>(&loader)), "xrInitializeLoaderKHR");

        uint32_t count = 0;
        check(xrEnumerateInstanceExtensionProperties(nullptr, 0, &count, nullptr),
              "xrEnumerateInstanceExtensionProperties");
        std::vector<XrExtensionProperties> available(count, {XR_TYPE_EXTENSION_PROPERTIES});
        check(xrEnumerateInstanceExtensionProperties(nullptr, count, &count, available.data()),
              "xrEnumerateInstanceExtensionProperties");
        std::vector<const char*> extensions;
        auto enable = [&](const char* name) {
            for (const auto& value : available) {
                if (std::strcmp(value.extensionName, name) == 0) {
                    extensions.push_back(name);
                    return true;
                }
            }
            return false;
        };

        if (!enable(XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME) || !enable(XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME))
            throw std::runtime_error("The PICO runtime lacks Android or OpenGL ES OpenXR support");
        features_.handJoints = enable(XR_EXT_HAND_TRACKING_EXTENSION_NAME);
        features_.handInteraction = enable(XR_EXT_HAND_INTERACTION_EXTENSION_NAME);
        features_.gaze = enable(XR_EXT_EYE_GAZE_INTERACTION_EXTENSION_NAME);
        features_.passthrough = enable(XR_FB_PASSTHROUGH_EXTENSION_NAME);
        supportsDepth_ = enable(XR_META_ENVIRONMENT_DEPTH_EXTENSION_NAME);
        features_.picoController = enable("XR_BD_controller_interaction");
        features_.ultraController = enable("XR_BD_ultra_controller_interaction");

        XrInstanceCreateInfoAndroidKHR android{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
        android.applicationVM = activity->vm;
        android.applicationActivity = activity->clazz;
        XrInstanceCreateInfo info{XR_TYPE_INSTANCE_CREATE_INFO};
        info.next = &android;
        // The optional 1.x extensions are negotiated one by one. A 1.0
        // headset can therefore open the same APK built with current headers.
        info.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 0);
        info.applicationInfo.applicationVersion = 1;
        std::snprintf(info.applicationInfo.applicationName, sizeof(info.applicationInfo.applicationName), "Photo Portal");
        std::snprintf(info.applicationInfo.engineName, sizeof(info.applicationInfo.engineName), "Photo Portal GLES");
        info.enabledExtensionCount = static_cast<uint32_t>(extensions.size());
        info.enabledExtensionNames = extensions.data();
        check(xrCreateInstance(&info, &instance_), "xrCreateInstance");
        XrInstanceProperties properties{XR_TYPE_INSTANCE_PROPERTIES};
        if (XR_SUCCEEDED(xrGetInstanceProperties(instance_, &properties)))
            __android_log_print(ANDROID_LOG_INFO, logTag, "OpenXR runtime: %s", properties.runtimeName);
    }

    bool createSessionIfAvailable() {
        if (session_) return true;
        XrSystemGetInfo query{XR_TYPE_SYSTEM_GET_INFO};
        query.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
        const XrResult found = xrGetSystem(instance_, &query, &system_);
        // The headset may be asleep or its compositor may still be starting.
        if (found == XR_ERROR_FORM_FACTOR_UNAVAILABLE) return false;
        check(found, "xrGetSystem");
        queryCapabilities();
        graphics_.createContext(instance_, system_);
        const auto graphicsBinding = graphics_.binding();
        XrSessionCreateInfo create{XR_TYPE_SESSION_CREATE_INFO};
        create.next = &graphicsBinding;
        create.systemId = system_;
        check(xrCreateSession(instance_, &create, &session_), "xrCreateSession");
        world_ = createSpace(session_, XR_REFERENCE_SPACE_TYPE_LOCAL, identityPose);
        viewSpace_ = createSpace(session_, XR_REFERENCE_SPACE_TYPE_VIEW, identityPose);
        input_.initialize(instance_, session_, features_);
        graphics_.createEyes(instance_, system_, session_);
        if (features_.passthrough) passthrough_.resolveFunctions(instance_);
        rendererInitialized_ = true;
        if (!renderer_.initialize()) throw std::runtime_error("Cannot initialize the spatial renderer");
        return true;
    }

    void pollEvents() {
        for (;;) {
            XrEventDataBuffer event{XR_TYPE_EVENT_DATA_BUFFER};
            const XrResult result = xrPollEvent(instance_, &event);
            if (result == XR_EVENT_UNAVAILABLE) return;
            check(result, "xrPollEvent");
            switch (event.type) {
            case XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED: {
                const auto& change = reinterpret_cast<const XrEventDataSessionStateChanged&>(event);
                if (change.session == session_) transition(change.state);
                break;
            }
            case XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING:
                throw Failure("OpenXR runtime restart", XR_ERROR_INSTANCE_LOST);
            case XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING: {
                const auto& change = reinterpret_cast<const XrEventDataReferenceSpaceChangePending&>(event);
                if (change.session == session_ && change.referenceSpaceType == XR_REFERENCE_SPACE_TYPE_LOCAL)
                    recenters_.push_back(change);
                break;
            }
            case XR_TYPE_EVENT_DATA_PASSTHROUGH_STATE_CHANGED_FB: {
                const auto& change = reinterpret_cast<const XrEventDataPassthroughStateChangedFB&>(event);
                passthrough_.stateChanged(session_, change.flags, running_);
                break;
            }
            case XR_TYPE_EVENT_DATA_INTERACTION_PROFILE_CHANGED:
                if (session_) input_.profileChanged();
                break;
            default:
                break;
            }
        }
    }

    void beginIfReady(bool foreground) {
        if (!foreground || running_ || exiting_ || state_ != XR_SESSION_STATE_READY) return;
        XrSessionBeginInfo begin{XR_TYPE_SESSION_BEGIN_INFO};
        begin.primaryViewConfigurationType = stereoType;
        check(xrBeginSession(session_, &begin), "xrBeginSession");
        running_ = true;
        passthrough_.activate(session_);
    }

    void requestExit() {
        if (exitRequested_) return;
        exitRequested_ = true;
        exitDeadline_ = Clock::now() + std::chrono::milliseconds(900);
        if (!running_ || XR_FAILED(xrRequestExitSession(session_))) exiting_ = true;
    }

    bool running() const { return running_; }
    bool exiting() const { return exiting_ || (exitRequested_ && Clock::now() >= exitDeadline_); }
    bool hasSession() const { return session_ != XR_NULL_HANDLE; }

    void frame(bool foreground, bool androidSelect, ActivityCallbacks& android) {
        XrFrameWaitInfo wait{XR_TYPE_FRAME_WAIT_INFO};
        XrFrameState frame{XR_TYPE_FRAME_STATE};
        check(xrWaitFrame(session_, &wait, &frame), "xrWaitFrame");
        XrFrameBeginInfo begin{XR_TYPE_FRAME_BEGIN_INFO};
        check(xrBeginFrame(session_, &begin), "xrBeginFrame");

        const bool render = foreground && frame.shouldRender;
        applyRecenters(frame.predictedDisplayTime);
        XrCompositionLayerPassthroughFB room{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
        room.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
        room.layerHandle = passthrough_.activeLayer();
        XrEnvironmentBlendMode mode = room.layerHandle && hasOpaque_ ? XR_ENVIRONMENT_BLEND_MODE_OPAQUE : fallbackBlend_;
        const bool transparent = room.layerHandle || mode != XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
        const bool interactive = foreground && state_ == XR_SESSION_STATE_FOCUSED;
        const bool depthPermission = supportsDepth_ && interactive && android.canUseEnvironmentDepth();
        const bool depthAllowed = depthPermission && transparent;
        if (!depthAllowed) environmentDepth_.release();
        std::array<const XrCompositionLayerBaseHeader*, 2> layers{};
        uint32_t count = 0;
        if (render && room.layerHandle) layers[count++] = reinterpret_cast<XrCompositionLayerBaseHeader*>(&room);

        StereoProjection stereo;
        XrCompositionLayerProjection projection{XR_TYPE_COMPOSITION_LAYER_PROJECTION};
        const bool projected = render && drawViews(frame.predictedDisplayTime, transparent, androidSelect,
                                                  depthAllowed, android, stereo);
        if (projected) {
            projection.layerFlags = transparent ? XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT : 0;
            projection.space = world_;
            projection.viewCount = stereo.views.size();
            projection.views = stereo.views.data();
            layers[count++] = reinterpret_cast<XrCompositionLayerBaseHeader*>(&projection);
        }
        XrFrameEndInfo end{XR_TYPE_FRAME_END_INFO};
        end.displayTime = frame.predictedDisplayTime;
        end.environmentBlendMode = mode;
        end.layerCount = count;
        end.layers = count ? layers.data() : nullptr;
        check(xrEndFrame(session_, &end), "xrEndFrame");
        if (projected && !firstStereo_) {
            firstStereo_ = true;
            __android_log_print(ANDROID_LOG_INFO, logTag, "First stereo frame submitted, views=2, FB underlay=%d, blend=%d",
                                room.layerHandle != XR_NULL_HANDLE, mode);
        }
        if (stereo.binocularDepth && !firstEnvironmentDepth_) {
            firstEnvironmentDepth_ = true;
            __android_log_print(ANDROID_LOG_INFO, logTag, "Environment depth prepass submitted for both eyes");
        }
        if (interactive && render) reportDepth(android, stereo, depthPermission, transparent);
        if (stereo.selectedExit) requestExit();
    }

private:
    void reportDepth(ActivityCallbacks& android, const StereoProjection& frame, bool granted, bool transparent) {
        if (!supportsDepth_ || !granted || !transparent || frame.depthStartFailed) {
            waitingDepthSince_ = {};
            android.depthStatus(!supportsDepth_ ? "unsupported" : !granted ? "permission" : "unavailable");
            return;
        }
        if (frame.binocularDepth) {
            waitingDepthSince_ = {};
            android.depthStatus("active");
            return;
        }
        // A depth stream may update more slowly than the display. The panel
        // reports sustained absence; each eye still skips every missing image.
        const auto now = Clock::now();
        if (waitingDepthSince_ == Clock::time_point{}) {
            waitingDepthSince_ = now;
            if (!firstEnvironmentDepth_) android.depthStatus("pending");
        }
        if (now - waitingDepthSince_ >= std::chrono::seconds(1)) android.depthStatus("unavailable");
    }

    void queryCapabilities() {
        XrSystemHandTrackingPropertiesEXT hands{XR_TYPE_SYSTEM_HAND_TRACKING_PROPERTIES_EXT};
        XrSystemEyeGazeInteractionPropertiesEXT gaze{XR_TYPE_SYSTEM_EYE_GAZE_INTERACTION_PROPERTIES_EXT};
        XrSystemPassthroughPropertiesFB room{XR_TYPE_SYSTEM_PASSTHROUGH_PROPERTIES_FB};
        XrSystemEnvironmentDepthPropertiesMETA depth{XR_TYPE_SYSTEM_ENVIRONMENT_DEPTH_PROPERTIES_META};
        XrSystemProperties properties{XR_TYPE_SYSTEM_PROPERTIES};
        if (supportsDepth_) { depth.next = properties.next; properties.next = &depth; }
        if (features_.handJoints) { hands.next = properties.next; properties.next = &hands; }
        if (features_.gaze) { gaze.next = properties.next; properties.next = &gaze; }
        if (features_.passthrough) { room.next = properties.next; properties.next = &room; }
        check(xrGetSystemProperties(instance_, system_, &properties), "xrGetSystemProperties");
        supportsDepth_ &= depth.supportsEnvironmentDepth == XR_TRUE;
        features_.handJoints &= hands.supportsHandTracking == XR_TRUE;
        features_.gaze &= gaze.supportsEyeGazeInteraction == XR_TRUE;
        features_.passthrough &= room.supportsPassthrough == XR_TRUE && properties.graphicsProperties.maxLayerCount >= 2;
        uint32_t count = 0;
        check(xrEnumerateEnvironmentBlendModes(instance_, system_, stereoType, 0, &count, nullptr),
              "xrEnumerateEnvironmentBlendModes");
        if (!count) throw std::runtime_error("The runtime offers no stereo composition mode");
        std::vector<XrEnvironmentBlendMode> modes(count);
        check(xrEnumerateEnvironmentBlendModes(instance_, system_, stereoType, count, &count, modes.data()),
              "xrEnumerateEnvironmentBlendModes");
        hasOpaque_ = std::find(modes.begin(), modes.end(), XR_ENVIRONMENT_BLEND_MODE_OPAQUE) != modes.end();
        if (std::find(modes.begin(), modes.end(), XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND) != modes.end())
            fallbackBlend_ = XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND;
        else fallbackBlend_ = hasOpaque_ ? XR_ENVIRONMENT_BLEND_MODE_OPAQUE : modes.front();
        __android_log_print(ANDROID_LOG_INFO, logTag, "System: %s, hand=%d gaze=%d passthrough=%d depth=%d blend=%d",
                            properties.systemName, features_.handJoints, features_.gaze, features_.passthrough,
                            supportsDepth_, fallbackBlend_);
    }

    void transition(XrSessionState next) {
        state_ = next;
        if (next != XR_SESSION_STATE_FOCUSED) environmentDepth_.release();
        __android_log_print(ANDROID_LOG_INFO, logTag, "Session state %d", next);
        switch (next) {
        case XR_SESSION_STATE_FOCUSED:
            // Permission prompts can finish after the session was created.
            input_.tryHandTrackers();
            input_.profileChanged();
            break;
        case XR_SESSION_STATE_STOPPING:
            passthrough_.release();
            if (running_) check(xrEndSession(session_), "xrEndSession");
            running_ = false;
            if (exitRequested_) exiting_ = true;
            break;
        case XR_SESSION_STATE_EXITING:
            exiting_ = true;
            break;
        case XR_SESSION_STATE_LOSS_PENDING:
            throw Failure("OpenXR session was lost", XR_ERROR_SESSION_LOST);
        default:
            break;
        }
    }

    void applyRecenters(XrTime displayTime) {
        while (!recenters_.empty() && recenters_.front().changeTime <= displayTime) {
            const auto change = recenters_.front();
            recenters_.pop_front();
            // The event describes the new natural origin in the old natural
            // frame. Its inverse preserves placed objects across a recenter.
            worldOrigin_ = change.poseValid ? compose(inverse(change.poseInPreviousSpace), worldOrigin_) : identityPose;
            XrSpace replacement = createSpace(session_, XR_REFERENCE_SPACE_TYPE_LOCAL, worldOrigin_);
            xrDestroySpace(world_);
            world_ = replacement;
            referenceChanged_ = true;
            worldPoseLost_ |= !change.poseValid;
        }
    }

    bool drawViews(XrTime time, bool transparent, bool androidSelect, bool depthAllowed,
                   ActivityCallbacks& android, StereoProjection& stereo) {
        XrViewLocateInfo locate{XR_TYPE_VIEW_LOCATE_INFO};
        locate.viewConfigurationType = stereoType;
        locate.space = world_;
        locate.displayTime = time;
        XrViewState state{XR_TYPE_VIEW_STATE};
        std::array<XrView, 2> views{{{XR_TYPE_VIEW}, {XR_TYPE_VIEW}}};
        uint32_t count = 0;
        check(xrLocateViews(session_, &locate, &state, views.size(), &count, views.data()), "xrLocateViews");
        constexpr auto validViews = XR_VIEW_STATE_ORIENTATION_VALID_BIT | XR_VIEW_STATE_POSITION_VALID_BIT;
        if (count != views.size() || (state.viewStateFlags & validViews) != validViews) return false;

        // Use the predicted center-eye pose for picking and placement. Views
        // always keep their independent pose and asymmetric optical projection.
        XrSpaceLocation head{XR_TYPE_SPACE_LOCATION};
        check(xrLocateSpace(viewSpace_, world_, time, &head), "xrLocateSpace(VIEW)");
        XrPosef center = views[0].pose;
        center.position = scale(add(views[0].pose.position, views[1].pose.position), .5f);
        if ((head.locationFlags & validPoseBits) == validPoseBits) center = head.pose;
        if (state_ == XR_SESSION_STATE_FOCUSED) {
            SceneInput input{};
            input.passthrough = transparent;
            input.referenceSpaceChanged = referenceChanged_;
            input.worldPoseLost = worldPoseLost_;
            constexpr auto trackedViews = XR_VIEW_STATE_POSITION_TRACKED_BIT | XR_VIEW_STATE_ORIENTATION_TRACKED_BIT;
            const bool worldTracked = (state.viewStateFlags & trackedViews) == trackedViews;
            input_.sample(world_, time, center, worldTracked, androidSelect, input, stereo.selectedExit);
            const Matrix view = viewMatrix(center);
            renderer_.beginFrame(view.data(), static_cast<double>(time) * 1e-9, input);
            referenceChanged_ = worldPoseLost_ = false;
            android.callbacksFor(renderer_);
        }
        // The acquired depth array is readable only until this frame's xrEndFrame.
        EnvironmentDepth* environment = nullptr;
        if (depthAllowed) {
            stereo.depthStartFailed = !environmentDepth_.start(instance_, session_);
            if (!stereo.depthStartFailed && environmentDepth_.acquire(world_, time)) environment = &environmentDepth_;
        }
        stereo.binocularDepth = environment != nullptr;
        for (size_t i = 0; i < views.size(); ++i) {
            const bool drawn = graphics_.drawEye(i, views[i], transparent, renderer_, environment, stereo.views[i]);
            stereo.binocularDepth = stereo.binocularDepth && drawn;
        }
        return true;
    }

    XrInstance instance_ = XR_NULL_HANDLE;
    XrSystemId system_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace world_ = XR_NULL_HANDLE, viewSpace_ = XR_NULL_HANDLE;
    XrPosef worldOrigin_ = identityPose;
    std::deque<XrEventDataReferenceSpaceChangePending> recenters_;
    XrSessionState state_ = XR_SESSION_STATE_UNKNOWN;
    XrEnvironmentBlendMode fallbackBlend_ = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
    Clock::time_point exitDeadline_{}, waitingDepthSince_{};
    bool hasOpaque_ = false, running_ = false, exiting_ = false, exitRequested_ = false;
    bool referenceChanged_ = true, worldPoseLost_ = true;
    bool rendererInitialized_ = false, firstStereo_ = false;
    bool supportsDepth_ = false, firstEnvironmentDepth_ = false;
    Features features_{};
    Graphics graphics_;
    Input input_;
    Passthrough passthrough_;
    EnvironmentDepth environmentDepth_;
    SceneRenderer renderer_;
};

struct AndroidState {
    bool resumed = false;
    bool back = false;
    bool selectDown = false;
    bool tapPending = false;
};

void onAppCommand(android_app* app, int32_t command) {
    auto& state = *static_cast<AndroidState*>(app->userData);
    switch (command) {
    case APP_CMD_RESUME:
        state.resumed = true;
        break;
    case APP_CMD_PAUSE:
    case APP_CMD_STOP:
        state.resumed = false;
        state.selectDown = state.tapPending = false;
        break;
    case APP_CMD_LOST_FOCUS:
        state.selectDown = state.tapPending = false;
        break;
    default:
        break;
    }
}

int32_t onInput(android_app* app, AInputEvent* event) {
    auto& state = *static_cast<AndroidState*>(app->userData);
    if (AInputEvent_getType(event) == AINPUT_EVENT_TYPE_KEY) {
        const int code = AKeyEvent_getKeyCode(event);
        const int action = AKeyEvent_getAction(event);
        if (code == AKEYCODE_BACK || code == AKEYCODE_ESCAPE) {
            if (action == AKEY_EVENT_ACTION_UP) state.back = true;
            return 1;
        }
        if (code == AKEYCODE_ENTER || code == AKEYCODE_DPAD_CENTER) {
            state.selectDown = action == AKEY_EVENT_ACTION_DOWN;
            if (state.selectDown) state.tapPending = true;
            return 1;
        }
    }
    if (AInputEvent_getType(event) == AINPUT_EVENT_TYPE_MOTION &&
        (AInputEvent_getSource(event) & AINPUT_SOURCE_CLASS_POINTER)) {
        const int action = AMotionEvent_getAction(event) & AMOTION_EVENT_ACTION_MASK;
        if (action == AMOTION_EVENT_ACTION_DOWN) state.selectDown = state.tapPending = true;
        else if (action == AMOTION_EVENT_ACTION_UP || action == AMOTION_EVENT_ACTION_CANCEL) state.selectDown = false;
        return 1;
    }
    return 0;
}

void run(android_app* app) {
    AndroidState state;
    app->userData = &state;
    app->onAppCmd = onAppCommand;
    app->onInputEvent = onInput;
    ActivityCallbacks callbacks(app->activity);
    std::unique_ptr<Runtime> runtime;
    bool finishing = false;
    auto nextSystemCheck = Clock::now();
    auto finish = [&]() {
        if (!finishing) {
            finishing = true;
            runtime.reset();
            ANativeActivity_finish(app->activity);
        }
    };

    while (!app->destroyRequested) {
        // An idle session must poll both the platform looper and OpenXR events.
        // With an active session xrWaitFrame paces rendering at the HMD cadence.
        int timeout = finishing || (!runtime && !state.resumed) ? -1 : 30;
        if (runtime && runtime->running() && !finishing) timeout = 0;
        for (;;) {
            android_poll_source* source = nullptr;
            int events = 0;
            int result = ALooper_pollOnce(timeout, nullptr, &events, reinterpret_cast<void**>(&source));
            if (result < 0) break;
            if (source) source->process(app, source);
            if (app->destroyRequested) break;
            timeout = 0;
        }
        if (app->destroyRequested || finishing) continue;
        try {
            // Presentation uses runtime swapchains. A visible Android Surface
            // is optional on immersive-only shells and after window recreation.
            const bool foreground = state.resumed;
            if (state.back) {
                if (runtime) runtime->requestExit();
                else finish();
                state.back = false;
            }
            if (finishing) continue;
            if (!runtime && foreground && Clock::now() >= nextSystemCheck) {
                runtime = std::make_unique<Runtime>();
                runtime->createInstance(app->activity);
            }
            if (!runtime) continue;
            if (!runtime->hasSession() && foreground && Clock::now() >= nextSystemCheck) {
                if (!runtime->createSessionIfAvailable()) nextSystemCheck = Clock::now() + std::chrono::milliseconds(400);
            }
            runtime->pollEvents();
            if (runtime->exiting()) { finish(); continue; }
            runtime->beginIfReady(foreground);
            if (runtime->running()) {
                runtime->frame(foreground, state.selectDown || state.tapPending, callbacks);
                state.tapPending = false;
            }
        } catch (const Failure& failure) {
            if (failure.result == XR_ERROR_INSTANCE_LOST || failure.result == XR_ERROR_SESSION_LOST) {
                __android_log_print(ANDROID_LOG_WARN, logTag, "%s; recreating the session", failure.what());
                runtime.reset();
                nextSystemCheck = Clock::now() + std::chrono::milliseconds(450);
            } else {
                __android_log_print(ANDROID_LOG_ERROR, logTag, "%s", failure.what());
                callbacks.error(failure.what());
                finish();
            }
        } catch (const std::exception& failure) {
            __android_log_print(ANDROID_LOG_ERROR, logTag, "%s", failure.what());
            callbacks.error(failure.what());
            finish();
        }
    }
}

}  // namespace
}  // namespace portal::xr

extern "C" void android_main(android_app* app) {
    try {
        portal::xr::run(app);
    } catch (const std::exception& failure) {
        __android_log_print(ANDROID_LOG_ERROR, portal::xr::logTag, "%s", failure.what());
        ANativeActivity_finish(app->activity);
    }
}
