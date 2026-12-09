#pragma once

#include "scene_math.h"

#include <array>
#include <cstdint>
#include <string>

namespace portal {

// OpenXR LOCAL space, metres, and an xyzw quaternion for the same palm joint
// every frame. A predicted but untracked pose is unsuitable for contact.
struct PhoneHandPose {
    bool tracked = false;
    float position[3] = {};
    float orientation[4] = {0, 0, 0, 1};
};

struct PhonePlane {
    float center[3] = {};
    float right[3] = {1, 0, 0};
    float up[3] = {0, 1, 0};
    float widthM = 0;
    float heightM = 0;
};

enum class PhoneAlignmentStatus {
    NeedTopLeft,
    NeedTopRight,
    NeedBottomRight,
    RetryTopRight,
    RetryBottomRight,
    RightHandLost,
    SupportHandLost,
    ReadyHandHeld,
    ReadyFixed,
    NeedDisplayTopLeft,
    NeedDisplayTopRight,
    NeedDisplayBottomRight,
    RetryDisplayTopRight,
    RetryDisplayBottomRight
};

struct PhoneAlignmentFrame {
    PhoneAlignmentStatus status = PhoneAlignmentStatus::NeedTopLeft;
    bool calibrated = false;        // Three accepted corners in one coordinate space.
    bool planeValid = false;        // This frame has a current LOCAL-space plane.
    bool nearPhoto = false;
    bool freshContact = false;      // A new optical pinch at, or beside and targeting, the photo.
    bool consumesSelect = true;     // Calibration, tracking recovery or a held corner.
    int acceptedCorners = 0;
    bool measuringCorner = false;
    float holdProgress = 0;
    float u = 0.5f, v = 0.5f;       // Top-left origin, valid while nearPhoto.
    PhonePlane plane;
};

const char* phoneAlignmentHint(PhoneAlignmentStatus status, bool english = false);
std::string phoneAlignmentGuide(const PhoneAlignmentFrame& frame, bool pinching);
PhoneAlignmentFrame contactOnCapturedPlane(const PhonePlane& plane, const float* pinch,
                                           const float* aimOrigin, const float* aimDirection, bool headAim);

// May be called from the Android UI thread. The XR frame thread owns all poses.
void requestPhoneRealignment();

class PhoneAlignment {
public:
    // Supply the displayed, EXIF-oriented image's width / height. With known
    // dimensions the three corners measure the black display area, so a new
    // photo fits into the same rectangle without repeating calibration.
    void setPhotoAspect(float aspect);
    // Also reset on LOCAL-space recenter or after moving a fixed phone.
    void reset();
    PhoneAlignmentFrame update(double monotonicSeconds, bool rightTracked,
                               const float pinchMidpoint[3], bool pinching,
                               const PhoneHandPose& supportHand,
                               const float* aimOrigin = nullptr,
                               const float* aimDirection = nullptr,
                               bool headAim = false);

private:
    using Point = scene::Vec3;

    std::uint32_t requestGeneration_ = 0;
    int cornerCount_ = 0;
    std::array<Point, 2> topEdge_{};
    PhonePlane calibratedPlane_;
    float photoAspect_ = 0;
    bool measuresDisplay_ = false;
    bool followsPalm_ = false;
    bool retryCorner_ = false;
    bool armed_ = false;
    bool consumesHold_ = true;
    bool sampling_ = false;
    bool sampleFollowsPalm_ = false;
    double sampleSince_ = 0;
    Point sampleOrigin_{}, sampleMean_{};
    unsigned int sampleCount_ = 0;
    double lastTime_ = -1;

    void acceptCorner(const Point& point);
    PhoneAlignmentStatus alignmentStatus() const;
    PhonePlane photoPlane(const PhoneHandPose& supportHand) const;
};

}  // namespace portal
