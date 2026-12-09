#include "phone_alignment.h"

#include <algorithm>
#include <atomic>
#include <cmath>

namespace portal {
namespace {

using scene::Vec3;
using scene::vec;

std::atomic<std::uint32_t> resetGeneration{0};
constexpr double cornerHoldSeconds = 0.24;
constexpr float cornerStabilityM = 0.009f;
constexpr float minSideM = 0.018f;
constexpr float maxSideM = 0.23f;

bool finite(Vec3 p) {
    return std::isfinite(p.x) && std::isfinite(p.y) && std::isfinite(p.z);
}

void store(Vec3 p, float (&dest)[3]) {
    dest[0] = p.x;
    dest[1] = p.y;
    dest[2] = p.z;
}

bool usablePalm(const PhoneHandPose& palm) {
    if (!palm.tracked || !finite(vec(palm.position))) return false;
    const Vec3 q = vec(palm.orientation);
    const float w = palm.orientation[3];
    const float normSq = dot(q, q) + w * w;
    return normSq >= 0.8f && normSq <= 1.2f;
}

Vec3 rotateByPalm(const PhoneHandPose& palm, Vec3 p, bool inverse = false) {
    const Vec3 q = vec(palm.orientation) * (inverse ? -1.f : 1.f);
    const float w = palm.orientation[3];
    const Vec3 t = cross(q, p) * (2.f / (dot(q, q) + w * w));
    return p + t * w + cross(q, t);
}

PhonePlane worldPlane(const PhonePlane& local, const PhoneHandPose& palm) {
    PhonePlane world = local;
    store(vec(palm.position) + rotateByPalm(palm, vec(local.center)), world.center);
    store(rotateByPalm(palm, vec(local.right)), world.right);
    store(rotateByPalm(palm, vec(local.up)), world.up);
    return world;
}

bool validSide(float metres) {
    return metres >= minSideM && metres <= maxSideM;
}

// Measure both physical side lengths and axes. EXIF or a screen aspect alone
// cannot supply the rectangle's size, location or tilt in tracking space.
bool fitRectangle(Vec3 topLeft, Vec3 topRight, Vec3 bottomRight, PhonePlane& plane) {
    const Vec3 across = topRight - topLeft;
    const Vec3 downEdge = bottomRight - topRight;
    const float width = length(across);
    const float downLength = length(downEdge);
    if (!validSide(width) || !validSide(downLength)) return false;
    const Vec3 right = across * (1.f / width);
    const float shear = dot(right, downEdge);
    if (std::abs(shear) > downLength * 0.36f) return false;

    const Vec3 down = downEdge - right * shear;
    const float height = length(down);
    if (!validSide(height)) return false;
    store(topLeft + across * 0.5f + down * 0.5f, plane.center);
    store(right, plane.right);
    store(down * (-1.f / height), plane.up);
    plane.widthM = width;
    plane.heightM = height;
    return true;
}

void setHit(PhoneAlignmentFrame& out, float x, float y) {
    out.nearPhoto = true;
    out.u = std::clamp(0.5f + x / out.plane.widthM, 0.f, 1.f);
    out.v = std::clamp(0.5f - y / out.plane.heightM, 0.f, 1.f);
}

void locateContact(PhoneAlignmentFrame& out, Vec3 fingers,
                   const float* aimOrigin, const float* aimDirection, bool headAim) {
    const PhonePlane& p = out.plane;
    const Vec3 right = vec(p.right), up = vec(p.up), normal = cross(right, up);
    const Vec3 relative = fingers - vec(p.center);
    const float x = dot(relative, right), y = dot(relative, up), depth = dot(relative, normal);
    const float dx = std::max(std::abs(x) - p.widthM * 0.5f, 0.f);
    const float dy = std::max(std::abs(y) - p.heightM * 0.5f, 0.f);
    constexpr float edgeToleranceM = 0.004f;
    if (dx <= edgeToleranceM && dy <= edgeToleranceM && std::abs(depth) <= 0.022f) {
        setHit(out, x, y);
        return;
    }

    // A side pinch can be roughly two photo-widths beyond the visible edge.
    // It also needs a ray toward this rectangle. The distance cap excludes a
    // distant pinch even if the viewer happens to be looking at the phone.
    const float reach = std::min(0.21f, std::max(0.065f, 2.25f * p.widthM));
    const float forward = std::max(depth, 0.f);
    if (depth < -0.025f || dx*dx + dy*dy + forward*forward > reach*reach ||
        dy > std::min(0.075f, p.heightM * 0.8f) || !aimOrigin || !aimDirection) return;
    const Vec3 origin = vec(aimOrigin), direction = vec(aimDirection);
    if (!finite(origin) || !finite(direction) || length(direction) < 0.001f) return;
    const Vec3 ray = unit(direction);
    const float incidence = dot(normal, ray);
    if (incidence >= -0.08f) return;
    const float t = dot(normal, vec(p.center) - origin) / incidence;
    if (t < 0 || !std::isfinite(t)) return;
    const Vec3 hit = origin - vec(p.center) + ray * t;
    const float hitX = dot(hit, right), hitY = dot(hit, up);
    const float outsideX = std::max(std::abs(hitX) - p.widthM * 0.5f, 0.f);
    const float outsideY = std::max(std::abs(hitY) - p.heightM * 0.5f, 0.f);
    // With no gaze or optical pointing ray, head direction is coarser. Allow
    // at most six degrees around the image, capped at 6 cm and one image width.
    const float aimMargin = headAim ? std::min({t * 0.105f, 0.06f, p.widthM}) : edgeToleranceM;
    if (outsideX * outsideX + outsideY * outsideY <= aimMargin * aimMargin) {
        setHit(out, hitX, hitY);
    }
}

}  // namespace

void requestPhoneRealignment() {
    resetGeneration.fetch_add(1, std::memory_order_relaxed);
}

void PhoneAlignment::reset() {
    const float aspect = photoAspect_;
    *this = PhoneAlignment{};
    photoAspect_ = aspect;
    requestGeneration_ = resetGeneration.load(std::memory_order_relaxed);
}

void PhoneAlignment::setPhotoAspect(float aspect) {
    if (!std::isfinite(aspect) || aspect < 1.f / 16384 || aspect > 16384.f) return;
    if (!measuresDisplay_ && (cornerCount_ || sampling_)) {
        // A size-unknown source can still be calibrated using only its
        // image corners. Those three points do not establish the viewport for
        // a different crop. Ask for the display corners on an aspect change.
        const bool changed = photoAspect_ > 0 &&
            std::abs(aspect - photoAspect_) > 0.01f * std::max(aspect, photoAspect_);
        const bool disagreesWithMeasurement = photoAspect_ == 0 && cornerCount_ == 3 &&
            std::abs(std::log((calibratedPlane_.widthM / calibratedPlane_.heightM) / aspect)) > 0.25f;
        if (changed || disagreesWithMeasurement) reset();
    }
    photoAspect_ = aspect;
}

PhonePlane PhoneAlignment::photoPlane(const PhoneHandPose& supportHand) const {
    PhonePlane p = followsPalm_ ? worldPlane(calibratedPlane_, supportHand) : calibratedPlane_;
    if (measuresDisplay_) {
        // The companion shows the original centered inside the measured black
        // area. Keeping its center fixed also works when a new image switches
        // from width-limited to height-limited (or the reverse).
        p.widthM = std::min(p.widthM, p.heightM * photoAspect_);
        p.heightM = p.widthM / photoAspect_;
    }
    return p;
}

PhoneAlignmentStatus PhoneAlignment::alignmentStatus() const {
    const bool display = (cornerCount_ || sampling_) ? measuresDisplay_ : photoAspect_ > 0;
    if (cornerCount_ == 0) {
        return display ? PhoneAlignmentStatus::NeedDisplayTopLeft : PhoneAlignmentStatus::NeedTopLeft;
    }
    if (cornerCount_ == 1) {
        if (display) return retryCorner_ ? PhoneAlignmentStatus::RetryDisplayTopRight :
                                          PhoneAlignmentStatus::NeedDisplayTopRight;
        return retryCorner_ ? PhoneAlignmentStatus::RetryTopRight : PhoneAlignmentStatus::NeedTopRight;
    }
    if (cornerCount_ == 2) {
        if (display) return retryCorner_ ? PhoneAlignmentStatus::RetryDisplayBottomRight :
                                          PhoneAlignmentStatus::NeedDisplayBottomRight;
        return retryCorner_ ? PhoneAlignmentStatus::RetryBottomRight : PhoneAlignmentStatus::NeedBottomRight;
    }
    return followsPalm_ ? PhoneAlignmentStatus::ReadyHandHeld : PhoneAlignmentStatus::ReadyFixed;
}

void PhoneAlignment::acceptCorner(const Point& point) {
    // Decide the attachment at the first corner. A later glimpse of a free
    // left hand must never move a phone which was calibrated on a table.
    if (cornerCount_ == 0) {
        topEdge_[0] = point;
        followsPalm_ = sampleFollowsPalm_;
    } else if (cornerCount_ == 1) {
        if (!validSide(length(point - topEdge_[0]))) {
            retryCorner_ = true;
            return;
        }
        topEdge_[1] = point;
    } else if (!fitRectangle(topEdge_[0], topEdge_[1], point, calibratedPlane_)) {
        retryCorner_ = true;
        return;
    }
    retryCorner_ = false;
    ++cornerCount_;
}

PhoneAlignmentFrame PhoneAlignment::update(double time, bool rightTracked,
                                          const float pinchMidpoint[3], bool pinching,
                                          const PhoneHandPose& supportHand,
                                          const float* aimOrigin, const float* aimDirection,
                                          bool headAim) {
    if (requestGeneration_ != resetGeneration.load(std::memory_order_relaxed)) reset();
    const bool clockOK = std::isfinite(time) && time >= 0;
    if (!clockOK || (lastTime_ >= 0 && (time < lastTime_ || time - lastTime_ > 0.25))) {
        // A paused or interrupted stream cannot supply a pinch-down edge.
        armed_ = false;
        consumesHold_ = true;
        sampling_ = false;
    }
    lastTime_ = clockOK ? time : -1;
    const bool palmOK = usablePalm(supportHand);
    const bool needsPalm = (cornerCount_ > 0 && followsPalm_) || (sampling_ && sampleFollowsPalm_);

    PhoneAlignmentFrame out;
    out.calibrated = cornerCount_ == 3;
    out.status = alignmentStatus();
    if (out.calibrated && (!followsPalm_ || palmOK)) {
        out.plane = photoPlane(supportHand);
        out.planeValid = true;
    }
    if (!clockOK || !rightTracked || !pinchMidpoint || !finite(vec(pinchMidpoint)) ||
        (needsPalm && !palmOK)) {
        out.status = needsPalm && !palmOK ? PhoneAlignmentStatus::SupportHandLost :
                                            PhoneAlignmentStatus::RightHandLost;
        armed_ = false;
        consumesHold_ = true;
        sampling_ = false;
        return out;
    }

    // Require an observed open hand after startup, a calibration hold, or a
    // tracking interruption. Dragging an already-closed hand over the screen
    // also cannot create a new grab.
    const bool freshPinch = pinching && armed_;
    armed_ = !pinching;
    if (!pinching) {
        sampling_ = false;
        consumesHold_ = false;
    }
    const Vec3 fingers = vec(pinchMidpoint);
    if (out.calibrated) {
        locateContact(out, fingers, aimOrigin, aimDirection, headAim);
        out.consumesSelect = consumesHold_;
        out.freshContact = freshPinch && !consumesHold_ && out.nearPhoto;
        return out;
    }

    if (freshPinch) {
        if (cornerCount_ == 0) measuresDisplay_ = photoAspect_ > 0;
        sampleFollowsPalm_ = cornerCount_ ? followsPalm_ :
            palmOK && length(fingers - vec(supportHand.position)) <= 0.20f;
        sampleCount_ = 0;
        sampling_ = true;
        consumesHold_ = true;
    }
    if (!sampling_) return out;
    const Vec3 sample = sampleFollowsPalm_ ?
        rotateByPalm(supportHand, fingers - vec(supportHand.position), true) : fingers;
    if (sampleCount_ == 0 || length(sample - sampleOrigin_) > cornerStabilityM) {
        sampleSince_ = time;
        sampleOrigin_ = sample;
        sampleMean_ = sample;
        sampleCount_ = 1;
    } else {
        ++sampleCount_;
        sampleMean_ = mix(sampleMean_, sample, 1.f / static_cast<float>(sampleCount_));
    }
    out.holdProgress = static_cast<float>(std::clamp((time - sampleSince_) / cornerHoldSeconds, 0., 1.));
    if (out.holdProgress >= 1 && sampleCount_ >= 3) {
        acceptCorner(sampleMean_);
        sampling_ = false;
        out.holdProgress = 0;
        out.status = alignmentStatus();
        if (cornerCount_ == 3) {
            out.calibrated = out.planeValid = true;
            out.plane = photoPlane(supportHand);
        }
    }
    return out;
}

const char* phoneAlignmentHint(PhoneAlignmentStatus status, bool english) {
    switch (status) {
        case PhoneAlignmentStatus::NeedTopLeft:
            return english ? "Hold the phone in your left hand, or set it down and move that hand away. Pinch and hold the photo’s top left." :
                             "左手托住手机，或放稳并移开左手。捏住照片左上角。";
        case PhoneAlignmentStatus::NeedTopRight:
            return english ? "Release, then pinch and hold the photo’s top right." : "松开，在照片右上角捏住片刻。";
        case PhoneAlignmentStatus::NeedBottomRight:
            return english ? "Release, then pinch and hold the photo’s bottom right." : "松开，在照片右下角捏住片刻。";
        case PhoneAlignmentStatus::RetryTopRight:
            return english ? "Try the top right again. Use the opposite end of the photo’s top edge." : "请在照片上边缘另一端重新捏住右上角。";
        case PhoneAlignmentStatus::RetryBottomRight:
            return english ? "Try the bottom right again, directly below the top right." : "请在右上角正下方重新捏住照片右下角。";
        case PhoneAlignmentStatus::NeedDisplayTopLeft:
            return english ? "Hold the phone in your left hand, or set it down and move that hand away. Pinch the top left of its black display area." :
                             "左手托住手机，或放稳并移开左手。捏住黑底显示区左上角。";
        case PhoneAlignmentStatus::NeedDisplayTopRight:
            return english ? "Release, then hold the top right of the display area, including its black bars." :
                             "松开，捏住黑底显示区的右上角，包含留黑边。";
        case PhoneAlignmentStatus::NeedDisplayBottomRight:
            return english ? "Release, then hold the bottom right of the display area, above any browser toolbar." :
                             "松开，捏住黑底显示区的右下角，避开浏览器工具栏。";
        case PhoneAlignmentStatus::RetryDisplayTopRight:
            return english ? "Try the opposite end of the display area’s top edge." : "请重新捏住黑底显示区右上角，与左上角分开。";
        case PhoneAlignmentStatus::RetryDisplayBottomRight:
            return english ? "Try the display area’s bottom right, directly below its top right." :
                             "请在右上角正下方重新捏住黑底显示区右下角。";
        case PhoneAlignmentStatus::RightHandLost:
            return english ? "Show your open right hand to the headset." : "让头显看到张开的右手。";
        case PhoneAlignmentStatus::SupportHandLost:
            return english ? "Bring your phone-holding left hand back into view. Realign if your grip changed." :
                             "让托手机的左手回到视野中。换过握姿请重新对齐。";
        case PhoneAlignmentStatus::ReadyHandHeld:
            return english ? "Look at the photo and pinch beside it. Realign after changing your grip." :
                             "看向照片，在它旁边捏取。换握姿后请重新对齐。";
        case PhoneAlignmentStatus::ReadyFixed:
            return english ? "Keep the phone still. Look at the photo and pinch beside it. Realign after moving the phone." :
                             "保持手机不动。看向照片，在它旁边捏取。移动手机后请重新对齐。";
    }
    return "";
}

}  // namespace portal
