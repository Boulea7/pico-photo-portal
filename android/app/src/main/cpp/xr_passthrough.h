#pragma once

#include "xr_common.h"

namespace portal::xr {

class Passthrough {
public:
    void resolveFunctions(XrInstance instance) {
        create_ = resolve<PFN_xrCreatePassthroughFB>(instance, "xrCreatePassthroughFB");
        destroy_ = resolve<PFN_xrDestroyPassthroughFB>(instance, "xrDestroyPassthroughFB");
        createLayer_ = resolve<PFN_xrCreatePassthroughLayerFB>(instance, "xrCreatePassthroughLayerFB");
        destroyLayer_ = resolve<PFN_xrDestroyPassthroughLayerFB>(instance, "xrDestroyPassthroughLayerFB");
        start_ = resolve<PFN_xrPassthroughStartFB>(instance, "xrPassthroughStartFB");
        resumeLayer_ = resolve<PFN_xrPassthroughLayerResumeFB>(instance, "xrPassthroughLayerResumeFB");
        supported_ = create_ && destroy_ && createLayer_ && destroyLayer_ && start_ && resumeLayer_;
    }

    void activate(XrSession session) {
        if (!supported_ || layer_) return;
        XrPassthroughCreateInfoFB create{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
        XrPassthroughFB created = XR_NULL_HANDLE;
        XrResult result = create_(session, &create, &created);
        if (XR_SUCCEEDED(result)) {
            passthrough_ = created;
            XrPassthroughLayerCreateInfoFB info{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
            info.passthrough = passthrough_;
            info.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
            XrPassthroughLayerFB layer = XR_NULL_HANDLE;
            result = createLayer_(session, &info, &layer);
            if (XR_SUCCEEDED(result)) layer_ = layer;
        }
        if (XR_SUCCEEDED(result)) result = start_(passthrough_);
        if (XR_SUCCEEDED(result)) result = resumeLayer_(layer_);
        active_ = XR_SUCCEEDED(result);
        __android_log_print(ANDROID_LOG_INFO, logTag, "Passthrough layer startup: %d", result);
        if (!active_) release();
    }

    void stateChanged(XrSession session, XrPassthroughStateChangedFlagsFB flags, bool running) {
        if (flags & XR_PASSTHROUGH_STATE_CHANGED_NON_RECOVERABLE_ERROR_BIT_FB) {
            release();
            supported_ = false;
        } else if (flags & XR_PASSTHROUGH_STATE_CHANGED_REINIT_REQUIRED_BIT_FB) {
            release();
            if (running) activate(session);
        } else if (flags & XR_PASSTHROUGH_STATE_CHANGED_RECOVERABLE_ERROR_BIT_FB) {
            active_ = false;
        } else if (flags & XR_PASSTHROUGH_STATE_CHANGED_RESTORED_ERROR_BIT_FB) {
            active_ = layer_ != XR_NULL_HANDLE;
        }
    }

    XrPassthroughLayerFB activeLayer() const { return active_ ? layer_ : XR_NULL_HANDLE; }

    void release() {
        if (layer_ && destroyLayer_) destroyLayer_(layer_);
        if (passthrough_ && destroy_) destroy_(passthrough_);
        layer_ = XR_NULL_HANDLE;
        passthrough_ = XR_NULL_HANDLE;
        active_ = false;
    }

private:
    PFN_xrCreatePassthroughFB create_ = nullptr;
    PFN_xrDestroyPassthroughFB destroy_ = nullptr;
    PFN_xrCreatePassthroughLayerFB createLayer_ = nullptr;
    PFN_xrDestroyPassthroughLayerFB destroyLayer_ = nullptr;
    PFN_xrPassthroughStartFB start_ = nullptr;
    PFN_xrPassthroughLayerResumeFB resumeLayer_ = nullptr;
    XrPassthroughFB passthrough_ = XR_NULL_HANDLE;
    XrPassthroughLayerFB layer_ = XR_NULL_HANDLE;
    bool active_ = false, supported_ = false;
};

}  // namespace portal::xr
