#include "scene_cloud.h"

#include <cassert>
#include <cmath>
#include <cstdio>

using namespace portal;
using namespace portal::scene;

namespace {
void append(std::vector<uint8_t>& bytes, Vec3 p, const std::array<uint8_t,4>& rotation) {
    const float entry[]={p.x,p.y,p.z,2,1,.5f};
    const uint8_t color[]={35,142,251,160};
    const size_t n=bytes.size();
    bytes.resize(n+32);
    std::memcpy(bytes.data()+n,entry,sizeof(entry));
    std::memcpy(bytes.data()+n+24,color,4);
    std::memcpy(bytes.data()+n+28,rotation.data(),4);
}
bool near(float a,float b) { return std::abs(a-b)<.015f; }

void checkMaskedOrder() {
    std::vector<uint8_t> bytes;
    const std::array<uint8_t,4> rotation{255,128,128,128};
    for (auto center : {Vec3{0,0,2}, Vec3{100,0,9}, Vec3{.2f,0,4}, Vec3{-100,0,7},
                        Vec3{.1f,.2f,2}, Vec3{-.3f,-.2f,3}})
        append(bytes,center,rotation);
    const CameraIntrinsics camera{100,100,100,100,50,50};
    auto cloud=decodeCloud(bytes,camera);
    assert(cloud && cloud->gaussians.size()==6 && cloud->pivot.z==4);
    assert((cloud->firstOrder==std::vector<uint32_t>{2,5,0,4}));
    for (auto direction : {Vec3{0,0,-1}, Vec3{0,0,1}, Vec3{1,0,0}, Vec3{0,-1,0},
                           Vec3{.14f,.8f,-.47f}}) {
        std::vector<uint32_t> expected{0,2,4,5};
        auto depth=[&](uint32_t i) { return dot(vec(cloud->gaussians[i].data()),direction); };
        std::stable_sort(expected.begin(),expected.end(),[&](uint32_t a,uint32_t b) { return depth(a)<depth(b); });
        assert(depthOrder(*cloud,direction)==expected);
    }
    bytes.clear();
    append(bytes,{50,0,2},rotation);
    cloud=decodeCloud(bytes,camera);
    assert(cloud && cloud->gaussians.size()==1);
    assert(cloud->firstOrder.empty() && depthOrder(*cloud,{1,0,0}).empty());

    bytes.clear();
    append(bytes,{0.f,-0.f,1},rotation);
    append(bytes,{-0.f,-0.f,1},rotation);
    cloud=decodeCloud(bytes,camera);
    assert((depthOrder(*cloud,{1,1,-0.f})==std::vector<uint32_t>{0,1}));

    bytes.clear();
    for (float z : {1e-35f,2e-35f,1.f,1e4f,1e5f}) append(bytes,{0,0,z},rotation);
    cloud=decodeCloud(bytes,camera);
    assert(cloud && cloud->firstOrder.size()==5);
    for (const auto& g : cloud->gaussians) {
        const double rank=std::clamp(std::log(double(g[2])/1e-35f)/std::log(1e4/1e-35f),0.,1.);
        assert(uint32_t(g[11])/1024==uint32_t(std::lround(rank*1023)));
    }
}
}

int main() {
    std::vector<uint8_t> bytes;
    append(bytes,{.8f,0,2},{255,128,128,128});
    append(bytes,{-1,0,5},{219,128,128,219});  // 90 degrees around camera Z.
    append(bytes,{1.3f,0,2},{246,128,128,177});   // 45 degrees around camera Z.
    append(bytes,{0,0,-1},{128,128,128,128});
    auto cloud=decodeCloud(bytes,{640,480,320,320,300,200});
    assert(cloud && cloud->gaussians.size()==3);
    const auto& identity=cloud->gaussians[0];
    assert(near(identity[4],4) && near(identity[8],1) && near(identity[10],.25f));
    const auto& quarter=cloud->gaussians[1];
    assert(near(quarter[4],1) && near(quarter[8],4) && near(quarter[5],0));
    const auto& diagonal=cloud->gaussians[2];
    assert(near(diagonal[4],2.5f) && near(diagonal[8],2.5f) && near(diagonal[5],1.5f));
    assert(identity[3]==35*256+142 && identity[7]==251*256+160);
    assert(near(cloud->widthAtPivot,4) && near(cloud->pivot.x,.125f) && near(cloud->pivot.y,.25f));
    assert((cloud->firstOrder==std::vector<uint32_t>{1,0,2}));
    assert((depthOrder(*cloud,{-1,0,0})==std::vector<uint32_t>{2,0,1}));
    assert((depthOrder(*cloud,{1,0,0})==std::vector<uint32_t>{1,0,2}));
    bytes.pop_back();
    assert(!decodeCloud(bytes,{}));
    checkMaskedOrder();

    // Looking toward -X from (2,3,4) makes world +Z screen-left.
    const Mat4 view=axes({0,0,1},{0,1,0},{-1,0,0},{4,-3,-2});
    assert(length(eyePosition(view.data())-Vec3{2,3,4})<1e-6f);
    assert(length(cameraForward(view.data())-Vec3{-1,0,0})<1e-6f);
    std::puts("Gaussian record, covariance, masked and stable far-to-near order, and eye matrices passed.");
}
