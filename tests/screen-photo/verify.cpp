#include "screen_photo.h"

#include <algorithm>
#include <cassert>
#include <chrono>
#include <cmath>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <limits>
#include <string>
#include <vector>

using namespace portal::screenphoto;
namespace {
constexpr int width=640,height=480;
constexpr float fx=525,fy=525,cx=319.5f,cy=239.5f;
struct Vec {float x,y,z;};
Vec operator+(Vec a,Vec b){return {a.x+b.x,a.y+b.y,a.z+b.z};}
Vec operator-(Vec a,Vec b){return {a.x-b.x,a.y-b.y,a.z-b.z};}
Vec operator*(Vec a,float b){return {a.x*b,a.y*b,a.z*b};}
float dot(Vec a,Vec b){return a.x*b.x+a.y*b.y+a.z*b.z;}
Vec cross(Vec a,Vec b){return {a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x};}
using RGB=std::array<uint8_t,3>;
struct Picture {
    int w=0,h=0;
    std::vector<uint8_t> rgb;
    RGB at(float u,float v) const {
        if (w) {
            size_t i=3*(std::clamp(int(v*h),0,h-1)*w+std::clamp(int(u*w),0,w-1));
            return {rgb[i],rgb[i+1],rgb[i+2]};
        }
        return {uint8_t(125+65*std::sin(15*u+3*v)+38*std::cos(17*v)),
                uint8_t(125+58*std::cos(10*v-2*u)+34*std::sin(41*u*v)),
                uint8_t(128+59*std::sin(16*(u+v))+27*std::cos(23*v*u))};
    }
};
enum class Kind { Photo, GlareHand, Covered, Window, Plain, Black, NoScreen, Wallpaper, Letterbox };
struct Case {
    const char* name;
    float w=.77f,h=.47f,roll=0,yaw=0,offset=0;
    Kind kind=Kind::Photo;
    bool cluttered=false;
};
struct Shot {
    std::vector<uint8_t> rgba;
    FrameView frame;
    std::array<Vec,4> corners;
    Point aim;
};
Point project(Vec p){return {(fx*p.x/p.z+cx)/(width-1),(fy*p.y/p.z+cy)/(height-1)};}
Shot shoot(Case c,const Picture& photo) {
    const float r=c.roll*.0174532925f,t=c.yaw*.0174532925f;
    const Vec u{std::cos(r)*std::cos(t),std::sin(r)*std::cos(t),std::sin(t)},v{-std::sin(r),std::cos(r),0};
    const Vec center{c.offset,0,1.02f},normal=cross(u,v);
    Shot shot;
    shot.corners={center-u*(c.w/2)-v*(c.h/2),center+u*(c.w/2)-v*(c.h/2),
                  center+u*(c.w/2)+v*(c.h/2),center-u*(c.w/2)+v*(c.h/2)};
    shot.aim=project(center);
    const int stride=width*4+13;
    shot.rgba.resize(size_t(stride)*height);
    shot.frame.width=width;shot.frame.height=height;shot.frame.format=PixelFormat::RGBA32;
    shot.frame.camera={fx,fy,cx,cy};
    shot.frame.planes[0]={shot.rgba.data(),shot.rgba.size(),uint32_t(stride),4};
    for(int y=0;y<height;++y)for(int x=0;x<width;++x){
        const Vec ray{(x-cx)/fx,(y-cy)/fy,1};
        const Vec d=ray*(dot(normal,center)/dot(normal,ray))-center;
        const float s=dot(d,u),z=dot(d,v),a=s/c.w+.5f,b=z/c.h+.5f;
        const bool inside=a>=0&&a<=1&&b>=0&&b<=1, bezel=std::abs(s)<c.w/2+.014f&&std::abs(z)<c.h/2+.014f;
        RGB rgb{uint8_t(194+10*std::sin(y/41.f)),uint8_t(32+5*std::cos(x/51.f)),189};
        if(c.cluttered){
            const float plaster=7*std::sin(x/31.f+y/63.f)+3*std::cos(y*.13f);
            rgb={uint8_t(169+plaster),uint8_t(160+plaster),uint8_t(145+plaster)};
            if(y>387 || (x<115 && y>126 && y<331)){
                const float grain=10*std::sin(x*.35f+std::sin(y*.1f))+7*std::sin((x+y)*.032f);
                rgb={uint8_t(112+grain),uint8_t(81+grain),uint8_t(54+grain)};
            }
            if(x>562 && y>82 && y<282) rgb={(uint8_t)(84+(x/12)%2*47),105,109};
        }
        if(c.kind==Kind::Wallpaper) rgb=photo.at(float(x)/width,float(y)/height);
        else if(c.kind==Kind::Black) rgb={0,0,0};
        else if(c.kind!=Kind::NoScreen && bezel){
            rgb={17,20,23};
            if(inside){
                rgb=photo.at(a,b);
                if(c.kind==Kind::Plain)rgb={202,211,221};
                if(c.kind==Kind::Window && (std::abs(a-.5)<.033 || std::abs(b-.5)<.033))rgb={23,25,27};
                if(c.kind==Kind::Letterbox){
                    if(b<.18 || b>.82)rgb={12,13,15};
                    else rgb=photo.at(a,(b-.18f)/.64f);
                }
                if(c.kind==Kind::GlareHand && (a-.68f)*(a-.68f)/.016f+(b-.25f)*(b-.25f)/.035f<1)
                    rgb={247,247,242};
            }
        }
        if(c.kind==Kind::GlareHand && (a-.93f)*(a-.93f)/.012f+(b-.84f)*(b-.84f)/.008f<1)
            rgb={205,149,116};
        if(c.kind==Kind::Covered && a<1.05f && b<1.2f && a+.31f*b>.29f)
            rgb={197,143,114};
        auto* p=shot.rgba.data()+y*stride+4*x;
        p[0]=rgb[0];p[1]=rgb[1];p[2]=rgb[2];p[3]=255;
    }
    return shot;
}
CameraPoint cp(Vec v){return {v.x,v.y,v.z};}
void assertPhoto(const Photo& crop){
    assert(crop.width>=40 && crop.height>=40 && crop.rgba.size()==size_t(crop.width)*crop.height*4);
    size_t background=0;
    for(size_t i=0;i<crop.rgba.size();i+=4){
        background+=crop.rgba[i]>=183 && crop.rgba[i]<=205 && crop.rgba[i+1]>=26 &&
                crop.rgba[i+1]<=39 && crop.rgba[i+2]==189;
        assert(crop.rgba[i+3]==255);
    }
    assert(background==0);
}
void accepted(Case c,const Picture& p){
    auto s=shoot(c,p);
    const auto start=std::chrono::steady_clock::now();
    const auto found=detectScreen(s.frame,s.aim);
    const double ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
    std::cout<<c.name<<" detected="<<bool(found)<<" ms="<<ms;
    if(!found){std::cout<<std::endl;assert(found);}
    float error=10000,expectedAspect=0;
    for(int bars=0;bars<=(c.kind==Kind::Letterbox);++bars)for(int k=0;k<4;++k){
        float current=0;
        for(int i=0;i<4;++i){
            const int j=(i+k)%4;
            const Vec vertical=s.corners[3]-s.corners[0];
            const Point want=project(s.corners[j]+vertical*(bars*(j<2?.18f:-.18f))),got=found->corners[i];
            current+=std::hypot((want.x-got.x)*(width-1),(want.y-got.y)*(height-1))*.25f;
        }
        if(current<error){
            error=current;expectedAspect=c.w/(c.h*(bars?.64f:1.f));
            if(k%2)expectedAspect=1/expectedAspect;
        }
    }
    Photo result;
    assert(cropScreen(s.frame,*found,600,result));
    std::cout<<" mean_corner_px="<<error<<" confidence="<<found->confidence<<" size="<<result.width<<"x"<<result.height<<std::endl;
    assert(error<14.5f && std::abs(found->aspect/expectedAspect-1)<.18);
    assertPhoto(result);
    if(c.kind==Kind::Letterbox)assert(float(result.width)/result.height>1.32f*c.w/c.h);
    auto measured=calibratedScreen(s.frame,s.aim,cp(s.corners[0]),cp(s.corners[1]),cp(s.corners[2]));
    assert(measured && measured->calibrated && std::abs(measured->aspect-c.w/c.h)<.0001);
    assert(cropScreen(s.frame,*measured,600,result));assertPhoto(result);
    if(c.kind==Kind::Photo && !p.w){
        double err=0;
        for(int y=2;y<9;++y)for(int x=2;x<9;++x){
            const float a=x*.1f,b=y*.1f;
            const int j=4*(int(b*result.height)*result.width+int(a*result.width));
            const auto expected=p.at(a,b);
            for(int i=0;i<3;++i)err+=std::abs(int(expected[i])-int(result.rgba[j+i]));
        }
        assert(err/(49*3)<8.0);
    }
}
void rejected(Case c,const Picture& p,Point aim={.5f,.5f}){
    auto s=shoot(c,p);auto found=detectScreen(s.frame,aim);
    if(found){std::cerr<<"unexpected corners";for(auto point:found->corners)std::cerr<<' '<<point.x<<','<<point.y;std::cerr<<'\n';}
    std::cout<<c.name<<" rejected="<<!found<<std::endl;assert(!found);
}
void formats(const Picture& picture) {
    auto s=shoot({"formats"},picture);
    const auto selection=calibratedScreen(s.frame,s.aim,cp(s.corners[0]),cp(s.corners[1]),cp(s.corners[2]));
    Photo reference,result;
    assert(selection && cropScreen(s.frame,*selection,320,reference));
    const int ys=width+7,cs=width+9,rs=width*4+17;
    std::vector<uint8_t> gray(ys*height),yuvY(ys*height),uv(cs*((height+1)/2)),packed(rs*height);
    FrameView f=s.frame;
    for(int y=0;y<height;++y)for(int x=0;x<width;++x){
        const auto* p=s.rgba.data()+s.frame.planes[0].rowStride*y+4*x;
        gray[y*ys+x]=uint8_t((77*p[0]+150*p[1]+29*p[2]+128)>>8);
        yuvY[y*ys+x]=uint8_t(16+((66*p[0]+129*p[1]+25*p[2]+128)>>8));
        if(!(x%2) && !(y%2)){
            uv[(y/2)*cs+x]=uint8_t(128+((-38*p[0]-74*p[1]+112*p[2]+128)>>8));
            uv[(y/2)*cs+x+1]=uint8_t(128+((112*p[0]-94*p[1]-18*p[2]+128)>>8));
        }
        for(int c=0;c<3;++c)packed[y*rs+4*x+c]=p[2-c];
    }
    f.format=PixelFormat::Gray8;f.planes[0]={gray.data(),gray.size(),uint32_t(ys),1};
    assert(detectScreen(f,s.aim));
    result=reference;
    assert(!cropScreen(f,*selection,320,result) && result.rgba.empty() && result.width==0);
    f.format=PixelFormat::BGRA32;f.planes[0]={packed.data(),packed.size(),uint32_t(rs),4};
    assert(cropScreen(f,*selection,320,result) && result.rgba==reference.rgba);
    for(int y=0;y<height;++y)for(int x=0;x<width;++x)std::swap(packed[y*rs+4*x],packed[y*rs+4*x+2]);
    f.format=PixelFormat::RGB24;
    assert(cropScreen(f,*selection,320,result) && result.rgba==reference.rgba);
    for(int y=0;y<height/2;++y)for(int x=0;x<rs;++x)std::swap(packed[y*rs+x],packed[(height-1-y)*rs+x]);
    f.rowsBottomUp=true;
    assert(detectScreen(f,s.aim) && cropScreen(f,*selection,320,result) && result.rgba==reference.rgba);
    f.rowsBottomUp=false;
    f.format=PixelFormat::YUV420;f.planes[0]={yuvY.data(),yuvY.size(),uint32_t(ys),1};
    for(int pass=0;pass<2;++pass){
        if(pass)for(int y=0;y<(height+1)/2;++y)for(int x=0;x<width;x+=2)std::swap(uv[y*cs+x],uv[y*cs+x+1]);
        f.planes[1]={uv.data()+pass,uv.size()-pass,uint32_t(cs),2};
        f.planes[2]={uv.data()+1-pass,uv.size()-1+pass,uint32_t(cs),2};
        assert(detectScreen(f,s.aim) && cropScreen(f,*selection,320,result));
        assert(result.width==reference.width && result.height==reference.height);
        double error=0;
        for(size_t i=0;i<reference.rgba.size();++i)if(i%4!=3)error+=std::abs(int(reference.rgba[i])-int(result.rgba[i]));
        assert(error/(result.width*result.height*3)<3);
    }
    f.planes[1].size=9;assert(!cropScreen(f,*selection,320,result) && result.rgba.empty());
    assert(!detectScreen(f,s.aim));
    auto unsafe=*selection;unsafe.corners={Point{0,0},Point{1,0},Point{1,1},Point{0,1}};
    assert(!cropScreen(s.frame,unsafe,320,result) && result.rgba.empty());
    assert(!calibratedScreen(s.frame,s.aim,cp(s.corners[0]),cp(s.corners[0]),cp(s.corners[2])));
    assert(!detectScreen(s.frame,{std::numeric_limits<float>::quiet_NaN(),.5f}));
    std::cout<<"packed RGB/BGRA, NV12/NV21, gray-only, truncated planes and unsafe crops passed\n";
}
void twoScreens(const Picture& picture) {
    auto left=shoot({"left",.34f,.46f,-5,10,-.27f},picture);
    auto right=shoot({"right",.34f,.43f,8,-8,.26f},picture);
    for(int y=0;y<height;++y)for(int x=width/2;x<width;++x){
        const auto i=y*left.frame.planes[0].rowStride+4*x;
        std::copy_n(right.rgba.data()+i,4,left.rgba.data()+i);
    }
    for(Point aim:{left.aim,right.aim}){
        const auto candidate=detectScreen(left.frame,aim);
        assert(candidate);
        for(const auto& p:candidate->corners)assert((p.x<.5f)==(aim.x<.5f));
    }
    assert(!detectScreen(left.frame,{.5f,.5f}));
    std::cout<<"two targeted screens and the gap between them passed\n";
}
void benchmark(const Picture& picture){
    const auto shot=shoot({"benchmark",.77f,.47f,8,20,0,Kind::Photo,true},picture);
    using Clock=std::chrono::steady_clock;
    std::vector<double> detection,crop;
    for(int i=0;i<16;++i){
        const auto start=Clock::now();
        const auto selected=detectScreen(shot.frame,shot.aim);
        const auto selectedAt=Clock::now();
        Photo output;assert(selected && cropScreen(shot.frame,*selected,1024,output));
        const auto end=Clock::now();
        if(i>2){
            detection.push_back(std::chrono::duration<double,std::milli>(selectedAt-start).count());
            crop.push_back(std::chrono::duration<double,std::milli>(end-selectedAt).count());
        }
    }
    std::sort(detection.begin(),detection.end());std::sort(crop.begin(),crop.end());
    std::cout<<"640x480 host medians from 13 runs: detect_ms="<<detection[6]<<" crop_ms="<<crop[6]<<'\n';
}
}
int main(int argc,char** argv){
    Picture synthetic;
    accepted({"landscape"},synthetic);
    accepted({"portrait",.37f,.67f,19,23},synthetic);
    accepted({"rotated-72-degrees",.65f,.41f,72,14},synthetic);
    accepted({"perspective",.81f,.48f,-17,34},synthetic);
    accepted({"glare-hand",.77f,.47f,8,20,0,Kind::GlareHand},synthetic);
    accepted({"letterbox",.74f,.48f,-10,13,0,Kind::Letterbox},synthetic);
    accepted({"screen-in-furnished-room",.77f,.47f,8,20,0,Kind::Photo,true},synthetic);
    rejected({"wall",.7f,.5f,0,0,0,Kind::NoScreen},synthetic);
    rejected({"furnished-room-without-screen",.7f,.5f,0,0,0,Kind::NoScreen,true},synthetic);
    rejected({"black",.7f,.5f,0,0,0,Kind::Black},synthetic);
    rejected({"empty-window",.7f,.5f,0,0,0,Kind::Plain},synthetic);
    rejected({"heavily-occluded",.72f,.46f,0,0,0,Kind::Covered},synthetic);
    rejected({"mullioned-window",.7f,.5f,-5,9,0,Kind::Window},synthetic);
    rejected({"borderless-room",.7f,.5f,0,0,0,Kind::Wallpaper},synthetic);
    rejected({"off-target"},synthetic,{.065f,.50f});
    rejected({"partially-outside",.70f,.42f,0,0,.45f},synthetic,{.85f,.50f});
    formats(synthetic);
    twoScreens(synthetic);
    benchmark(synthetic);
    for(int f=1;f<argc;++f){
        std::ifstream in(argv[f],std::ios::binary);std::string magic;int max=0;
        Picture p;in>>magic>>p.w>>p.h>>max;in.get();
        assert(magic=="P6"&&p.w>0&&p.h>0&&max==255);p.rgb.resize(3*p.w*p.h);
        in.read(reinterpret_cast<char*>(p.rgb.data()),p.rgb.size());assert(in);
        const auto name=std::filesystem::path(argv[f]).stem().string();
        accepted({name.c_str(),.78f,.50f,12,24},p);
        const auto noScreen=name+"-unframed";
        rejected({noScreen.c_str(),.7f,.5f,0,0,0,Kind::Wallpaper},p);
    }
}
