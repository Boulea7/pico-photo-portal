#include "screen_photo.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <limits>
#include <vector>

namespace portal::screenphoto {
namespace {

constexpr int thumbnailSide = 288, angles = 90;
constexpr float pi = 3.14159265359f;
Point operator+(Point a, Point b) { return {a.x+b.x, a.y+b.y}; }
Point operator-(Point a, Point b) { return {a.x-b.x, a.y-b.y}; }
Point operator*(Point a, float k) { return {a.x*k, a.y*k}; }
float dot(Point a, Point b) { return a.x*b.x+a.y*b.y; }
float cross(Point a, Point b) { return a.x*b.y-a.y*b.x; }
float length(Point a) { return std::sqrt(dot(a,a)); }
bool finite(Point a) { return std::isfinite(a.x) && std::isfinite(a.y); }
bool normalized(Point a) { return finite(a) && a.x>=0 && a.y>=0 && a.x<=1 && a.y<=1; }

bool validPlane(const Plane& p, uint32_t w, uint32_t h, unsigned channels) {
    if (!p.data || !w || !h || p.pixelStride<channels || !p.rowStride) return false;
    const uint64_t row=uint64_t(w-1)*p.pixelStride+channels;
    return row<=p.rowStride && uint64_t(h-1)*p.rowStride+row<=p.size;
}
bool validFrame(const FrameView& f) {
    if (f.width<16 || f.height<16 || f.width>8192 || f.height>8192) return false;
    switch (f.format) {
        case PixelFormat::Gray8: return validPlane(f.planes[0],f.width,f.height,1);
        case PixelFormat::RGB24: return validPlane(f.planes[0],f.width,f.height,3);
        case PixelFormat::RGBA32: case PixelFormat::BGRA32: return validPlane(f.planes[0],f.width,f.height,4);
        case PixelFormat::YUV420:
            return validPlane(f.planes[0],f.width,f.height,1)
                && validPlane(f.planes[1],(f.width+1)/2,(f.height+1)/2,1)
                && validPlane(f.planes[2],(f.width+1)/2,(f.height+1)/2,1);
    }
    return false;
}
const uint8_t* pixel(const Plane& p,int x,int y) {
    return p.data+size_t(y)*p.rowStride+size_t(x)*p.pixelStride;
}
int luma(const FrameView& f,int x,int y) {
    const uint8_t* p=pixel(f.planes[0],x,f.rowsBottomUp?int(f.height)-1-y:y);
    if (f.format==PixelFormat::Gray8 || f.format==PixelFormat::YUV420) return p[0];
    const bool bgr=f.format==PixelFormat::BGRA32;
    return (77*p[bgr?2:0]+150*p[1]+29*p[bgr?0:2]+128)>>8;
}
using RGB = std::array<int,3>;
int byte(int n) { return std::clamp(n,0,255); }
RGB color(const FrameView& f,int x,int y) {
    const uint8_t* p=pixel(f.planes[0],x,f.rowsBottomUp?int(f.height)-1-y:y);
    if (f.format==PixelFormat::YUV420) {
        const int chromaY=f.rowsBottomUp?int((f.height+1)/2)-1-y/2:y/2;
        const int yv=298*(int(p[0])-16), u=int(*pixel(f.planes[1],x/2,chromaY))-128;
        const int v=int(*pixel(f.planes[2],x/2,chromaY))-128;
        return {byte((yv+409*v+128)>>8),byte((yv-100*u-208*v+128)>>8),byte((yv+516*u+128)>>8)};
    }
    if (f.format==PixelFormat::BGRA32) return {p[2],p[1],p[0]};
    return {p[0],p[1],p[2]};
}

struct Grid {
    int w,h;
    std::vector<uint8_t> values;
    int at(int x,int y) const { return values[size_t(y)*w+x]; }
    int sample(Point p) const {
        return at(std::clamp(int(std::lround(p.x)),0,w-1),std::clamp(int(std::lround(p.y)),0,h-1));
    }
};
Grid thumbnail(const FrameView& f) {
    const float scale=std::min(1.f,float(thumbnailSide)/std::max(f.width,f.height));
    Grid g{std::max(1,int(std::lround(f.width*scale))),std::max(1,int(std::lround(f.height*scale))),{}};
    g.values.resize(size_t(g.w)*g.h);
    const float sx=float(f.width)/g.w, sy=float(f.height)/g.h;
    for (int y=0;y<g.h;++y) {
        const int y0=int((y+.25f)*sy), y1=int((y+.75f)*sy);
        for (int x=0;x<g.w;++x) {
            const int x0=int((x+.25f)*sx), x1=int((x+.75f)*sx);
            g.values[size_t(y)*g.w+x]=uint8_t((luma(f,x0,y0)+luma(f,x1,y0)+luma(f,x0,y1)+luma(f,x1,y1)+2)/4);
        }
    }
    return g;
}
Point inPixels(Point p,int w,int h) { return {p.x*(w-1),p.y*(h-1)}; }
Quad inPixels(const Quad& q,int w,int h) {
    return {inPixels(q[0],w,h),inPixels(q[1],w,h),inPixels(q[2],w,h),inPixels(q[3],w,h)};
}
float area(const Quad& q) {
    return .5f*cross(q[2]-q[0],q[3]-q[1]);
}
float shortSide(const Quad& q) {
    return std::min(.5f*(length(q[1]-q[0])+length(q[2]-q[3])),.5f*(length(q[2]-q[1])+length(q[3]-q[0])));
}
bool geometry(const Quad& q,int w,int h,Point aim) {
    const float a=area(q)/(float(w-1)*(h-1));
    if (!(a>=.016f && a<=.75f)) return false;
    const float margin=std::max(2.f,.009f*std::min(w,h));
    float sides[4];
    for (int i=0;i<4;++i) {
        const Point p=q[i], edge=q[(i+1)%4]-p, next=q[(i+2)%4]-q[(i+1)%4];
        if (!finite(p) || p.x<margin || p.y<margin || p.x>w-1-margin || p.y>h-1-margin) return false;
        sides[i]=length(edge);
        if (sides[i]<std::max(12.f,.072f*std::min(w,h))) return false;
        if (cross(edge,next)<.46f*sides[i]*length(next) || cross(edge,aim-p)<.11f*sides[i]*shortSide(q)) return false;
    }
    const float ratio=(sides[0]+sides[2])/(sides[1]+sides[3]);
    return ratio>.25f && ratio<4.f && std::min(sides[0],sides[2])>.42f*std::max(sides[0],sides[2])
        && std::min(sides[1],sides[3])>.42f*std::max(sides[1],sides[3]);
}

// The eight coefficients map the unit square to the four ordered image points.
struct Warp {
    double a,b,c,d,e,f,g,h;
    Point map(double u,double v) const {
        const double z=1+g*u+h*v;
        return {float((a*u+b*v+c)/z),float((d*u+e*v+f)/z)};
    }
};
std::optional<Warp> mapping(const Quad& q) {
    const Point x=q[1]-q[2], y=q[3]-q[2], diff=(q[0]-q[1])+(q[2]-q[3]);
    const double den=cross(x,y);
    if (!std::isfinite(den) || std::abs(den)<1e-10) return {};
    const double g=cross(diff,y)/den, h=cross(x,diff)/den;
    if (std::min({1+g,1+h,1+g+h})<=.05) return {};
    return Warp{q[1].x*(1+g)-q[0].x,q[3].x*(1+h)-q[0].x,q[0].x,
                q[1].y*(1+g)-q[0].y,q[3].y*(1+h)-q[0].y,q[0].y,g,h};
}
bool validCamera(Intrinsics k) {
    return k.fx>0 && k.fy>0 && std::isfinite(k.fx) && std::isfinite(k.fy)
        && std::isfinite(k.cx) && std::isfinite(k.cy);
}
float aspectRatio(const Quad& pixels,Intrinsics k) {
    const auto h=mapping(pixels);
    if (h && validCamera(k)) {
        // For a physical rectangle K^-1 times each homography column is a scaled physical side.
        const double x0=(h->a-k.cx*h->g)/k.fx, y0=(h->d-k.cy*h->g)/k.fy;
        const double x1=(h->b-k.cx*h->h)/k.fx, y1=(h->e-k.cy*h->h)/k.fy;
        const double w=std::sqrt(x0*x0+y0*y0+h->g*h->g), v=std::sqrt(x1*x1+y1*y1+h->h*h->h);
        if (w<=0 || v<=0 || std::abs(x0*x1+y0*y1+h->g*h->h)>.48*w*v) return 0;
        return float(w/v);
    }
    return (length(pixels[1]-pixels[0])+length(pixels[2]-pixels[3]))
          /(length(pixels[2]-pixels[1])+length(pixels[3]-pixels[0]));
}

struct Line { Point n; float r; int votes; };
std::vector<Line> findLines(const Grid& g,Point aim) {
    struct Gradient { int16_t x=0,y=0,mag=0; };
    std::vector<Gradient> grad(size_t(g.w)*g.h);
    std::array<int,512> histogram{};
    for (int y=1;y<g.h-1;++y) for (int x=1;x<g.w-1;++x) {
        const int a=g.at(x-1,y-1), b=g.at(x+1,y-1), c=g.at(x-1,y+1), d=g.at(x+1,y+1);
        const int gx=b+d-a-c+2*(g.at(x+1,y)-g.at(x-1,y)), gy=c+d-a-b+2*(g.at(x,y+1)-g.at(x,y-1));
        const int mag=(std::abs(gx)+std::abs(gy))/4;
        grad[size_t(y)*g.w+x]={int16_t(gx),int16_t(gy),int16_t(mag)};
        ++histogram[std::min(511,mag)];
    }
    int threshold=0,sum=0;
    while (threshold<65 && sum<(g.w-2)*(g.h-2)*.78) sum+=histogram[threshold++];
    threshold=std::max(15,threshold);
    std::array<Point,angles> norms;
    for (int k=0;k<angles;++k) norms[k]={std::cos(k*pi/angles),std::sin(k*pi/angles)};
    const int radius=int(std::ceil(std::hypot(g.w,g.h)))+2, span=radius*2+1;
    std::vector<uint16_t> votes(size_t(angles)*span);
    for (int y=1;y<g.h-1;++y) for (int x=1;x<g.w-1;++x) {
        const int i=y*g.w+x;
        const auto gradAt=grad[i];
        if (gradAt.mag<threshold) continue;
        const bool horizontal=std::abs(gradAt.x)>2*std::abs(gradAt.y), vertical=std::abs(gradAt.y)>2*std::abs(gradAt.x);
        const int offset=horizontal?1:vertical?g.w:((gradAt.x<0)==(gradAt.y<0)?g.w+1:g.w-1);
        if (gradAt.mag<grad[i-offset].mag || gradAt.mag<=grad[i+offset].mag) continue;
        const int direction=int(std::lround(std::atan2(float(gradAt.y),float(gradAt.x))*angles/pi))+angles;
        for (int dk=-3;dk<=3;++dk) {
            const int k=(direction+dk+angles)%angles;
            const int rho=int(std::lround(norms[k].x*x+norms[k].y*y))+radius;
            ++votes[k*span+rho];
        }
    }
    std::vector<Line> peaks;
    const int floor=std::max(9,int(std::min(g.w,g.h)*.049f));
    for (int k=0;k<angles;++k) for (int j=1;j<span-1;++j) {
        const int i=k*span+j, v=votes[i];
        if (v>=floor && v>=votes[i-1] && v>votes[i+1]) peaks.push_back({norms[k],float(j-radius),v});
    }
    std::sort(peaks.begin(),peaks.end(),[](const Line& a,const Line& b){ return a.votes>b.votes; });
    std::vector<Line> lines;
    for (const auto& p:peaks) {
        bool duplicate=false;
        for (const auto& l:lines) {
            const float alignment=dot(l.n,p.n), sign=alignment<0?-1.f:1.f;
            if (std::abs(alignment)>.996f && std::abs(l.r-dot(l.n,aim)-sign*(p.r-dot(p.n,aim)))<3.4f) {
                duplicate=true;
                break;
            }
        }
        if (!duplicate) lines.push_back(p);
        if (lines.size()==36) break;
    }
    return lines;
}
Point intersection(const Line& a,const Line& b) {
    const float det=cross(a.n,b.n);
    return {(a.r*b.n.y-a.n.y*b.r)/det,(a.n.x*b.r-a.r*b.n.x)/det};
}
Quad ordered(Quad q) {
    if (area(q)<0) std::swap(q[1],q[3]);
    int top=0;
    float best=-2;
    for (int i=0;i<4;++i) {
        const Point edge=q[(i+1)%4]-q[i];
        const float score=edge.x/std::max(.001f,length(edge));
        if (score>best) { best=score; top=i; }
    }
    std::rotate(q.begin(),q.begin()+top,q.end());
    return q;
}

// The image boundary alone is common in rooms. Look for an adjacent dark rim and an
// actual textured interior, including on screen sides that are far from the pointing ray.
float borderScore(const Grid& grid,const Quad& q) {
    const float band=std::clamp(.034f*shortSide(q),1.8f,6.f);
    constexpr int probes=18;
    int edges=0,rims=0,strong=0;
    for (int i=0;i<4;++i) {
        const Point line=q[(i+1)%4]-q[i];
        const Point inward=Point{-line.y,line.x}*(band/length(line));
        int support=0,rim=0;
        for (int j=0;j<probes;++j) {
            const Point p=q[i]+line*(.07f+.86f*(j+.5f)/probes);
            const int outside=grid.sample(p-inward*1.8f), nearOut=grid.sample(p-inward*.7f);
            const int center=grid.sample(p), nearIn=grid.sample(p+inward*.7f);
            const int inside=std::max(grid.sample(p+inward*1.7f),grid.sample(p+inward*2.8f));
            const int dark=std::min({nearOut,center,nearIn});
            if (std::max({outside,nearOut,center,nearIn})-std::min({outside,nearOut,center,nearIn})>=16
                    || std::abs(nearOut-inside)>=24) ++support;
            if (dark<92 && inside-dark>=17 && std::max(outside,inside)-dark>=25) ++rim;
        }
        if (support<6 || rim<4) return 0;
        if (support>=11 && rim>=8) ++strong;
        edges+=support;
        rims+=rim;
    }
    if (strong<3 || edges<47 || rims<39) return 0;
    bool extension[4][2]={};
    for (int i=0;i<4;++i) {
        const Point edge=q[(i+1)%4]-q[i], inward=Point{-edge.y,edge.x}*(band/length(edge));
        for (int end=0;end<2;++end) {
            int count=0;
            for (int j=0;j<6;++j) {
                const float beyond=.045f+.036f*j;
                const Point p=q[i]+edge*(end?1+beyond:-beyond);
                if (p.x<band || p.y<band || p.x>grid.w-1-band || p.y>grid.h-1-band) continue;
                const int a=grid.sample(p-inward), b=grid.sample(p), c=grid.sample(p+inward);
                count+=(std::max({a,b,c})-std::min({a,b,c})>26 && std::min({a,b,c})<92);
            }
            extension[i][end]=count>=5;
        }
    }
    // Two opposite edges continuing together indicate an interior pane or tile of a larger frame.
    for (int i=0;i<2;++i) for (int end=0;end<2;++end)
        if (extension[i][end] && extension[i+2][1-end]) return 0;
    return (.46f*edges+.54f*rims)/(4*probes);
}

bool hasPhotoContent(const Grid& grid,const Warp& h,bool examineFrame=true) {
    constexpr int n=25;
    int v[n][n],bright=0,detail=0,lo=255,hi=0;
    for (int y=0;y<n;++y) for (int x=0;x<n;++x) {
        const int p=grid.sample(h.map(.09+.82*(x+.5)/n,.09+.82*(y+.5)/n));
        v[y][x]=p; lo=std::min(lo,p); hi=std::max(hi,p); bright+=p>244;
    }
    if (hi-lo<37 || hi<48 || bright>n*n*.68) return false;
    for (int y=1;y<n-1;++y) for (int x=1;x<n-1;++x) {
        const int mean=(v[y][x-1]+v[y][x+1]+v[y-1][x]+v[y+1][x])/4;
        if (std::abs(mean-v[y][x])>=6) ++detail;
    }
    // Flat surfaces and simple gradients have little local variation even if they have a bright border.
    if (detail<(n-2)*(n-2)*.09f) return false;
    if (!examineFrame) return true;
    int verticalBar=0,horizontalBar=0;
    for (int t=4;t<n-4;++t) {
        int barX=0,barY=0;
        for (int s=0;s<n;++s) {
            // Allow one cell of slant from a partly reflected or occluded outer border.
            const int vertical=std::min({v[s][t-1],v[s][t],v[s][t+1]});
            const int horizontal=std::min({v[t-1][s],v[t][s],v[t+1][s]});
            const int left=std::max(v[s][t-3],v[s][t-4]), right=std::max(v[s][t+3],v[s][t+4]);
            const int up=std::max(v[t-3][s],v[t-4][s]), down=std::max(v[t+3][s],v[t+4][s]);
            barX+=vertical<64 && std::min(left,right)-vertical>30;
            barY+=horizontal<64 && std::min(up,down)-horizontal>30;
        }
        verticalBar=std::max(verticalBar,barX); horizontalBar=std::max(horizontalBar,barY);
    }
    return std::max(verticalBar,horizontalBar)<n-1 && std::min(verticalBar,horizontalBar)<n*.73f;
}

struct Candidate { Quad pixels; int votes; bool continuousRim=false; };

// A continuous dark bezel can outline a very dark photo better than four independent
// edges. A camera frame boundary or a filled dark object cannot provide this evidence.
std::vector<Candidate> darkRims(const Grid& g,Point aim) {
    std::vector<Candidate> candidates;
    std::vector<uint8_t> seen(g.values.size());
    std::vector<int> pixels;
    for (int start=0;start<int(seen.size());++start) {
        if (seen[start] || g.values[start]>55) continue;
        seen[start]=1; pixels.clear(); pixels.push_back(start);
        bool clipped=false;
        for (size_t i=0;i<pixels.size();++i) {
            const int p=pixels[i], y=p/g.w, x=p-y*g.w;
            if (x<2 || y<2 || x>=g.w-2 || y>=g.h-2) clipped=true;
            for (int yy=std::max(0,y-1);yy<=std::min(g.h-1,y+1);++yy)
                for (int xx=std::max(0,x-1);xx<=std::min(g.w-1,x+1);++xx) {
                    const int next=yy*g.w+xx;
                    if (!seen[next] && g.values[next]<=55) { seen[next]=1; pixels.push_back(next); }
                }
        }
        if (clipped || pixels.size()<70) continue;
        std::vector<int> left(g.h,g.w),right(g.h,-1);
        for (int p:pixels) {
            const int y=p/g.w,x=p-y*g.w;
            left[y]=std::min(left[y],x);right[y]=std::max(right[y],x);
        }
        std::vector<Point> points,hull;
        for (int y=0;y<g.h;++y) if (right[y]>=0) {
            points.push_back({float(left[y]),float(y)});
            if (right[y]!=left[y]) points.push_back({float(right[y]),float(y)});
        }
        if (points.size()<4) continue;
        // Points are ordered by (y,x). Build both halves of their convex envelope.
        for (int dir=0;dir<2;++dir) {
            const auto base=hull.size();
            for (size_t i=0;i<points.size();++i) {
                Point p=points[dir?points.size()-1-i:i];
                while (hull.size()>=base+2 && cross(hull.back()-hull[hull.size()-2],p-hull.back())<=0) hull.pop_back();
                hull.push_back(p);
            }
            hull.pop_back();
        }
        float hullArea=0;
        for (size_t i=0;i<hull.size();++i) hullArea+=cross(hull[i],hull[(i+1)%hull.size()])*.5f;
        hullArea=std::abs(hullArea);
        if (hull.size()<4 || hullArea<g.w*g.h*.016f || pixels.size()>.58f*hullArea) continue;
        while (hull.size()>4) {
            size_t remove=0; float smallest=std::numeric_limits<float>::max();
            for (size_t i=0;i<hull.size();++i) {
                const Point a=hull[(i+hull.size()-1)%hull.size()], b=hull[i], c=hull[(i+1)%hull.size()];
                const float loss=std::abs(cross(b-a,c-b));
                if (loss<smallest) {smallest=loss; remove=i;}
            }
            hull.erase(hull.begin()+remove);
        }
        const Quad q=ordered({hull[0],hull[1],hull[2],hull[3]});
        if (area(q)>.91f*hullArea && geometry(q,g.w,g.h,aim)) candidates.push_back({q,0,true});
    }
    return candidates;
}

std::vector<Candidate> candidates(const Grid& g,Point aim,const std::vector<Line>& lines) {
    struct Pair { int i,j; };
    std::vector<Pair> pairs;
    for (int i=0;i<int(lines.size());++i) for (int j=i+1;j<int(lines.size());++j) {
        const auto& a=lines[i]; const auto& b=lines[j];
        const float align=dot(a.n,b.n);
        const float da=a.r-dot(a.n,aim), db=(b.r-dot(b.n,aim))*(align>=0?1.f:-1.f);
        if (std::abs(align)>.89f && da*db<0 && std::abs(da-db)>16) pairs.push_back({i,j});
    }
    std::vector<Candidate> out;
    for (size_t x=0;x<pairs.size();++x) for (size_t y=x+1;y<pairs.size();++y) {
        const auto &a=lines[pairs[x].i], &b=lines[pairs[x].j], &c=lines[pairs[y].i], &d=lines[pairs[y].j];
        if (std::max({std::abs(dot(a.n,c.n)),std::abs(dot(a.n,d.n)),std::abs(dot(b.n,c.n)),
                      std::abs(dot(b.n,d.n))})>.82f) continue;
        Quad q=ordered({intersection(a,c),intersection(b,c),intersection(b,d),intersection(a,d)});
        if (geometry(q,g.w,g.h,aim)) out.push_back({q,a.votes+b.votes+c.votes+d.votes});
    }
    const size_t limit=std::min<size_t>(out.size(),320);
    std::partial_sort(out.begin(),out.begin()+limit,out.end(),[](const Candidate& a,const Candidate& b){return a.votes>b.votes;});
    out.resize(limit);
    auto rims=darkRims(g,aim);
    out.insert(out.end(),rims.begin(),rims.end());
    return out;
}

bool sameRegion(const Quad& a,const Quad& b) {
    float squared=0;
    for (int i=0;i<4;++i) squared+=dot(a[i]-b[i],a[i]-b[i]);
    return squared<4*.16f*.16f*shortSide(a)*shortSide(a);
}
std::array<float,4> trimMatte(const FrameView& frame,const Warp& h,bool measured) {
    constexpr int n=48;
    bool dark[n][n];
    for (int y=0;y<n;++y) for (int x=0;x<n;++x) {
        const Point p=h.map((x+.5)/n,(y+.5)/n);
        dark[y][x]=luma(frame,int(std::lround(p.x)),int(std::lround(p.y)))<43;
    }
    int trim[4]={};
    for (int side=0;side<4;++side) for (int k=0;k<n*2/5;++k) {
        int count=0;
        for (int t=1;t<n-1;++t) {
            if (side==0) count+=dark[t][k];
            else if (side==1) count+=dark[k][t];
            else if (side==2) count+=dark[t][n-1-k];
            else count+=dark[n-1-k][t];
        }
        if (count<n-4) break;
        ++trim[side];
    }
    for (int a=0;a<2;++a) {
        const int b=a+2;
        // Letterbox and pillarbox bars occur in pairs. Leave a lone dark part of the actual photo intact.
        if (!trim[a] || !trim[b] || std::abs(trim[a]-trim[b])>std::max(2,std::min(trim[a],trim[b])/2)) {
            trim[a]=trim[b]=0;
        }
    }
    // Line fitting is performed on the thumbnail. Keep its localization uncertainty inside the bezel.
    const float allowance=measured ? 1.5f : 3.f*std::max(1.f,float(std::max(frame.width,frame.height))/thumbnailSide);
    const float guard=std::clamp(allowance/shortSide({h.map(0,0),h.map(1,0),h.map(1,1),h.map(0,1)}),.004f,.075f);
    return {guard+float(trim[0])/n,guard+float(trim[1])/n,1-guard-float(trim[2])/n,1-guard-float(trim[3])/n};
}

}  // namespace

std::optional<Selection> detectScreen(const FrameView& frame,Point aim) {
    if (!validFrame(frame) || !normalized(aim)) return {};
    const Grid grid=thumbnail(frame);
    if (std::min(grid.w,grid.h)<20) return {};
    const auto bounds=std::minmax_element(grid.values.begin(),grid.values.end());
    if (*bounds.second<48 || *bounds.second-*bounds.first<37) return {};
    const Point target=inPixels(aim,grid.w,grid.h);
    const auto lines=findLines(grid,target);
    std::optional<Selection> best;
    Quad bestPixels{};
    std::vector<std::pair<Quad,float>> scores;
    for (const auto& candidate:candidates(grid,target,lines)) {
        const Quad& q=candidate.pixels;
        const float rim=borderScore(grid,q);
        if (rim<.65f) continue;
        const auto h=mapping(q);
        if (!h || !hasPhotoContent(grid,*h)) continue;
        Quad norm=q;
        for (auto& p:norm) {p.x/=grid.w-1; p.y/=grid.h-1;}
        const float aspect=aspectRatio(inPixels(norm,frame.width,frame.height),frame.camera);
        if (!(aspect>.24f && aspect<4.2f)) continue;
        const float perimeter=length(q[1]-q[0])+length(q[2]-q[1])+length(q[3]-q[2])+length(q[0]-q[3]);
        const float score=candidate.continuousRim ? .72f*rim+.28f
                : .83f*rim+.17f*std::min(1.f,candidate.votes/perimeter);
        scores.push_back({q,score});
        if (!best || score>best->confidence) {
            best=Selection{norm,score,aspect,false}; bestPixels=q;
        }
    }
    if (!best || best->confidence<.68f) return {};
    for (const auto& other:scores)
        if (other.second>best->confidence-.035f && !sameRegion(other.first,bestPixels)) return {};
    return best;
}

std::optional<Selection> calibratedScreen(const FrameView& frame,Point aim,CameraPoint tl,CameraPoint tr,CameraPoint br) {
    if (!validFrame(frame) || !normalized(aim) || !validCamera(frame.camera)) return {};
    const CameraPoint bl{tl.x+br.x-tr.x,tl.y+br.y-tr.y,tl.z+br.z-tr.z};
    const CameraPoint sides[2]={{tr.x-tl.x,tr.y-tl.y,tr.z-tl.z},{br.x-tr.x,br.y-tr.y,br.z-tr.z}};
    const auto& u=sides[0]; const auto& v=sides[1];
    const float w=std::hypot(std::hypot(u.x,u.y),u.z), h=std::hypot(std::hypot(v.x,v.y),v.z);
    if (!(w>0 && h>0 && std::abs(u.x*v.x+u.y*v.y+u.z*v.z)<.20f*w*h)) return {};
    const std::array<CameraPoint,4> pts{tl,tr,br,bl};
    Quad q{};
    for (size_t i=0;i<q.size();++i) {
        const auto& p=pts[i];
        if (!std::isfinite(p.z) || p.z<=.025f) return {};
        q[i]={(frame.camera.fx*p.x/p.z+frame.camera.cx)/(frame.width-1),
              (frame.camera.fy*p.y/p.z+frame.camera.cy)/(frame.height-1)};
    }
    const Grid grid=thumbnail(frame);
    const Quad local=inPixels(q,grid.w,grid.h);
    if (!geometry(local,grid.w,grid.h,inPixels(aim,grid.w,grid.h))) return {};
    const auto transform=mapping(local);
    if (!transform || !hasPhotoContent(grid,*transform,false)) return {};
    return Selection{q,1.f,w/h,true};
}

bool cropScreen(const FrameView& frame,const Selection& selection,int maxSide,Photo& output) {
    output={};
    if (!validFrame(frame) || frame.format==PixelFormat::Gray8 || maxSide<16 || maxSide>2048
            || !(selection.confidence>=.68f && selection.confidence<=1.f)
            || !(selection.aspect>.24f && selection.aspect<4.2f)) return false;
    const Quad q=inPixels(selection.corners,frame.width,frame.height);
    const Point center=(q[0]+q[1]+q[2]+q[3])*.25f;
    if (!geometry(q,frame.width,frame.height,center)) return false;
    const auto h=mapping(q);
    if (!h) return false;
    const auto bounds=trimMatte(frame,*h,selection.calibrated);
    const float du=bounds[2]-bounds[0], dv=bounds[3]-bounds[1], aspect=selection.aspect*du/dv;
    const float originalWidth=.5f*(length(q[1]-q[0])+length(q[2]-q[3]))*du;
    const float originalHeight=.5f*(length(q[2]-q[1])+length(q[3]-q[0]))*dv;
    const int longest=std::min(maxSide,int(std::lround(std::max(originalWidth,originalHeight))));
    if (longest<16 || !std::isfinite(aspect) || aspect<=0) return false;
    const int width=std::max(1,int(std::lround(longest*std::min(1.f,aspect))));
    const int height=std::max(1,int(std::lround(longest*std::min(1.f,1/aspect))));
    if (std::min(width,height)<8) return false;
    output.width=width; output.height=height; output.rgba.resize(size_t(width)*height*4);
    output.sourceCorners={h->map(bounds[0],bounds[1]),h->map(bounds[2],bounds[1]),
                          h->map(bounds[2],bounds[3]),h->map(bounds[0],bounds[3])};
    for (auto& point:output.sourceCorners) {point.x/=frame.width-1; point.y/=frame.height-1;}
    for (int y=0;y<height;++y) for (int x=0;x<width;++x) {
        const Point p=h->map(bounds[0]+du*(x+.5)/width,bounds[1]+dv*(y+.5)/height);
        const int ix=int(p.x), iy=int(p.y);
        const float fx=p.x-ix, fy=p.y-iy;
        const auto a=color(frame,ix,iy), b=color(frame,ix+1,iy), c=color(frame,ix,iy+1), d=color(frame,ix+1,iy+1);
        uint8_t* dest=output.rgba.data()+4*(size_t(y)*width+x);
        for (int k=0;k<3;++k) dest[k]=uint8_t(std::lround((1-fy)*(a[k]+fx*(b[k]-a[k]))+fy*(c[k]+fx*(d[k]-c[k]))));
        dest[3]=255;
    }
    return true;
}

}  // namespace portal::screenphoto
