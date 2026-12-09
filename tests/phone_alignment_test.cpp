#include "phone_alignment.h"

#include <array>
#include <cmath>
#include <cstdio>
#include <limits>
#include <stdexcept>

namespace {

using portal::PhoneAlignment;
using portal::PhoneAlignmentFrame;
using portal::PhoneAlignmentStatus;
using portal::PhoneHandPose;
using Point = std::array<float, 3>;

constexpr Point tl{-0.036f, 0.026f, -0.45f};
constexpr Point tr{0.036f, 0.026f, -0.45f};
constexpr Point br{0.036f, -0.026f, -0.45f};
constexpr Point center{0, 0, -0.45f};
constexpr Point origin{};
constexpr Point forward{0, 0, -1};

void expect(bool value, const char* reason) {
    if (!value) throw std::runtime_error(reason);
}

bool close(float a, float b) {
    return std::abs(a - b) < 0.0001f;
}

struct Trial {
    PhoneAlignment tracker;
    PhoneHandPose palm;
    double now = 0;
    PhoneAlignmentFrame step(Point position, bool pinching, bool tracked = true,
                             const Point* direction = nullptr, bool headAim = false) {
        now += 0.02;
        return tracker.update(now, tracked, position.data(), pinching, palm,
                              direction ? origin.data() : nullptr,
                              direction ? direction->data() : nullptr, headAim);
    }
    PhoneAlignmentFrame corner(Point position) {
        step(position, false);
        PhoneAlignmentFrame result;
        for (int i = 0; i < 16; ++i) result = step(position, true);
        return result;
    }
    PhoneAlignmentFrame pinch(Point position, const Point* direction = nullptr, bool headAim = false) {
        step(position, false);
        return step(position, true, true, direction, headAim);
    }
    void fixed() {
        expect(corner(tl).status == PhoneAlignmentStatus::NeedTopRight, "first corner");
        expect(corner(tr).status == PhoneAlignmentStatus::NeedBottomRight, "second corner");
        const auto frame = corner(br);
        expect(frame.calibrated && frame.planeValid &&
               frame.status == PhoneAlignmentStatus::ReadyFixed, "fixed plane ready");
        expect(frame.consumesSelect && !frame.freshContact, "last calibration hold cannot grab");
    }
};

void cornerOrderAndStability() {
    Trial t;
    for (int i = 0; i < 30; ++i) {
        auto f = t.step(tl, true);
        expect(f.status == PhoneAlignmentStatus::NeedTopLeft && !f.freshContact, "start closed");
    }
    t.step(tl, false);
    t.step(tl, true);
    t.step(tl, true);
    expect(t.step(tl, false).status == PhoneAlignmentStatus::NeedTopLeft, "brief pinch not a corner");
    for (int i = 0; i < 40; ++i) {
        auto f = t.step((i / 3) % 2 ? tl : tr, true);
        expect(f.status == PhoneAlignmentStatus::NeedTopLeft, "moving fingers not a corner");
    }
    expect(t.corner(tl).status == PhoneAlignmentStatus::NeedTopRight, "first stable corner");
    expect(t.corner(tl).status == PhoneAlignmentStatus::RetryTopRight, "duplicate corner");
    expect(t.corner({0.35f, 0.026f, -0.45f}).status == PhoneAlignmentStatus::RetryTopRight,
           "room-sized top edge");
    expect(t.corner(tr).status == PhoneAlignmentStatus::NeedBottomRight, "retry top edge");
    expect(t.corner(tl).status == PhoneAlignmentStatus::RetryBottomRight, "collinear third corner");
    const auto f = t.corner(br);
    expect(close(f.plane.widthM, 0.072f) && close(f.plane.heightM, 0.052f), "measured image size");
    expect(close(f.plane.center[2], -0.45f) && close(f.plane.right[0], 1) &&
           close(f.plane.up[1], 1), "world plane axes");
    auto corner = t.pinch(tl);
    expect(corner.freshContact && !corner.consumesSelect && close(corner.u, 0) &&
           close(corner.v, 0), "direct top-left hit with top-left UV");
    corner = t.pinch(br);
    expect(corner.freshContact && close(corner.u, 1) && close(corner.v, 1), "bottom-right UV");
}

void contactAndRecovery() {
    Trial t;
    t.fixed();
    const Point freeAir{0.11f, 0.15f, -0.36f};
    expect(!t.pinch(freeAir).freshContact, "air pinch");
    expect(!t.step(center, true).freshContact, "dragging an already closed hand over the screen");
    expect(t.pinch(center).freshContact, "released and pinched on screen");
    expect(!t.step(center, true).freshContact, "held pinch fires once");
    const auto lost = t.step(center, false, false);
    expect(lost.planeValid && lost.status == PhoneAlignmentStatus::RightHandLost, "right was lost");
    expect(!t.step(center, true).freshContact, "closed reacquired hand");
    expect(t.pinch(center).freshContact, "tracked release rearms");
    t.step(center, false);
    t.now += 0.5;
    expect(!t.step(center, true).freshContact, "unobserved frame gap");
    t.step(center, false);
    const float nan = std::numeric_limits<float>::quiet_NaN();
    expect(!t.step({nan, 0, 0}, true).freshContact, "invalid pinch coordinate");
    expect(!t.step(center, true).freshContact, "invalid data disarms pinch");
    portal::requestPhoneRealignment();
    auto reset = t.step(center, true);
    expect(!reset.planeValid && !reset.calibrated && !reset.freshContact &&
           reset.status == PhoneAlignmentStatus::NeedTopLeft, "UI reset while pinching");
}

void aimedSidePickup() {
    Trial t;
    t.fixed();
    for (const float widths : {1.3f, 1.8f}) {
        const Point side{tr[0] + widths * 0.072f, 0.01f, -0.43f};
        expect(!t.pinch(side).freshContact, "near right side without targeting");
        const auto aimed = t.pinch(side, &forward);
        expect(aimed.freshContact && close(aimed.u, 0.5f) && close(aimed.v, 0.5f),
               "photo-targeted side pinch at reference-video offset");
    }
    const Point side{0.14f, 0, -0.43f};
    const Point slightlyHigh{0, 0.068f, -0.45f};
    const Point away{0, 0.20f, -0.45f};
    const Point reverse{0, 0, 1};
    const Point parallel{0, 1, 0};
    expect(!t.pinch(side, &slightlyHigh).freshContact, "precise optical ray misses image");
    expect(t.pinch(side, &slightlyHigh, true).freshContact, "bounded head-only target");
    expect(!t.pinch(side, &away, true).freshContact, "head facing away");
    expect(!t.pinch(side, &reverse).freshContact, "backwards ray");
    expect(!t.pinch(side, &parallel).freshContact, "parallel ray");
    expect(!t.pinch({0.24f, 0, -0.43f}, &forward).freshContact, "distant hand even while looking");
    expect(!t.pinch({0, 0, -0.50f}, &forward).freshContact, "hand behind phone");
    expect(!t.pinch({0, 0, -0.19f}, &forward).freshContact, "hand far in front of phone");
    expect(!t.step(side, true, false, &forward).freshContact, "ray without actual tracked right hand");
}

void displayedImageInsideBlackArea() {
    Trial t;
    const Point displayTopLeft{-0.035f, 0.07f, -0.45f};
    const Point displayTopRight{0.035f, 0.07f, -0.45f};
    const Point displayBottomRight{0.035f, -0.07f, -0.45f};
    t.tracker.setPhotoAspect(1.f);
    expect(t.step(displayTopLeft, false).status == PhoneAlignmentStatus::NeedDisplayTopLeft,
           "known image dimensions prompt for the black display area");
    expect(t.corner(displayTopLeft).status == PhoneAlignmentStatus::NeedDisplayTopRight,
           "display area top right");
    expect(t.corner(displayTopRight).status == PhoneAlignmentStatus::NeedDisplayBottomRight,
           "display area bottom right");
    auto frame = t.corner(displayBottomRight);
    expect(frame.calibrated && close(frame.plane.heightM, .07f) && close(frame.plane.widthM, .07f),
           "square image centered within a tall screen");
    expect(!t.pinch({0, .055f, -.45f}).freshContact, "black letterbox does not count as the image");
    t.tracker.setPhotoAspect(4.f / 3.f);
    frame = t.pinch({.035f, .02625f, -.45f});
    expect(frame.freshContact && close(frame.plane.heightM, .0525f) && close(frame.u, 1) &&
           close(frame.v, 0), "next landscape photo shares measured display width");
    t.tracker.setPhotoAspect(.25f);
    frame = t.pinch({.0175f, -.07f, -.45f});
    expect(frame.freshContact && close(frame.plane.widthM, .035f) && close(frame.plane.heightM, .14f) &&
           close(frame.u, 1) && close(frame.v, 1), "portrait fits height with horizontal bars");
    t.tracker.setPhotoAspect(1.f);
    expect(close(t.step(center, false).plane.heightM, .07f), "switching back has no accumulated fit error");
    t.tracker.reset();
    expect(t.step(center, false).status == PhoneAlignmentStatus::NeedDisplayTopLeft, "recenter retains image dimensions");

    Trial manual;
    manual.fixed();
    manual.tracker.setPhotoAspect(.072f / .052f);
    expect(manual.step(center, false).planeValid, "late matching dimensions keep measured single image");
    manual.tracker.setPhotoAspect(0.5f);
    frame = manual.step(center, false);
    expect(!frame.planeValid && frame.status == PhoneAlignmentStatus::NeedDisplayTopLeft,
           "unknown viewport requires a new measurement for a different-sized image");
}

void phoneFlatOnTable() {
    Trial t;
    t.tracker.setPhotoAspect(1.f);
    t.corner({-.035f, -.32f, -.49f});
    t.corner({ .035f, -.32f, -.49f});
    const auto frame = t.corner({.035f, -.32f, -.35f});
    expect(close(frame.plane.up[2], -1) && close(frame.plane.center[2], -.42f),
           "flat table phone retains its actual pitch");
    const Point target{0, -.32f, -.42f};
    expect(t.pinch({.15f, -.30f, -.42f}, &target).freshContact, "oblique ray onto table phone");
    expect(!t.pinch({.15f, -.38f, -.42f}, &target).freshContact, "below the physical table");
}

// A 90-degree rotation about +Y maps local x to -z and local z to +x.
Point attachedWorld(const PhoneHandPose& pose, Point local, bool sideways) {
    const Point rotated = sideways ? Point{local[2], local[1], -local[0]} : local;
    return {pose.position[0] + rotated[0], pose.position[1] + rotated[1],
            pose.position[2] + rotated[2]};
}

void palmRelativeOrFixed() {
    Trial t;
    t.palm.tracked = true;
    t.palm.position[2] = -0.5f;
    const Point localTl{-0.036f, 0.026f, 0.03f};
    const Point localTr{0.036f, 0.026f, 0.03f};
    const Point localBr{0.036f, -0.026f, 0.03f};
    const Point localCenter{0, 0, 0.03f};
    t.corner(attachedWorld(t.palm, localTl, false));
    t.palm.position[0] += 0.13f;
    t.palm.orientation[1] = t.palm.orientation[3] = std::sqrt(0.5f);
    t.corner(attachedWorld(t.palm, localTr, true));
    auto plane = t.corner(attachedWorld(t.palm, localBr, true));
    expect(plane.status == PhoneAlignmentStatus::ReadyHandHeld, "three palm-local corners");
    auto expectedCenter = attachedWorld(t.palm, localCenter, true);
    expect(close(plane.plane.center[0], expectedCenter[0]) && close(plane.plane.right[2], -1) &&
           close(plane.plane.widthM, .072f), "position and orientation both follow the palm");
    t.palm.position[1] += 0.23f;
    expectedCenter = attachedWorld(t.palm, localCenter, true);
    expect(t.pinch(expectedCenter).freshContact, "moved phone");
    expect(!t.pinch(center).freshContact, "stale world position");
    t.palm.tracked = false;
    const auto lost = t.step(expectedCenter, false);
    expect(lost.calibrated && !lost.planeValid && lost.status == PhoneAlignmentStatus::SupportHandLost,
           "never use stale hand plane");
    t.palm.tracked = true;
    expect(!t.step(expectedCenter, true).freshContact, "open right hand after support loss");
    expect(t.pinch(expectedCenter).freshContact, "hand-held reacquisition");
    t.palm.orientation[1] = std::numeric_limits<float>::quiet_NaN();
    expect(!t.step(expectedCenter, true).planeValid, "invalid palm quaternion is tracking loss");

    Trial table;
    table.palm.tracked = true;
    table.palm.position[0] = 1;  // An uninvolved left hand is visible.
    table.fixed();
    table.palm.position[0] = 0;
    table.palm.position[2] = center[2];
    const auto fixed = table.pinch(center);
    expect(fixed.status == PhoneAlignmentStatus::ReadyFixed && fixed.freshContact,
           "later appearance of a nearby hand must not attach a stationary phone");
    table.tracker.reset();
    expect(!table.step(center, false).planeValid, "LOCAL-space reset invalidates table placement");
}

}  // namespace

int main() {
    try {
        cornerOrderAndStability();
        contactAndRecovery();
        aimedSidePickup();
        palmRelativeOrFixed();
        displayedImageInsideBlackArea();
        phoneFlatOnTable();
    } catch (const std::exception& error) {
        std::fprintf(stderr, "phone alignment failed: %s\n", error.what());
        return 1;
    }
    std::puts("phone alignment: display fit, direct/aimed pinch, table/palm poses and recovery passed");
    return 0;
}
