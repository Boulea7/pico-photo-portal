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
}

int main() {
    std::vector<uint8_t> bytes;
    append(bytes,{2,0,2},{255,128,128,128});
    append(bytes,{-1,0,5},{219,128,128,219});  // 90 degrees around camera Z.
    append(bytes,{3,0,2},{246,128,128,177});   // 45 degrees around camera Z.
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

    // Looking toward -X from (2,3,4) makes world +Z screen-left.
    const Mat4 view=axes({0,0,1},{0,1,0},{-1,0,0},{4,-3,-2});
    assert(length(eyePosition(view.data())-Vec3{2,3,4})<1e-6f);
    assert(length(cameraForward(view.data())-Vec3{-1,0,0})<1e-6f);
    std::puts("Gaussian record, quaternion covariance, stable far-to-near order and eye matrices passed.");
}
