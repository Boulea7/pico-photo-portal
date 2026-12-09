#include "optical_pickup.h"

#include <cassert>
#include <cmath>
#include <cstdio>

using namespace portal;
using namespace portal::xr;

namespace {
constexpr XrTime ms=1000000;
int previewPixels=0;
struct Shot {
    static constexpr int w=640, h=480;
    static constexpr float fx=525, cx=319.5f, cy=239.5f;
    screenphoto::FrameView view{};
    std::vector<uint8_t> pixels;
    SceneInput hand{};

    Shot() : pixels(w*h*4) {
        view.width=w; view.height=h; view.format=screenphoto::PixelFormat::RGBA32;
        view.camera={fx,fx,cx,cy}; view.planes[0]={pixels.data(),pixels.size(),w*4,4};
        const float angle=.34f, cosine=std::cos(angle), sine=std::sin(angle);
        for (int y=0; y<h; ++y) for (int x=0; x<w; ++x) {
            const float rx=(x-cx)/fx, ry=(cy-y)/fx;
            const float depth=.5f*cosine/(cosine+rx*sine);
            const float horizontal=rx*depth*cosine+(.5f-depth)*sine, vertical=ry*depth;
            const float u=horizontal/.28f+.5f, v=.5f-vertical/.18f;
            auto* p=&pixels[(y*w+x)*4];
            p[0]=194; p[1]=32; p[2]=189; p[3]=255;
            if (std::abs(horizontal)<.15f && std::abs(vertical)<.1f) { p[0]=17; p[1]=20; p[2]=23; }
            if (u>=0 && u<=1 && v>=0 && v<=1) {
                p[0]=uint8_t(125+65*std::sin(15*u+3*v)+38*std::cos(17*v));
                p[1]=uint8_t(125+58*std::cos(10*v-2*u)+34*std::sin(41*u*v));
                p[2]=uint8_t(128+59*std::sin(16*(u+v))+27*std::cos(23*v*u));
            }
        }
        hand.hasGrabPoint=hand.handTracked=true;
        hand.grabPoint[0]=.141f*cosine;
        hand.grabPoint[2]=-.5f+.141f*sine;
    }
};
}

namespace portal {
void submitOpticalPreview(int width, int height, std::vector<uint8_t> rgba) {
    assert(rgba.size()==size_t(width*height*4));
    previewPixels=width*height;
}
}

void verifyOpticalPickup() {
    OpticalPickup pickup;
    using Action=OpticalPickup::Action;
    Shot shot;
    SceneInput status{};
    XrTime t=2000000000;
    pickup.begin(41);
    pickup.describe(status);
    assert(status.opticalCaptureStage==OpticalCaptureStage::Aiming && !pickup.acquiring() && !previewPixels);
    shot.hand.selectDown=true;
    assert(pickup.input(t,shot.hand,0)==Action::None);
    shot.hand.selectDown=false;
    assert(pickup.input(t+=10*ms,shot.hand,0)==Action::None);
    shot.hand.selectDown=true;
    assert(pickup.input(t+=10*ms,shot.hand,0)==Action::OpenCamera);
    assert(!pickup.offer(shot.view,t,identityPose,identityPose));
    assert(!pickup.offer(shot.view,t,identityPose,identityPose) && !previewPixels);
    pickup.input(t+=100*ms,shot.hand,0);
    assert(pickup.offer(shot.view,t,identityPose,identityPose));
    pickup.describe(status);
    assert(!pickup.acquiring() && status.opticalCaptureStage==OpticalCaptureStage::Frozen);
    assert(previewPixels>1000 && previewPixels<Shot::w*Shot::h/2);
    assert(std::abs(status.opticalCapturePlane.center[2]+.5f)<.025f);
    assert(std::abs(status.opticalCapturePlane.right[2]-std::sin(.34f))<.14f);
    assert(status.opticalCapturePlane.widthM>.22f && status.opticalCapturePlane.widthM<.30f);
    assert(status.opticalCapturePlane.heightM>.14f && status.opticalCapturePlane.heightM<.20f);
    assert(pickup.input(t+=400*ms,shot.hand,0)==Action::None);
    shot.hand.selectDown=false;
    assert(pickup.input(t+=10*ms,shot.hand,0)==Action::None);
    shot.hand.selectDown=true;
    assert(pickup.input(t+=10*ms,shot.hand,0)==Action::SaveCrop);
    pickup.saved();
    pickup.describe(status);
    assert(pickup.crop().rgba.empty() && status.opticalCaptureStage==OpticalCaptureStage::Submitting);
    assert(pickup.input(t+=10*ms,shot.hand,43)==Action::None);
    pickup.describe(status);
    assert(status.opticalCaptureStage==OpticalCaptureStage::Ready && status.opticalSceneId==43 && !previewPixels);
    pickup.interrupt(true);
    pickup.describe(status);
    assert(status.opticalCapturePlane.widthM==0);

    // A pinch hovering over the middle of the image cannot determine the screen's depth.
    pickup.begin(46);
    shot.hand.grabPoint[0]=0;
    shot.hand.grabPoint[2]=-.30f;
    shot.hand.selectDown=false;
    pickup.input(t+=10*ms,shot.hand,0);
    shot.hand.selectDown=true;
    assert(pickup.input(t+=10*ms,shot.hand,0)==Action::OpenCamera);
    assert(!pickup.offer(shot.view,t,identityPose,identityPose));
    pickup.input(t+=100*ms,shot.hand,0);
    assert(!pickup.offer(shot.view,t,identityPose,identityPose) && !previewPixels);
    pickup.interrupt();

    shot.hand.selectDown=false;
    pickup.input(t+=10*ms,shot.hand,0);
    shot.hand.selectDown=true;
    assert(pickup.input(t+=10*ms,shot.hand,0)==Action::OpenCamera);
    std::fill(shot.pixels.begin(),shot.pixels.end(),0);
    assert(!pickup.offer(shot.view,t,identityPose,identityPose));
    pickup.input(t+=1500*ms,shot.hand,0);
    assert(!pickup.acquiring() && !previewPixels && pickup.crop().rgba.empty());
    shot.hand.selectDown=false;
    pickup.input(t+=10*ms,shot.hand,0);
    shot.hand.selectDown=true;
    assert(pickup.input(t+=10*ms,shot.hand,0)==Action::OpenCamera);
    pickup.interrupt();
    assert(!pickup.acquiring() && !pickup.offer(shot.view,t,identityPose,identityPose));
    pickup.begin(0);
    pickup.describe(status);
    assert(status.opticalCaptureStage==OpticalCaptureStage::Off && !previewPixels);
    std::puts("Optical pickup: explicit pinch, stable tilted crop, measured pose, separate confirmation, local handoff, rejection and interruption passed.");
}
