#pragma once

#include "scene_renderer.h"
#include "screen_photo.h"
#include "xr_common.h"

#include <deque>

namespace portal::xr {

class OpticalPickup {
public:
    enum class Action { None, OpenCamera, SaveCrop };

    void begin(int64_t attempt);
    void interrupt(bool lostOrigin = false);
    Action input(XrTime time, const SceneInput& hand, int64_t readyPhoto);
    bool offer(const screenphoto::FrameView& frame, XrTime exposure,
               const XrPosef& cameraInWorld, const XrPosef& headInWorld);
    void describe(SceneInput& output) const;
    void saved();
    bool acquiring() const { return acquiring_; }
    bool ready() const { return stage_ == OpticalCaptureStage::Ready; }
    int64_t attempt() const { return attempt_; }
    const screenphoto::Photo& crop() const { return crop_; }

private:
    struct Contact { XrTime time; XrVector3f point; };
    void retry(const char* guide);
    bool contactAt(XrTime time, XrVector3f& point) const;

    int64_t attempt_ = 0, photo_ = 0;
    OpticalCaptureStage stage_ = OpticalCaptureStage::Off;
    const char* guide_ = nullptr;
    bool armed_ = false, acquiring_ = false;
    XrTime requestedAt_ = 0, firstFrame_ = 0, lastFrame_ = 0, candidateTime_ = 0, frozenSince_ = 0;
    screenphoto::Quad candidate_{};
    std::deque<Contact> contacts_;
    PhonePlane plane_{};
    screenphoto::Photo crop_;
};

}  // namespace portal::xr
