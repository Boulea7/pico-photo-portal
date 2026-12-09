#pragma once

#include "xr_common.h"

#include <algorithm>
#include <chrono>
#include <vector>

namespace portal::xr {

class Passthrough {
    using Clock = std::chrono::steady_clock;
public:
    void configure(XrInstance instance, const std::vector<XrEnvironmentBlendMode>& modes, bool supportsLayer) {
        const auto offers = [&](XrEnvironmentBlendMode mode) {
            return std::find(modes.begin(), modes.end(), mode) != modes.end();
        };
        alphaAvailable_ = offers(XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND);
        const bool opaque = offers(XR_ENVIRONMENT_BLEND_MODE_OPAQUE);
        bool canUseLayer = supportsLayer && opaque;
        if (canUseLayer) {
            create_ = resolve<PFN_xrCreatePassthroughFB>(instance, "xrCreatePassthroughFB");
            destroy_ = resolve<PFN_xrDestroyPassthroughFB>(instance, "xrDestroyPassthroughFB");
            createLayer_ = resolve<PFN_xrCreatePassthroughLayerFB>(instance, "xrCreatePassthroughLayerFB");
            destroyLayer_ = resolve<PFN_xrDestroyPassthroughLayerFB>(instance, "xrDestroyPassthroughLayerFB");
            setStyle_ = resolve<PFN_xrPassthroughLayerSetStyleFB>(instance, "xrPassthroughLayerSetStyleFB");
            canUseLayer = create_ && destroy_ && createLayer_ && destroyLayer_;
        }
        __android_log_print(ANDROID_LOG_INFO, logTag, "Passthrough modes: alpha=%d opaque=%d FB underlay=%d",
                            alphaAvailable_, opaque, canUseLayer);
        // Swan accepts ALPHA_BLEND frames even when no camera background is visible.
        // Prefer a running reconstruction layer behind the transparent projection.
        if (canUseLayer) mode_ = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
        else if (alphaAvailable_) mode_ = XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND;
        else throw std::runtime_error("头显未提供可用的环境透视，无法在房间中放置照片。");
    }

    void activate(XrSession session) {
        if (mode_ == XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND || layer_) return;
        XrPassthroughCreateInfoFB create{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
        create.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
        XrPassthroughFB created = XR_NULL_HANDLE;
        const XrResult cameraResult = create_(session, &create, &created);
        if (useAlphaIfUnsupported(cameraResult, "xrCreatePassthroughFB")) return;
        checkResult(cameraResult, "头显未能启动环境透视");
        if (!created) throw std::runtime_error("头显没有返回已启动的环境透视。");
        passthrough_ = created;
        __android_log_print(ANDROID_LOG_INFO, logTag, "xrCreatePassthroughFB succeeded");
        XrPassthroughLayerCreateInfoFB info{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
        info.passthrough = passthrough_;
        info.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
        info.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
        XrPassthroughLayerFB layer = XR_NULL_HANDLE;
        const XrResult layerResult = createLayer_(session, &info, &layer);
        if (useAlphaIfUnsupported(layerResult, "xrCreatePassthroughLayerFB")) return;
        if (XR_FAILED(layerResult)) release();
        checkResult(layerResult, "头显未能创建环境透视图层");
        if (!layer) { release(); throw std::runtime_error("头显没有返回正在运行的环境透视图层。"); }
        layer_ = layer;
        __android_log_print(ANDROID_LOG_INFO, logTag, "xrCreatePassthroughLayerFB succeeded, purpose=reconstruction");
        XrPassthroughStyleFB style{XR_TYPE_PASSTHROUGH_STYLE_FB};
        style.textureOpacityFactor = 1.f;
        const XrResult styleResult = setStyle_ ? setStyle_(layer_, &style) : XR_ERROR_FUNCTION_UNSUPPORTED;
        if (XR_SUCCEEDED(styleResult)) {
            __android_log_print(ANDROID_LOG_INFO, logTag, "FB reconstruction underlay started, camera opacity=1");
            return;
        }
        if (styleResult == XR_ERROR_INSTANCE_LOST || styleResult == XR_ERROR_SESSION_LOST ||
            styleResult == XR_ERROR_HANDLE_INVALID || denied(styleResult)) {
            release();
            checkResult(styleResult, "头显的环境透视图层已失效");
        }
        // B3110 creates a running layer, then returns FEATURE_UNSUPPORTED for styling.
        // Its camera can still be submitted using the runtime's original appearance.
        __android_log_print(ANDROID_LOG_WARN, logTag,
                            "FB reconstruction underlay started, style=runtime-default (xrPassthroughLayerSetStyleFB %d)",
                            styleResult);
    }

    void restart(XrSession session) {
        release();
        activate(session);
    }

    void stateChanged(XrSession session, XrPassthroughStateChangedFlagsFB flags, bool running) {
        // FB can still deliver a queued event after its handles were released
        // and the same session switched to the runtime's core alpha mode.
        if (!running || !layer_) return;
        if (flags & XR_PASSTHROUGH_STATE_CHANGED_NON_RECOVERABLE_ERROR_BIT_FB)
            throw std::runtime_error("头显的环境透视已停止，请检查系统透视后重试。");
        const auto previousDeadline = recoveryDeadline_;
        if (flags & XR_PASSTHROUGH_STATE_CHANGED_REINIT_REQUIRED_BIT_FB) restart(session);
        if (flags & XR_PASSTHROUGH_STATE_CHANGED_RESTORED_ERROR_BIT_FB) {
            recovering_ = false;
            recoveryDeadline_ = {};
        } else if (flags & XR_PASSTHROUGH_STATE_CHANGED_RECOVERABLE_ERROR_BIT_FB) {
            // The runtime owns recovery and may report RESTORED in a later
            // poll. A simultaneous handle reinit does not renew the timeout.
            recovering_ = true;
            recoveryDeadline_ = previousDeadline;
        }
    }

    bool canProject(bool focused, Clock::time_point now = Clock::now()) {
        if (!recovering_) return true;
        // System dialogs and display sleep may keep the wearer away for much
        // longer than the camera itself needs. Only time a focused interruption.
        if (!focused) recoveryDeadline_ = {};
        else if (recoveryDeadline_ == Clock::time_point{}) recoveryDeadline_ = now + std::chrono::seconds(4);
        else if (now >= recoveryDeadline_)
            throw std::runtime_error("头显的环境透视未能恢复，请检查系统透视后重试。");
        return false;
    }

    XrEnvironmentBlendMode mode() const { return mode_; }
    bool hasUnderlay() const { return layer_ != XR_NULL_HANDLE; }

    bool endFrame(XrSession session, const XrFrameState& frame, const XrCompositionLayerProjection* projection) {
        XrCompositionLayerPassthroughFB room{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
        room.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
        room.layerHandle = layer_;
        std::array<const XrCompositionLayerBaseHeader*, 2> layers{};
        XrFrameEndInfo end{XR_TYPE_FRAME_END_INFO};
        end.displayTime = frame.predictedDisplayTime;
        end.environmentBlendMode = mode_;
        if (frame.shouldRender) {
            // Keep the room visible even if tracking has not produced valid
            // projection views or Android has temporarily paused the activity.
            if (mode_ == XR_ENVIRONMENT_BLEND_MODE_OPAQUE) {
                if (!layer_) throw std::runtime_error("头显未提供正在运行的环境透视图层。");
                layers[end.layerCount++] = reinterpret_cast<const XrCompositionLayerBaseHeader*>(&room);
            }
            if (projection && !recovering_)
                layers[end.layerCount++] = reinterpret_cast<const XrCompositionLayerBaseHeader*>(projection);
        }
        end.layers = end.layerCount ? layers.data() : nullptr;
        const XrResult result = xrEndFrame(session, &end);
        // The compositor may reject the background layer itself while the
        // camera recovers. Continue polling for RESTORED within the same deadline.
        if (recovering_ && (result == XR_ERROR_LAYER_INVALID || result == XR_ERROR_RUNTIME_FAILURE)) return false;
        // The failed call consumed this frame. Submit the scene with the new
        // blend mode after the next xrWaitFrame/xrBeginFrame pair.
        if (mode_ == XR_ENVIRONMENT_BLEND_MODE_OPAQUE && useAlphaIfUnsupported(result, "xrEndFrame")) return false;
        checkResult(result, "头显未能合成环境透视画面");
        return true;
    }

    void release() {
        if (layer_ && destroyLayer_) destroyLayer_(layer_);
        if (passthrough_ && destroy_) destroy_(passthrough_);
        layer_ = XR_NULL_HANDLE;
        passthrough_ = XR_NULL_HANDLE;
        recovering_ = false;
        recoveryDeadline_ = {};
    }

private:
    bool useAlphaIfUnsupported(XrResult result, const char* stage) {
        if (!alphaAvailable_ || (result != XR_ERROR_FEATURE_UNSUPPORTED && result != XR_ERROR_FUNCTION_UNSUPPORTED &&
                                 result != XR_ERROR_ENVIRONMENT_BLEND_MODE_UNSUPPORTED)) return false;
        release();
        mode_ = XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND;
        __android_log_print(ANDROID_LOG_WARN, logTag, "%s returned %d, preserving scene with core ALPHA_BLEND", stage, result);
        return true;
    }

    static bool denied(XrResult result) {
        return result == XR_ERROR_NOT_PERMITTED_PASSTHROUGH_FB || result == XR_ERROR_PERMISSION_INSUFFICIENT;
    }

    static void checkResult(XrResult result, const char* operation) {
        if (denied(result))
            throw Failure("头显拒绝了环境透视，请检查系统透视设置后重试", result);
        check(result, operation);
    }

    PFN_xrCreatePassthroughFB create_ = nullptr;
    PFN_xrDestroyPassthroughFB destroy_ = nullptr;
    PFN_xrCreatePassthroughLayerFB createLayer_ = nullptr;
    PFN_xrDestroyPassthroughLayerFB destroyLayer_ = nullptr;
    PFN_xrPassthroughLayerSetStyleFB setStyle_ = nullptr;
    XrPassthroughFB passthrough_ = XR_NULL_HANDLE;
    XrPassthroughLayerFB layer_ = XR_NULL_HANDLE;
    XrEnvironmentBlendMode mode_ = XR_ENVIRONMENT_BLEND_MODE_ALPHA_BLEND;
    bool alphaAvailable_ = false;
    bool recovering_ = false;
    Clock::time_point recoveryDeadline_{};
};

}  // namespace portal::xr
