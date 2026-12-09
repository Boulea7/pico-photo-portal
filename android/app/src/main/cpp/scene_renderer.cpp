#include "scene_renderer.h"
#include "scene_cloud.h"
#include "scene_shaders.h"

#include <GLES3/gl3.h>
#include <algorithm>
#include <cstddef>
#include <cstdio>
#include <deque>
#include <limits>
#include <string>

#ifdef __ANDROID__
#include <android/log.h>
#include <jni.h>
#endif

namespace portal {
using namespace scene;
namespace {

struct Image {
    int width, height;
    std::vector<uint8_t> bytes;
};
struct Phase {
    int value = 0;
    float x = .5f, y = .5f, progress = 0;
    uint64_t revision = 0;
};
struct Assets {
    int64_t id = -1;
    std::shared_ptr<const Image> photo, depth;
    std::shared_ptr<const Cloud> cloud;
    CameraIntrinsics camera;
    Phase phase;
    bool fromPhone = true;
};
struct Inbox {
    std::mutex mutex;
    Assets assets;
    std::shared_ptr<const Image> hint;
    uint64_t calibrationRequest = 0;

    // Java assigns a new monotonic id to each displayed asset. A slow response
    // from the preceding reconstruction must never replace a newer photo.
    bool accept(int64_t id) {
        if (id < assets.id) return false;
        if (id != assets.id) { assets = {}; assets.id = id; }
        return true;
    }
};
Inbox& inbox() { static Inbox box; return box; }

bool validImage(int w, int h, int channels, size_t bytes) {
    return w > 0 && h > 0 && w <= 8192 && h <= 8192 &&
           uint64_t(w)*uint64_t(h)*channels == bytes;
}
void logScene(const char* message) {
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO, "PhotoPortalScene", "%s", message);
#else
    std::fprintf(stderr, "PhotoPortalScene: %s\n", message);
#endif
}

GLuint shader(GLenum type, const char* source) {
    const GLuint id = glCreateShader(type);
    glShaderSource(id,1,&source,nullptr);
    glCompileShader(id);
    GLint ok = GL_FALSE;
    glGetShaderiv(id,GL_COMPILE_STATUS,&ok);
    if (ok) return id;
    char error[1536] = {};
    glGetShaderInfoLog(id,sizeof(error),nullptr,error);
    logScene(error);
    glDeleteShader(id);
    return 0;
}
struct Program {
    GLuint id = 0;
    GLint mv=-1, projection=-1, mvp=-1, vp=-1, viewport=-1, capture=-1;
    GLint reveal=-1, alpha=-1, mode=-1, hasDepth=-1, time=-1, count=-1, havePhoto=-1;
    GLint sourceMvp=-1, arcClip=-1, lift=-1, side=-1;

    bool build(const char* vertex, const char* fragment) {
        const GLuint v=shader(GL_VERTEX_SHADER,vertex), f=shader(GL_FRAGMENT_SHADER,fragment);
        if (!v || !f) { if (v) glDeleteShader(v); if (f) glDeleteShader(f); return false; }
        id=glCreateProgram();
        glAttachShader(id,v); glAttachShader(id,f);
        glLinkProgram(id);
        glDeleteShader(v); glDeleteShader(f);
        GLint ok=0; glGetProgramiv(id,GL_LINK_STATUS,&ok);
        if (!ok) {
            char error[1536]={}; glGetProgramInfoLog(id,sizeof(error),nullptr,error);
            logScene(error); glDeleteProgram(id); id=0; return false;
        }
        auto loc=[&](const char* name) { return glGetUniformLocation(id,name); };
        mv=loc("uMV"); projection=loc("uProjection"); mvp=loc("uMVP"); vp=loc("uVP");
        viewport=loc("uViewport"); capture=loc("uCapture"); reveal=loc("uReveal"); alpha=loc("uAlpha");
        mode=loc("uMode"); hasDepth=loc("uHasDepth"); time=loc("uTime");
        count=loc("uCount"); havePhoto=loc("uHavePhoto");
        sourceMvp=loc("uSourceMVP"); arcClip=loc("uArcClip"); lift=loc("uLift"); side=loc("uSide");
        glUseProgram(id);
        glUniform1i(loc("uPhoto"),0); glUniform1i(loc("uDepth"),1); glUniform1i(loc("uCloud"),2);
        return true;
    }
    void destroy() { if (id) glDeleteProgram(id); id=0; }
};
void textureParams(GLenum filter) {
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MIN_FILTER,filter);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_MAG_FILTER,filter);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
}
void uploadImage(GLuint texture, const Image& image, bool grayscale) {
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D,texture);
    glPixelStorei(GL_UNPACK_ALIGNMENT,1);
    glTexImage2D(GL_TEXTURE_2D,0,grayscale ? GL_R8 : GL_SRGB8_ALPHA8,image.width,image.height,0,
                 grayscale ? GL_RED : GL_RGBA,GL_UNSIGNED_BYTE,image.bytes.data());
    textureParams(GL_LINEAR);
}
void bindTexture(GLenum unit, GLuint id) {
    glActiveTexture(unit); glBindTexture(GL_TEXTURE_2D,id);
}
void matrix(GLint loc, const Mat4& mat) { glUniformMatrix4fv(loc,1,GL_FALSE,mat.data()); }

void triangle(std::vector<Vec3>& out, Vec3 a, Vec3 b, Vec3 c) {
    out.push_back(a); out.push_back(b); out.push_back(c);
}
void jointCap(std::vector<Vec3>& out, Vec3 center, float radius) {
    // An inscribed octahedron seals neighboring taper ends while keeping the
    // mask inside the observed finger silhouette at tracking uncertainty.
    const Vec3 ring[]={{radius,0,0},{0,0,radius},{-radius,0,0},{0,0,-radius}};
    for (int i=0;i<4;++i) {
        triangle(out,center+ring[i],center+ring[(i+1)%4],center+Vec3{0,radius,0});
        triangle(out,center+ring[i],center+ring[(i+1)%4],center-Vec3{0,radius,0});
    }
}
float jointRadius(const SceneJoint& j) {
    return .88f*std::clamp(j.radius,.003f,.032f);
}
void bone(std::vector<Vec3>& out, const SceneJoint& a, const SceneJoint& b) {
    if (!a.tracked || !b.tracked) return;
    const Vec3 p=vec(a.position), q=vec(b.position), delta=q-p;
    const float l=length(delta);
    if (l<.001f || l>.16f) return;
    const Vec3 axis=delta*(1/l);
    const Vec3 u=unit(cross(axis,std::abs(axis.y)<.8f ? Vec3{0,1,0} : Vec3{1,0,0}));
    const Vec3 v=cross(axis,u);
    constexpr float c=.70710678f;
    constexpr float cs[]={1,c,0,-c,-1,-c,0,c}, sn[]={0,c,1,c,0,-c,-1,-c};
    for (int i=0;i<8;++i) {
        const Vec3 r=u*cs[i]+v*sn[i], s=u*cs[(i+1)%8]+v*sn[(i+1)%8];
        const Vec3 ar=p+r*jointRadius(a), as=p+s*jointRadius(a);
        const Vec3 br=q+r*jointRadius(b), bs=q+s*jointRadius(b);
        triangle(out,ar,as,br); triangle(out,br,as,bs);
    }
}
void handGeometry(std::vector<Vec3>& out, const SceneJoint* j) {
    constexpr int starts[]={2,6,11,16,21}, ends[]={5,10,15,20,25};
    for (int f=0;f<5;++f)
        for (int i=starts[f];i<ends[f];++i) bone(out,j[i],j[i+1]);
    for (int i=2;i<26;++i)
        if (j[i].tracked) jointCap(out,vec(j[i].position),jointRadius(j[i]));
    if (!j[0].tracked || !j[1].tracked || !j[7].tracked || !j[22].tracked) return;
    const Vec3 palm=vec(j[0].position), wrist=vec(j[1].position);
    const Vec3 across=vec(j[7].position)-vec(j[22].position);
    const Vec3 normal=unit(cross(across,palm-wrist),{0,0,1})*.009f;
    const Vec3 edge[]={wrist+across*.32f,vec(j[7].position),
                       vec(j[22].position),wrist-across*.32f};
    for (int i=0;i<4;++i) {
        const Vec3 a=edge[i], b=edge[(i+1)%4];
        triangle(out,palm+normal,a+normal,b+normal);
        triangle(out,palm-normal,b-normal,a-normal);
        triangle(out,a+normal,b+normal,a-normal); triangle(out,a-normal,b+normal,b-normal);
    }
}

}  // namespace

void submitPhoto(int64_t id,int w,int h,std::vector<uint8_t> data) {
    if (!validImage(w,h,4,data.size())) return;
    auto image=std::make_shared<Image>(Image{w,h,std::move(data)});
    auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex);
    if (box.accept(id)) box.assets.photo=std::move(image);
}
void clearPhoto(int64_t id) {
    auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex);
    if (box.accept(id)) { box.assets={}; box.assets.id=id; }
}
void setPhysicalSource(int64_t id,bool physical) {
    auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex);
    if (box.accept(id)) box.assets.fromPhone=physical;
}
void submitDepth(int64_t id,int w,int h,std::vector<uint8_t> data) {
    if (!validImage(w,h,1,data.size())) return;
    auto image=std::make_shared<Image>(Image{w,h,std::move(data)});
    auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex);
    if (box.accept(id)) box.assets.depth=std::move(image);
}
void submitSplats(int64_t id,std::vector<uint8_t> data,CameraIntrinsics camera) {
    auto& box=inbox();
    { std::lock_guard<std::mutex> lock(box.mutex); if (id<box.assets.id) return; }
    auto cloud=decodeCloud(data,camera);
    if (!cloud) { logScene("Skipped malformed or empty Gaussian asset"); return; }
    std::lock_guard<std::mutex> lock(box.mutex);
    if (box.accept(id)) { box.assets.cloud=std::move(cloud); box.assets.camera=camera; }
}
void submitPhase(int64_t id,int phase,float x,float y,float progress) {
    if (phase<0 || phase>2 || !std::isfinite(x) || !std::isfinite(y) || !std::isfinite(progress)) return;
    auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex);
    if (box.accept(id)) box.assets.phase={phase,sat(x),sat(y),sat(progress),box.assets.phase.revision+1};
}

struct SceneRenderer::Impl {
    Program splat, photo, seed, hand;
    enum Texture { PhotoTex, DepthTex, CloudTex, HintTex, TextureCount };
    GLuint textures[TextureCount]={};
    GLuint meshVao=0, quadVao=0, cloudVao=0, handVao=0, emptyVao=0;
    GLuint meshUv=0, meshIndices=0, quadUv=0, orderBuffer=0, handBuffer=0;
    GLsizei meshCount=0, handCount=0;
    bool initialized=false;
    Assets assets;
    std::shared_ptr<const Image> hint;
    std::unique_ptr<DepthSorter> sorter;
    std::vector<Vec3> handVertices;
    Vec3 lastSort{0,0,-1};
    std::array<float,4> capture{1,1,.5f,.5f};
    PhoneAlignment phone;
    PhoneAlignmentFrame alignment;
    uint64_t calibrationRequest=0;
    bool showCalibration=false, explicitAlignment=false;
    int previousStatus=-1;
    const char* pendingHint=nullptr;

    SceneInput input;
    Vec3 eye, forward{0,0,-1}, source, held, placedStart, placedEnd, liftOrigin, lastMotion;
    Basis sourceBasis, placedBasis, headBasis;
    bool sourceInitialized=false, previousDown=false, localHold=false, opticalHold=false;
    bool liftFromPhoto=true, opticalArmed=false;
    int phase=0;
    double now=0, placedAt=0, liftAt=0, cloudAt=-10, lastMotionAt=0;
    double readyHintUntil=-1, handMissingSince=-1;
    float contactX=.5f, contactY=.5f;
    float sourceWidth=.077f, sourceHeight=.077f, liftX=.5f, liftY=.5f;
    std::deque<SceneGesture> gestures;

    void buildMesh() {
        constexpr int nx=97, ny=73;
        std::vector<float> uv;
        std::vector<uint16_t> indices;
        for (int y=0;y<ny;++y)
            for (int x=0;x<nx;++x) { uv.push_back(float(x)/(nx-1)); uv.push_back(float(y)/(ny-1)); }
        for (int y=0;y<ny-1;++y)
            for (int x=0;x<nx-1;++x) {
                uint16_t a=uint16_t(y*nx+x), b=a+1, c=a+nx, d=c+1;
                indices.insert(indices.end(),{a,b,c,b,d,c});
            }
        meshCount=GLsizei(indices.size());
        glGenVertexArrays(1,&meshVao); glBindVertexArray(meshVao);
        glGenBuffers(1,&meshUv); glBindBuffer(GL_ARRAY_BUFFER,meshUv);
        glBufferData(GL_ARRAY_BUFFER,GLsizeiptr(uv.size()*sizeof(float)),uv.data(),GL_STATIC_DRAW);
        glEnableVertexAttribArray(0); glVertexAttribPointer(0,2,GL_FLOAT,GL_FALSE,0,nullptr);
        glGenBuffers(1,&meshIndices); glBindBuffer(GL_ELEMENT_ARRAY_BUFFER,meshIndices);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER,GLsizeiptr(indices.size()*sizeof(uint16_t)),indices.data(),GL_STATIC_DRAW);
        const float corners[]={0,0,1,0,0,1,1,1};
        glGenVertexArrays(1,&quadVao); glBindVertexArray(quadVao);
        glGenBuffers(1,&quadUv); glBindBuffer(GL_ARRAY_BUFFER,quadUv);
        glBufferData(GL_ARRAY_BUFFER,sizeof(corners),corners,GL_STATIC_DRAW);
        glEnableVertexAttribArray(0); glVertexAttribPointer(0,2,GL_FLOAT,GL_FALSE,0,nullptr);
    }
    bool start() {
        if (initialized) return true;
        if (!splat.build(kSplatVertex,kSplatFragment) || !photo.build(kPhotoVertex,kPhotoFragment) ||
            !seed.build(kSeedVertex,kSplatFragment) || !hand.build(kHandVertex,kHandFragment)) {
            release(); return false;
        }
        buildMesh();
        glGenVertexArrays(1,&cloudVao); glBindVertexArray(cloudVao);
        glGenBuffers(1,&orderBuffer); glBindBuffer(GL_ARRAY_BUFFER,orderBuffer);
        glEnableVertexAttribArray(0); glVertexAttribIPointer(0,1,GL_UNSIGNED_INT,0,nullptr);
        glVertexAttribDivisor(0,1);
        glGenVertexArrays(1,&emptyVao);
        glGenVertexArrays(1,&handVao); glBindVertexArray(handVao);
        glGenBuffers(1,&handBuffer); glBindBuffer(GL_ARRAY_BUFFER,handBuffer);
        glEnableVertexAttribArray(0); glVertexAttribPointer(0,3,GL_FLOAT,GL_FALSE,sizeof(Vec3),nullptr);
        glGenTextures(TextureCount,textures);
        const uint8_t white[]={255,255,255,255};
        for (GLuint texture:textures) {
            glBindTexture(GL_TEXTURE_2D,texture);
            glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,1,1,0,GL_RGBA,GL_UNSIGNED_BYTE,white);
            textureParams(GL_NEAREST);
        }
        glBindVertexArray(0);
        sorter=std::make_unique<DepthSorter>();
        initialized=true;
        return true;
    }
    void release() {
        sorter.reset();
        splat.destroy(); photo.destroy(); seed.destroy(); hand.destroy();
        glDeleteTextures(TextureCount,textures);
        const GLuint vaos[]={meshVao,quadVao,cloudVao,handVao,emptyVao};
        const GLuint buffers[]={meshUv,meshIndices,quadUv,orderBuffer,handBuffer};
        glDeleteVertexArrays(5,vaos); glDeleteBuffers(5,buffers);
        std::fill(std::begin(textures),std::end(textures),0u);
        meshVao=quadVao=cloudVao=handVao=emptyVao=0;
        meshUv=meshIndices=quadUv=orderBuffer=handBuffer=0;
        assets={}; hint.reset(); initialized=false;
    }
    void updateOrder(const std::vector<uint32_t>& order) const {
        glBindBuffer(GL_ARRAY_BUFFER,orderBuffer);
        glBufferData(GL_ARRAY_BUFFER,GLsizeiptr(order.size()*sizeof(uint32_t)),order.data(),GL_STREAM_DRAW);
    }
    void uploadCloud(const Assets& incoming) {
        const auto& cloud=*incoming.cloud;
        const int texels=int(cloud.gaussians.size())*3, width=1024;
        glActiveTexture(GL_TEXTURE2);
        glBindTexture(GL_TEXTURE_2D,textures[CloudTex]);
        glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA32F,width,(texels+width-1)/width,0,GL_RGBA,GL_FLOAT,nullptr);
        textureParams(GL_NEAREST);
        const float* data=cloud.gaussians.front().data();
        static_assert(sizeof(PackedGaussian)==12*sizeof(float));
        if (texels/width>0)
            glTexSubImage2D(GL_TEXTURE_2D,0,0,0,width,texels/width,GL_RGBA,GL_FLOAT,data);
        if (texels%width)
            glTexSubImage2D(GL_TEXTURE_2D,0,0,texels/width,texels%width,1,GL_RGBA,GL_FLOAT,
                            data+(texels/width)*width*4);
        const auto& c=incoming.camera;
        capture={1,1,.5f,.5f};
        if (c.fx>0 && c.fy>0 && c.width>0 && c.height>0)
            capture={c.fx/c.width,c.fy/c.height,c.cx/c.width,c.cy/c.height};
        updateOrder(cloud.firstOrder);
        lastSort={0,0,-1};
        cloudAt=now;
    }
    void resetStage() {
        phase=0; localHold=false; opticalHold=false; held=source;
    }
    void readAssets(Assets& incoming) {
        std::shared_ptr<const Image> nextHint;
        uint64_t request;
        {
            auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex);
            incoming=box.assets; nextHint=box.hint; request=box.calibrationRequest;
        }
        const bool requestedNow=request!=calibrationRequest;
        if (requestedNow) {
            calibrationRequest=request; phone.reset(); explicitAlignment=true; previousStatus=-1;
        }
        if (nextHint && nextHint!=hint) uploadImage(textures[HintTex],*nextHint,false);
        hint=std::move(nextHint);
        if (assets.id!=incoming.id) {
            resetStage(); gestures.clear();
            if (assets.photo && !requestedNow) explicitAlignment=false;
        }
        if (incoming.photo && incoming.photo!=assets.photo) uploadImage(textures[PhotoTex],*incoming.photo,false);
        if (incoming.depth && incoming.depth!=assets.depth) uploadImage(textures[DepthTex],*incoming.depth,true);
        if (incoming.cloud && incoming.cloud!=assets.cloud) uploadCloud(incoming);
    }
    float photoAspect() const {
        if (assets.photo) return float(assets.photo->width)/assets.photo->height;
        if (assets.camera.height>0) return float(assets.camera.width)/assets.camera.height;
        return 1.f;
    }
    bool physicalSource() const {
        return input.passthrough && (assets.fromPhone || explicitAlignment);
    }
    Vec3 releaseTarget() const {
        return held+forward*.65f+Vec3{0,.10f,0};
    }
    void place() {
        placedAt=now; placedStart=visiblePinchPoint(); placedEnd=releaseTarget();
        const Vec3 toEye=eye-placedEnd;
        placedBasis=billboard({toEye.x,0,toEye.z});
        phase=2; localHold=false;
    }
    Vec3 grabPosition() const {
        if (input.hasGrabPoint) return vec(input.grabPoint);
        if (input.hasAim) return vec(input.aimOrigin)+unit(vec(input.aimDirection))*.47f;
        return eye+forward*.47f;
    }
    void applyRemote(const Phase& p) {
        if (p.value==0) { resetStage(); return; }
        if (p.value==1) {
            if (localHold) return;
            if (phase!=1) { liftAt=now; liftFromPhoto=phase==0; }
            phase=1;
            // On the physical handset, the swipe can supply the full interaction
            // when optical tracking is unavailable in the headset.
            held=input.handTracked && input.hasGrabPoint ? vec(input.grabPoint) :
                 source+headBasis.right*((p.x-.5f)*.23f)+headBasis.up*((.5f-p.y)*.20f+p.progress*.17f)
                       +forward*(p.progress*.16f);
        } else if (phase!=2) {
            if (phase!=1) { held=source+headBasis.up*.10f; liftAt=now-1; liftFromPhoto=true; }
            place();
        }
    }
    void emit(const char* name,int value,float progress) {
        gestures.push_back({assets.id,name,contactX,contactY,progress,value});
    }
    bool canGrab() const {
        if (phase==1) return false;
        if (phase==2) {
            if (input.hasGrabPoint && length(vec(input.grabPoint)-placedEnd)<.43f) return true;
            if (input.hasAim && inRangeOfRay(vec(input.aimOrigin),vec(input.aimDirection),placedEnd,.31f))
                return true;
        }
        if (physicalSource()) return input.handTracked && alignment.freshContact;
        if (input.hasGrabPoint && length(vec(input.grabPoint)-source)<.20f) return true;
        return input.hasAim && inRangeOfRay(vec(input.aimOrigin),vec(input.aimDirection),source,.105f);
    }
    void updateSource(const float* centerView) {
        eye=eyePosition(centerView); forward=unit(cameraForward(centerView));
        headBasis=billboard(forward*-1.f);
        if (!sourceInitialized || input.worldPoseLost) {
            source=eye+forward*.46f-headBasis.right*.14f-headBasis.up*.18f;
            sourceInitialized=true;
        }
        if (physicalSource() && alignment.planeValid) {
            source=vec(alignment.plane.center);
            sourceBasis.right=vec(alignment.plane.right); sourceBasis.up=vec(alignment.plane.up);
            sourceBasis.back=unit(cross(sourceBasis.right,sourceBasis.up),headBasis.back);
            sourceWidth=alignment.plane.widthM; sourceHeight=alignment.plane.heightM;
        } else if (!physicalSource() || !alignment.calibrated) {
            if (input.hasSourcePoint) source=vec(input.sourcePoint);
            sourceBasis=billboard(eye-source);
            sourceWidth=std::min(.082f*.94f,.163f*.93f*photoAspect());
            sourceHeight=sourceWidth/photoAspect();
        }
    }
    void updateInput(const float* view,double seconds,const SceneInput& state) {
        now=seconds; input=state;
        if (input.referenceSpaceChanged) {
            phone.reset(); previousStatus=-1; readyHintUntil=-1; opticalArmed=false;
            if (input.worldPoseLost) resetStage();
        }
        Assets incoming; readAssets(incoming);
        const bool newPhase=(incoming.id!=assets.id || incoming.phase.revision!=assets.phase.revision) &&
                            incoming.phase.revision!=0;
        assets=std::move(incoming);
        const bool optical=input.handTracked && input.hasGrabPoint;
        const bool wasAligned=alignment.planeValid && alignment.calibrated;
        if (!optical) opticalArmed=false;
        else if (!input.selectDown) opticalArmed=true;
        if (physicalSource()) {
            if (assets.photo) phone.setPhotoAspect(photoAspect());
            alignment=phone.update(now,optical,input.grabPoint,optical && input.selectDown,input.phoneSupport,
                                   input.hasAim ? input.aimOrigin : nullptr,
                                   input.hasAim ? input.aimDirection : nullptr,input.headAim);
        } else alignment={};
        updateSource(view);
        if (newPhase) applyRemote(assets.phase);
        if (alignment.planeValid && alignment.calibrated && !wasAligned) readyHintUntil=now+1.35;
        if (optical || !alignment.calibrated) handMissingSince=-1;
        else if (handMissingSince<0) handMissingSince=now;
        const double missing=handMissingSince<0 ? 0 : now-handMissingSince;
        const bool needsHint=!alignment.calibrated || !alignment.planeValid ||
                             now<readyHintUntil || (missing>.75 && missing<2.25);
        showCalibration=physicalSource() && (assets.photo || assets.cloud || explicitAlignment) &&
                        needsHint && phase==0;
        if (showCalibration && int(alignment.status)!=previousStatus) {
            previousStatus=int(alignment.status);
            pendingHint=phoneAlignmentHint(alignment.status);
        } else if (!showCalibration && previousStatus>=0) {
            previousStatus=-1; pendingHint="";
        }
        if (phase==1 && !localHold && optical && input.selectDown) held=vec(input.grabPoint);
        if ((assets.photo || assets.cloud) && !previousDown && input.selectDown &&
            (!optical || opticalArmed) && canGrab()) {
            contactX=alignment.nearPhoto ? alignment.u : .5f;
            contactY=alignment.nearPhoto ? alignment.v : .5f;
            liftFromPhoto=phase==0 || (physicalSource() && alignment.freshContact);
            if (phase==2) emit("replay",0,0);
            phase=1; localHold=true; opticalHold=optical;
            liftOrigin=held=lastMotion=grabPosition();
            liftX=contactX; liftY=contactY; lastMotionAt=liftAt=now; emit("lift",1,0);
        }
        // A temporarily hidden optical hand is neither an open hand nor a release.
        const bool missingHeldHand=localHold && opticalHold && !optical;
        if (localHold && !missingHeldHand) {
            if (input.selectDown) {
                held=grabPosition();
                if (now-lastMotionAt>=.12 && length(held-lastMotion)>.012f) {
                    const Vec3 delta=held-liftOrigin;
                    contactX=sat(liftX+dot(delta,sourceBasis.right)/.34f);
                    contactY=sat(liftY-dot(delta,sourceBasis.up)/.34f);
                    emit("move",1,sat(length(delta)/.27f));
                    lastMotion=held; lastMotionAt=now;
                }
            }
            else { place(); emit("place",2,1); }
        }
        if (!missingHeldHand) previousDown=input.selectDown;
        if (optical && input.selectDown) opticalArmed=false;
        if (input.passthrough) {
            handVertices.clear();
            for (const auto& joints:input.joints) handGeometry(handVertices,joints);
            handCount=GLsizei(handVertices.size());
            if (handCount) {
                glBindBuffer(GL_ARRAY_BUFFER,handBuffer);
                glBufferData(GL_ARRAY_BUFFER,GLsizeiptr(handVertices.size()*sizeof(Vec3)),handVertices.data(),GL_STREAM_DRAW);
            }
        } else handCount=0;
        if (assets.cloud && phase==2) {
            const Mat4 m=cloudModel();
            const Mat4 mv=product(view,m.data());
            const Vec3 dir=unit({mv[2],mv[6],mv[10]});
            if (dot(lastSort,dir)<.99965f) { sorter->request(assets.cloud,dir); lastSort=dir; }
            const auto order=sorter->take(assets.cloud);
            if (!order.empty()) updateOrder(order);
        }
    }
    float reveal() const { return sat(float(now-placedAt)/1.80f); }
    float travel() const { return ease(float(now-placedAt)/.80f); }
    float heldFade(double at) const {
        // The complete photo reaches the pinch first. A sustained pinch then
        // leaves a few pale grains at the fingertips until the hand actually opens.
        return ease((float(at-liftAt)-.94f)/.62f);
    }
    float heldDiameter(double at) const {
        const float gathered=.055f-.020f*ease((float(at-liftAt)-.58f)/.36f);
        return gathered+(.0048f-gathered)*heldFade(at);
    }
    Vec3 visiblePinchPoint() const {
        // Tracking reports joint centers. Place the last tiny grains on the
        // facing pad surface so they are not entirely buried inside the skin.
        return held+unit(eye-held,headBasis.back)*(.011f*heldFade(now));
    }
    Vec3 scenePosition() const { return mix(placedStart,placedEnd,travel()); }
    float sceneWidth() const {
        const float maxWidth=1.30f*std::min(1.f,photoAspect()*1.2f);
        const float initial=.055f+(.0048f-.055f)*heldFade(placedAt);
        return initial+(maxWidth-initial)*ease(float(now-placedAt)/.98f);
    }
    Mat4 cloudModel() const {
        const auto& c=*assets.cloud;
        const float s=sceneWidth()/c.widthAtPivot;
        const Mat4 basis=model(placedBasis,{}, {s,-s,-s});
        const Vec3 offset=vec(basis.data())*c.pivot.x+vec(basis.data()+4)*c.pivot.y+
                          vec(basis.data()+8)*c.pivot.z;
        return model(placedBasis,scenePosition()-offset,{s,-s,-s});
    }
    void drawPhoto(const Mat4& vp,const Mat4& m,int mode,float opacity,float progress,bool useDepth=false) const {
        if (opacity<.002f) return;
        glUseProgram(photo.id);
        matrix(photo.mvp,product(vp.data(),m.data())); glUniform1i(photo.mode,mode);
        glUniform1i(photo.hasDepth,useDepth ? 1:0); glUniform1f(photo.alpha,opacity);
        glUniform1f(photo.reveal,progress);
        bindTexture(GL_TEXTURE0,textures[mode==3 ? HintTex : PhotoTex]);
        bindTexture(GL_TEXTURE1,textures[DepthTex]);
        if (mode==1) {
            glBindVertexArray(meshVao); glDrawElements(GL_TRIANGLES,meshCount,GL_UNSIGNED_SHORT,nullptr);
        } else { glBindVertexArray(quadVao); glDrawArrays(GL_TRIANGLE_STRIP,0,4); }
    }
    void drawSource(const Mat4& vp) const {
        if (!assets.photo) return;
        // During passthrough the physical phone stays visible at its true pose.
        // A virtual handset keeps the same source interaction in opaque VR.
        if (physicalSource()) return;
        drawPhoto(vp,model(sourceBasis,source,{.082f,.163f,1}),2,1,1);
        drawPhoto(vp,model(sourceBasis,source+sourceBasis.back*.0012f,{sourceWidth,sourceHeight,1}),0,1,1);
    }
    void drawSeed(const Mat4& vp,const float* projection,int width,int height,Vec3 at,float size,
                  float alpha,float heldFadeAmount=0) const {
        if (alpha<.005f) return;
        glUseProgram(seed.id);
        const Mat4 m=model(headBasis,at,{size,size,size});
        matrix(seed.mvp,product(vp.data(),m.data()));
        const Mat4 sourceModel=model(sourceBasis,source+sourceBasis.back*.003f,{sourceWidth,sourceHeight,1});
        matrix(seed.sourceMvp,product(vp.data(),sourceModel.data()));
        const float progress=phase && liftFromPhoto ? sat(float(now-liftAt)/.94f) : 1.f;
        glUniform1f(seed.lift,progress);
        glUniform1f(seed.side,dot(at-source,sourceBasis.right));
        const Vec3 arc=sourceBasis.up*(std::min(.033f,length(at-source)*.14f));
        glUniform4f(seed.arcClip,
            vp[0]*arc.x+vp[4]*arc.y+vp[8]*arc.z,vp[1]*arc.x+vp[5]*arc.y+vp[9]*arc.z,
            vp[2]*arc.x+vp[6]*arc.y+vp[10]*arc.z,vp[3]*arc.x+vp[7]*arc.y+vp[11]*arc.z);
        // The vertex program projects centers using MVP. Its separate projection
        // uniform supplies the focal length used only for each grain's footprint.
        Mat4 grainProjection;
        std::copy_n(projection,16,grainProjection.begin());
        grainProjection[5]*=1-.73f*heldFadeAmount;
        matrix(seed.projection,grainProjection);
        glUniform2f(seed.viewport,float(width),float(height));
        glUniform4fv(seed.capture,1,capture.data());
        glUniform1i(seed.count,assets.cloud ? int(assets.cloud->gaussians.size()) : 0);
        glUniform1i(seed.havePhoto,assets.photo ? 1:0);
        glUniform1f(seed.time,float(std::fmod(now,1800.)));
        bindTexture(GL_TEXTURE0,textures[PhotoTex]); bindTexture(GL_TEXTURE2,textures[CloudTex]);
        glBindVertexArray(emptyVao);
        const float original=1-heldFadeAmount;
        const int gathered=int(2304-548*ease((progress-.66f)/.34f));
        const int particles=(assets.photo || assets.cloud) ? int(56+(gathered-56)*original*original) : 72;
        const float opacity=alpha*(1-.76f*heldFadeAmount);
        const float neutral=.67f*heldFadeAmount;
        glUniform1f(seed.alpha,opacity*(1-neutral));
        glDrawArraysInstanced(GL_TRIANGLE_STRIP,0,4,particles);
        if (neutral>.002f) {
            glUniform1i(seed.count,0); glUniform1i(seed.havePhoto,0);
            glUniform1f(seed.alpha,opacity*neutral);
            glDrawArraysInstanced(GL_TRIANGLE_STRIP,0,4,particles);
        }
    }
    void drawCloud(const float* view,const float* projection,int width,int height,float alpha) const {
        glUseProgram(splat.id); bindTexture(GL_TEXTURE2,textures[CloudTex]);
        const Mat4 m=cloudModel(); matrix(splat.mv,product(view,m.data()));
        glUniformMatrix4fv(splat.projection,1,GL_FALSE,projection);
        glUniform2f(splat.viewport,float(width),float(height)); glUniform4fv(splat.capture,1,capture.data());
        glUniform1f(splat.reveal,sat(float(now-std::max(placedAt,cloudAt))/1.80f));
        glUniform1f(splat.alpha,alpha);
        glBindVertexArray(cloudVao);
        glDrawArraysInstanced(GL_TRIANGLE_STRIP,0,4,GLsizei(assets.cloud->gaussians.size()));
    }
    void render(const float* view,const float* projection,int w,int h) const {
        if (!initialized || w<=0 || h<=0) return;
        const Mat4 vp=product(projection,view);
        glViewport(0,0,w,h);
        glDisable(GL_CULL_FACE); glDisable(GL_SCISSOR_TEST);
        glEnable(GL_DEPTH_TEST); glDepthFunc(GL_LEQUAL); glDepthMask(GL_TRUE);
        if (handCount) {
            glColorMask(GL_FALSE,GL_FALSE,GL_FALSE,GL_FALSE);
            glUseProgram(hand.id); matrix(hand.vp,vp); glBindVertexArray(handVao);
            glDrawArrays(GL_TRIANGLES,0,handCount);
        }
        glColorMask(GL_TRUE,GL_TRUE,GL_TRUE,GL_TRUE);
        glEnable(GL_BLEND); glBlendEquation(GL_FUNC_ADD); glBlendFunc(GL_ONE,GL_ONE_MINUS_SRC_ALPHA);
        drawSource(vp);
        glDepthMask(GL_FALSE);
        if (phase==1) {
            const float t=ease(float(now-liftAt)/.20f);
            drawSeed(vp,projection,w,h,visiblePinchPoint(),heldDiameter(now),.62f+.38f*t,heldFade(now));
        } else if (phase==2) {
            const float fade=assets.cloud ? ease(float(now-cloudAt)/.32f) : 0;
            if (assets.photo && fade<1) {
                const float width=sceneWidth(), height=width/photoAspect();
                drawPhoto(vp,model(placedBasis,scenePosition(),{width,height,width}),1,1-fade,
                          reveal(),bool(assets.depth));
            }
            if (assets.cloud) drawCloud(view,projection,w,h,fade);
            const float seedOpacity=1-ease(float(now-placedAt)/.48f);
            drawSeed(vp,projection,w,h,scenePosition(),heldDiameter(placedAt)+.11f*travel(),
                     seedOpacity,heldFade(placedAt));
        } else if (!assets.photo && !assets.cloud) {
            drawSeed(vp,projection,w,h,source+headBasis.up*.07f,.026f,.42f);
        }
        if (showCalibration && hint) {
            const Vec3 at=eye+forward*.80f-headBasis.up*.19f;
            drawPhoto(vp,model(headBasis,at,{.42f,.42f*hint->height/hint->width,1}),3,1,1);
        }
        glDepthMask(GL_TRUE); glDisable(GL_BLEND); glBindVertexArray(0); glActiveTexture(GL_TEXTURE0);
    }
};

SceneRenderer::SceneRenderer():impl_(std::make_unique<Impl>()) {}
SceneRenderer::~SceneRenderer() = default;
bool SceneRenderer::initialize() { return impl_->start(); }
void SceneRenderer::shutdown() { if (impl_->initialized) impl_->release(); }
void SceneRenderer::beginFrame(const float* view,double seconds,const SceneInput& input) {
    if (impl_->initialized && view) impl_->updateInput(view,seconds,input);
}
void SceneRenderer::drawEye(const float* view,const float* projection,int w,int h) {
    if (view && projection) impl_->render(view,projection,w,h);
}
bool SceneRenderer::pollGesture(SceneGesture& out) {
    if (impl_->gestures.empty()) return false;
    out=impl_->gestures.front(); impl_->gestures.pop_front(); return true;
}
const char* SceneRenderer::pollAlignmentHint() {
    const char* value=impl_->pendingHint;
    impl_->pendingHint=nullptr;
    return value;
}

#ifdef __ANDROID__
namespace {
std::vector<uint8_t> javaBytes(JNIEnv* env,jbyteArray array,jsize limit) {
    if (!array) return {};
    const jsize n=env->GetArrayLength(array);
    if (n<=0 || n>limit) return {};
    std::vector<uint8_t> data(static_cast<size_t>(n));
    env->GetByteArrayRegion(array,0,n,reinterpret_cast<jbyte*>(data.data()));
    if (env->ExceptionCheck()) return {};
    return data;
}
}
#define PORTAL_NATIVE(name) Java_io_github_boulea7_photoportal_PortalXrActivity_##name
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(clearPhoto)(JNIEnv*,jclass,jlong id) { clearPhoto(id); }
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(setPhysicalSource)(JNIEnv*,jclass,jlong id,jboolean real) {
    setPhysicalSource(id,real==JNI_TRUE);
}
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(submitPhoto)(JNIEnv* env,jclass,jlong id,jint w,jint h,jbyteArray a) {
    submitPhoto(id,w,h,javaBytes(env,a,128*1024*1024));
}
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(submitDepth)(JNIEnv* env,jclass,jlong id,jint w,jint h,jbyteArray a) {
    submitDepth(id,w,h,javaBytes(env,a,32*1024*1024));
}
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(submitSplats)(JNIEnv* env,jclass,jlong id,jbyteArray a,
                                                              jfloat fx,jfloat fy,jfloat cx,jfloat cy,jint w,jint h) {
    submitSplats(id,javaBytes(env,a,96*1024*1024),{w,h,fx,fy,cx,cy});
}
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(submitPhase)(JNIEnv*,jclass,jlong id,jint p,jfloat x,jfloat y,jfloat t) {
    submitPhase(id,p,x,y,t);
}
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(resetPhoneAlignment)(JNIEnv*,jclass) {
    requestPhoneRealignment();
    auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex); ++box.calibrationRequest;
}
extern "C" JNIEXPORT void JNICALL PORTAL_NATIVE(submitAlignmentHint)(JNIEnv* env,jclass,jint w,jint h,jbyteArray a) {
    auto bytes=javaBytes(env,a,4*1024*1024);
    if (!validImage(w,h,4,bytes.size())) return;
    auto image=std::make_shared<Image>(Image{w,h,std::move(bytes)});
    auto& box=inbox(); std::lock_guard<std::mutex> lock(box.mutex); box.hint=std::move(image);
}
#undef PORTAL_NATIVE
#endif
}  // namespace portal
