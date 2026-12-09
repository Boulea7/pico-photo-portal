#include "optical_pickup.h"

#include <algorithm>

namespace portal::xr {
namespace {
using namespace screenphoto;
constexpr XrTime millisecond = 1000000;
constexpr const char* aimGuide = "屏幕取景 · 看向屏幕照片，指尖贴近边缘并捏住";
constexpr const char* retryGuide = "屏幕取景 · 让四角完整可见，指尖靠近照片边缘再捏住";

float dot(XrVector3f a, XrVector3f b) { return a.x*b.x + a.y*b.y + a.z*b.z; }
float length(XrVector3f v) { return std::sqrt(dot(v,v)); }
XrVector3f subtract(XrVector3f a, XrVector3f b) { return add(a, scale(b,-1)); }
float distance(Point a, Point b) { return std::hypot(a.x-b.x,a.y-b.y); }

Point project(const FrameView& f, XrVector3f p) {
    return {(f.camera.cx + f.camera.fx*p.x/-p.z)/(f.width-1),
            (f.camera.cy - f.camera.fy*p.y/-p.z)/(f.height-1)};
}
XrVector3f ray(const FrameView& f, Point p) {
    return {(p.x*(f.width-1)-f.camera.cx)/f.camera.fx,
            (f.camera.cy-p.y*(f.height-1))/f.camera.fy, -1};
}
bool nearScreen(const Quad& q, Point point) {
    // The fingertip may touch the bezel just outside the detected photo.
    const float border = .20f * std::min(distance(q[0],q[1]),distance(q[0],q[3]));
    float nearest = 1.f;
    for (size_t i=0; i<q.size(); ++i) {
        const Point a=q[i], b=q[(i+1)%q.size()];
        const float side=distance(a,b);
        if (side<=0) return false;
        const float signedDistance=((b.x-a.x)*(point.y-a.y)-(b.y-a.y)*(point.x-a.x))/side;
        if (signedDistance < -border) return false;
        nearest=std::min(nearest,std::abs(signedDistance));
    }
    return nearest <= border;
}

// Four calibrated image rays determine a rectangular screen up to scale.
// The tracked fingertip at its edge sets the metric scale, including for a tilted phone.
bool locateScreen(const FrameView& frame, const Quad& corners, const XrPosef& camera,
                  XrVector3f cameraContact, PhonePlane& output) {
    const XrVector3f r0=ray(frame,corners[0]), r1=ray(frame,corners[1]),
                     r2=scale(ray(frame,corners[2]),-1), r3=ray(frame,corners[3]);
    const float det=dot(r1,cross(r2,r3));
    if (std::abs(det)<1e-6f) return false;
    const float k1=dot(r0,cross(r2,r3))/det, k3=dot(r1,cross(r2,r0))/det;
    const float k2=k1+k3-1.f;
    if (!(k1>.25f && k1<4.f && k2>.25f && k2<4.f && k3>.25f && k3<4.f)) return false;
    const XrVector3f right=subtract(scale(r1,k1),r0), down=subtract(scale(r3,k3),r0);
    const float w=length(right), h=length(down);
    if (!(w>0 && h>0) || std::abs(dot(right,down))>.40f*w*h) return false;
    const XrVector3f normal=cross(right,down);
    const float denominator=dot(normal,r0);
    if (std::abs(denominator)<1e-6f) return false;
    const float metric=dot(normal,cameraContact)/denominator;
    if (!(metric>.08f && metric<2.f && w*metric>.018f && h*metric>.018f &&
          w*metric<2.f && h*metric<2.f)) return false;
    const XrVector3f center=scale(add(r0,scale(add(right,down),.5f)),metric);
    const XrVector3f horizontal=scale(right,1.f/w);
    const XrVector3f vertical=subtract(down,scale(horizontal,dot(down,horizontal)));
    copyVector(add(camera.position,rotate(camera.orientation,center)),output.center);
    copyVector(rotate(camera.orientation,horizontal),output.right);
    copyVector(rotate(camera.orientation,scale(vertical,-1.f/length(vertical))),output.up);
    output.widthM=w*metric; output.heightM=h*metric;
    return true;
}
}  // namespace

void OpticalPickup::begin(int64_t attempt) {
    if (attempt_ == attempt) return;
    *this = OpticalPickup{};
    attempt_ = attempt;
    submitOpticalPreview(0,0,{});
    if (attempt) retry(aimGuide);
}

void OpticalPickup::retry(const char* guide) {
    stage_ = OpticalCaptureStage::Aiming;
    guide_ = guide;
    acquiring_ = armed_ = false;
    requestedAt_ = firstFrame_ = lastFrame_ = candidateTime_ = frozenSince_ = 0;
    contacts_.clear();
    plane_ = {};
    crop_ = {};
    submitOpticalPreview(0,0,{});
}

void OpticalPickup::interrupt(bool lostOrigin) {
    armed_ = false;
    contacts_.clear();
    if (acquiring_ || stage_ == OpticalCaptureStage::Frozen) retry(aimGuide);
    if (lostOrigin) plane_ = {};
}

bool OpticalPickup::contactAt(XrTime time, XrVector3f& point) const {
    XrTime closest=100*millisecond;
    bool found=false;
    for (const Contact& contact : contacts_) {
        const XrTime delta=std::abs(contact.time-time);
        if (delta<closest) { closest=delta; point=contact.point; found=true; }
    }
    return found;
}

OpticalPickup::Action OpticalPickup::input(XrTime time, const SceneInput& hand, int64_t readyPhoto) {
    if (!attempt_) return Action::None;
    if (readyPhoto>0 && photo_!=readyPhoto) {
        photo_ = readyPhoto;
        stage_ = OpticalCaptureStage::Ready;
        submitOpticalPreview(0,0,{});
        armed_ = false;
    }
    const bool handValid=hand.handTracked && hand.hasGrabPoint;
    const bool pressed=handValid && hand.selectDown && armed_;
    if (!handValid || hand.selectDown) armed_ = false;
    else armed_ = true;
    if (acquiring_) {
        if (firstFrame_ && time-firstFrame_ > 1400*millisecond) {
            retry(retryGuide);
        } else if (handValid && hand.selectDown) {
            contacts_.push_back({time,{hand.grabPoint[0],hand.grabPoint[1],hand.grabPoint[2]}});
            while (!contacts_.empty() && time-contacts_.front().time > 350*millisecond) contacts_.pop_front();
        } else retry("屏幕取景 · 请保持捏合，直到出现待确认的裁片");
        return Action::None;
    }
    if (stage_==OpticalCaptureStage::Frozen && time-frozenSince_>30000*millisecond) {
        retry("屏幕取景 · 待确认照片已清除，可重新捏住取景");
        return Action::None;
    }
    if (!pressed) return Action::None;
    if (stage_==OpticalCaptureStage::Aiming) {
        acquiring_ = true;
        requestedAt_ = time;
        contacts_.push_back({time,{hand.grabPoint[0],hand.grabPoint[1],hand.grabPoint[2]}});
        guide_ = "屏幕取景 · 保持捏合，正在识别屏幕四角";
        return Action::OpenCamera;
    }
    if (stage_==OpticalCaptureStage::Frozen && time-frozenSince_>250*millisecond) return Action::SaveCrop;
    return Action::None;
}

bool OpticalPickup::offer(const FrameView& frame, XrTime exposure, const XrPosef& camera, const XrPosef& head) {
    if (!acquiring_ || !exposure || exposure < requestedAt_-100*millisecond ||
        (lastFrame_ && exposure-lastFrame_<35*millisecond)) return false;
    lastFrame_=exposure;
    if (!firstFrame_) firstFrame_=exposure;
    XrVector3f contact{};
    if (!contactAt(exposure,contact) || frame.width<2 || frame.height<2 ||
        !(frame.camera.fx>0 && frame.camera.fy>0)) return false;
    const XrPosef cameraFromWorld=inverse(camera);
    const XrVector3f touch=rotate(cameraFromWorld.orientation,subtract(contact,camera.position));
    const XrPosef headInCamera=compose(cameraFromWorld,head);
    const XrVector3f direction=rotate(headInCamera.orientation,{0,0,-1});
    if (!(touch.z<-.08f && touch.z>-2.f && direction.z<-.1f)) return false;
    const float along=(touch.z-headInCamera.position.z)/direction.z;
    if (along<=0) return false;
    const Point aim=project(frame,add(headInCamera.position,scale(direction,along)));
    const auto selection=detectScreen(frame,aim);
    if (!selection || !nearScreen(selection->corners,project(frame,touch))) { candidateTime_=0; return false; }
    float motion=0;
    for (size_t i=0; i<candidate_.size(); ++i)
        motion=std::max(motion,distance(candidate_[i],selection->corners[i]));
    const float tolerance=.10f*std::min(distance(selection->corners[0],selection->corners[1]),
                                       distance(selection->corners[0],selection->corners[3]));
    const bool stable=candidateTime_ && exposure-candidateTime_<=350*millisecond && motion<=tolerance;
    candidateTime_=exposure;
    candidate_=selection->corners;
    if (!stable || !cropScreen(frame,*selection,1024,crop_)) return false;
    PhonePlane located{};
    if (!locateScreen(frame,crop_.sourceCorners,camera,touch,located)) { crop_={}; return false; }
    plane_=located;
    acquiring_=false;
    stage_=OpticalCaptureStage::Frozen;
    guide_="确认画面 · 松开后再捏合保留这张照片 · 系统返回取消";
    frozenSince_=exposure;
    submitOpticalPreview(crop_.width,crop_.height,crop_.rgba);
    return true;
}

void OpticalPickup::saved() {
    stage_=OpticalCaptureStage::Submitting;
    guide_="正在生成 · 已确认裁片，正在头显本地处理";
    crop_={};
    contacts_.clear();
}

void OpticalPickup::describe(SceneInput& out) const {
    out.opticalCaptureStage=stage_;
    out.opticalCaptureGuide=stage_==OpticalCaptureStage::Ready ?
        (plane_.widthM>0 ? "屏幕照片 · 松开后捏起照片，松手放进房间" : "屏幕照片 · 空间定位已变化，请返回后重新拾取") : guide_;
    out.opticalCapturePlane=plane_;
    out.opticalSceneId=photo_;
}

}  // namespace portal::xr
