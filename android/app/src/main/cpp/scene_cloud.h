#pragma once

#include "scene_math.h"
#include "scene_renderer.h"

#include <array>
#include <condition_variable>
#include <cstring>
#include <memory>
#include <mutex>
#include <numeric>
#include <thread>
#include <vector>

namespace portal::scene {

// Three RGBA32F texels. RG and BA each pack two original sRGB/alpha bytes
// into an exactly representable integer. The six covariance entries are symmetric.
using PackedGaussian = std::array<float, 12>;
struct Cloud {
    std::vector<PackedGaussian> gaussians;
    std::vector<uint32_t> firstOrder;
    Vec3 pivot;
    float widthAtPivot = 1;
};

inline float readFloat(const uint8_t* p) {
    float v;
    std::memcpy(&v, p, sizeof(v));
    return v;
}

inline std::array<float, 6> covariance(Vec3 scale, const uint8_t* rotation) {
    float w = rotation[0] - 128.f, x = rotation[1] - 128.f;
    float y = rotation[2] - 128.f, z = rotation[3] - 128.f;
    const float norm = std::sqrt(w*w + x*x + y*y + z*z);
    if (norm < 1e-6f) return {scale.x*scale.x,0,0,scale.y*scale.y,0,scale.z*scale.z};
    w /= norm; x /= norm; y /= norm; z /= norm;
    const Vec3 r0{(1-2*(y*y+z*z))*scale.x, 2*(x*y-z*w)*scale.y, 2*(x*z+y*w)*scale.z};
    const Vec3 r1{2*(x*y+z*w)*scale.x, (1-2*(x*x+z*z))*scale.y, 2*(y*z-x*w)*scale.z};
    const Vec3 r2{2*(x*z-y*w)*scale.x, 2*(y*z+x*w)*scale.y, (1-2*(x*x+y*y))*scale.z};
    return {dot(r0,r0),dot(r0,r1),dot(r0,r2),dot(r1,r1),dot(r1,r2),dot(r2,r2)};
}

inline std::vector<uint32_t> depthOrder(const Cloud& cloud, Vec3 eyeZ) {
    const size_t n = cloud.gaussians.size();
    std::vector<uint32_t> order(n), scratch(n), keys(n);
    std::iota(order.begin(), order.end(), 0u);
    for (size_t i = 0; i < n; ++i) {
        const float depth = dot(vec(cloud.gaussians[i].data()), eyeZ);
        uint32_t bits;
        std::memcpy(&bits, &depth, sizeof(bits));
        // Monotonic integer keys preserve the sign and order of finite floats.
        keys[i] = bits ^ (bits & 0x80000000u ? 0xffffffffu : 0x80000000u);
    }
    for (unsigned shift = 0; shift < 32; shift += 8) {
        std::array<uint32_t, 256> ends{};
        for (const uint32_t i : order) ++ends[(keys[i] >> shift) & 255];
        uint32_t start = 0;
        for (auto& count : ends) {
            const uint32_t end = start + count;
            count = start;
            start = end;
        }
        for (const uint32_t i : order) scratch[ends[(keys[i] >> shift) & 255]++] = i;
        order.swap(scratch);
    }
    return order;
}

inline float sceneEdge(float u, float v, float depthRank) {
    const float x=std::abs(2*u-1), y=std::abs(2*v-1);
    if (!std::isfinite(x) || !std::isfinite(y) || std::max(x,y)>1.2f) return 0;
    if (std::max(x,y)<.51f) return 1;
    const float xx=x*x, yy=y*y;
    const float border=.5f*(1-std::sqrt(std::sqrt(xx*xx+yy*yy)));
    const float waves=.52f*std::sin(13.1f*u+6.8f*v+1.6f*std::sin(5.1f*v-2.1f*u))
                      +.28f*std::sin(15.4f*v-17.8f*u+.9f*std::sin(8.9f*u))
                      +.14f*std::sin(40.8f*u+33.3f*v)+.06f*std::sin(89.1f*v-51.7f*u);
    const float far=ease((depthRank-.08f)/.82f);
    const float inset=.026f+.025f*waves+far*(.049f+.063f*(1-v)+.042f*waves);
    const float feather=.015f+.022f*far;
    return ease((border-inset+feather)/(2*feather));
}

inline std::shared_ptr<Cloud> decodeCloud(const std::vector<uint8_t>& bytes, CameraIntrinsics camera) {
    constexpr size_t kBudget = 240000;
    if (bytes.empty() || bytes.size() % 32 != 0) return {};
    const size_t available = bytes.size() / 32, samples = std::min(available, kBudget);
    auto cloud = std::make_shared<Cloud>();
    cloud->gaussians.reserve(samples);
    std::vector<float> depths;
    depths.reserve(samples);
    for (size_t i = 0; i < samples; ++i) {
        const uint8_t* p = bytes.data() + (i * uint64_t(available) / samples) * 32;
        const Vec3 center{readFloat(p),readFloat(p+4),readFloat(p+8)};
        const Vec3 size{readFloat(p+12),readFloat(p+16),readFloat(p+20)};
        if (!(center.z > 0 && center.z < 1e6f && std::abs(center.x) < 1e6f &&
              std::abs(center.y) < 1e6f && size.x > 0 && size.y > 0 && size.z > 0 &&
              size.x < 1e4f && size.y < 1e4f && size.z < 1e4f && p[27] != 0)) continue;
        const auto c = covariance(size, p+28);
        cloud->gaussians.push_back({center.x,center.y,center.z,float(p[24]*256 + p[25]),
                                    c[0],c[1],c[2],float(p[26]*256 + p[27]),c[3],c[4],c[5],0});
        depths.push_back(center.z);
    }
    if (depths.empty()) return {};
    std::sort(depths.begin(), depths.end());
    const float p05 = depths[(depths.size()-1)*5/100], p50 = depths[depths.size()/2];
    const float p95 = depths[(depths.size()-1)*95/100];
    const float spread = std::max(0.005f, std::log(p95/p05));
    if (!(camera.width > 0 && camera.height > 0 && camera.fx > 0 && camera.fy > 0 &&
          std::isfinite(camera.fx) && std::isfinite(camera.fy) &&
          std::isfinite(camera.cx) && std::isfinite(camera.cy))) {
        camera = {1000,1000,1000,1000,500,500};
    }
    for (uint32_t i=0; i<cloud->gaussians.size(); ++i) {
        auto& g=cloud->gaussians[i];
        const float rank=sat(std::log(g[2]/p05)/spread);
        const float u=(camera.fx*g[0]/g[2]+camera.cx)/camera.width;
        const float v=(camera.fy*g[1]/g[2]+camera.cy)/camera.height;
        float edge=sceneEdge(u,v,rank);
        if (edge>0 && edge<1) {
            // Persistent per-splat thinning keeps loose edge grains attached
            // to their world positions across both eyes and every head pose.
            uint32_t h=i*2654435761u;
            h=(h^(h>>16))*2246822519u;
            const float noise=float((h^(h>>13))&65535u)/65535;
            edge*=ease((edge+.25f-noise)/.36f);
        }
        g[11]=float(std::lround(rank*1023)*1024+std::lround(edge*1023));
    }
    cloud->pivot = {(camera.width*.5f-camera.cx)*p50/camera.fx,
                    (camera.height*.5f-camera.cy)*p50/camera.fy,p50};
    cloud->widthAtPivot = std::max(.001f, p50 * camera.width / camera.fx);
    cloud->firstOrder = depthOrder(*cloud, {0,0,-1});
    return cloud;
}

// Translations, stereo eye offsets and uniform scale do not change the order.
// The GL thread keeps the previous ordering while a changed view sorts off-thread.
class DepthSorter {
public:
    DepthSorter() : thread_([this] { run(); }) {}
    ~DepthSorter() {
        { std::lock_guard<std::mutex> lock(mutex_); stopping_ = true; }
        changed_.notify_one();
        thread_.join();
    }
    void request(std::shared_ptr<const Cloud> cloud, Vec3 direction) {
        {
            std::lock_guard<std::mutex> lock(mutex_);
            pending_ = std::move(cloud);
            direction_ = direction;
        }
        changed_.notify_one();
    }
    std::vector<uint32_t> take(const std::shared_ptr<const Cloud>& current) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (readyFor_.lock() != current) return {};
        return std::move(ready_);
    }
private:
    void run() {
        std::unique_lock<std::mutex> lock(mutex_);
        while (true) {
            changed_.wait(lock, [this] { return stopping_ || pending_; });
            if (stopping_) return;
            auto cloud = std::move(pending_);
            const Vec3 direction = direction_;
            lock.unlock();
            auto sorted = depthOrder(*cloud, direction);
            lock.lock();
            ready_ = std::move(sorted);
            readyFor_ = cloud;
        }
    }
    std::mutex mutex_;
    std::condition_variable changed_;
    std::shared_ptr<const Cloud> pending_;
    std::weak_ptr<const Cloud> readyFor_;
    Vec3 direction_;
    std::vector<uint32_t> ready_;
    bool stopping_ = false;
    std::thread thread_;
};

}  // namespace portal::scene
