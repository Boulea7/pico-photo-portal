#pragma once

namespace portal::scene {

// Give close surfaces a short fade at the start and the distant background
// a longer fade at the end. Both passes use the depth of the photographed surface.
#define PORTAL_DEPTH_REVEAL_GLSL R"(
float depthReveal(float rank,float progress) {
    float depth2=rank*rank;
    float start=.70*depth2*depth2;
    return smoothstep(start,start+mix(.12,.28,rank),progress);
}
)"

// Project the cropped OpenCV source Gaussians through the actual asymmetric eye
// projection. Derivatives of clip.xy/clip.w handle both stereo frusta and zoom.
constexpr const char* kSplatVertex = R"(#version 300 es
precision highp float;
precision highp int;
layout(location=0) in uint instanceId;
uniform highp sampler2D uCloud;
uniform mat4 uMV, uProjection;
uniform vec2 uViewport;
uniform float uReveal, uAlpha;
out vec2 vSigma;
flat out vec4 vColor;
vec4 dataAt(int i) {
    return texelFetch(uCloud, ivec2(i & 1023, i >> 10), 0);
}
vec3 linearSRGB(vec3 v) {
    return mix(v/12.92, pow((v+.055)/1.055,vec3(2.4)), step(vec3(.04045),v));
}
)" PORTAL_DEPTH_REVEAL_GLSL R"(
void main() {
    int i = int(instanceId)*3;
    vec4 p=dataAt(i), s=dataAt(i+1), t=dataAt(i+2);
    vec2 corner=vec2(gl_VertexID & 1,gl_VertexID >> 1)*2.-1.;
    vSigma=corner*3.;
    vec4 eye=uMV*vec4(p.xyz,1.);
    vec4 clip=uProjection*eye;
    vColor=vec4(0.);
    gl_Position=vec4(2.,2.,2.,1.);
    if (clip.w < .025 || abs(clip.z)>clip.w) return;
    float rank=floor(t.w/1024.)/1023., edge=mod(t.w,1024.)/1023.;
    float reveal=depthReveal(rank,uReveal);
    float opacity=mod(s.w,256.)/255.*uAlpha*reveal*edge;
    if (opacity < .003) return;
    vec2 ndc=clip.xy/clip.w;
    vec3 dw=vec3(uProjection[0].w,uProjection[1].w,uProjection[2].w);
    vec3 jx=(vec3(uProjection[0].x,uProjection[1].x,uProjection[2].x)-ndc.x*dw)
            *mat3(uMV)*(.5*uViewport.x/clip.w);
    vec3 jy=(vec3(uProjection[0].y,uProjection[1].y,uProjection[2].y)-ndc.y*dw)
            *mat3(uMV)*(.5*uViewport.y/clip.w);
    mat3 cov=mat3(s.x,s.y,s.z,s.y,t.x,t.y,s.z,t.y,t.z);
    float a=dot(jx,cov*jx)+.24, b=dot(jx,cov*jy), d=dot(jy,cov*jy)+.24;
    float disc=length(vec2(.5*(a-d),b));
    float l1=.5*(a+d)+disc, l2=.5*(a+d)-disc;
    vec2 major=(abs(b)>1.e-5) ? normalize(vec2(b,l1-a)) : (a>=d ? vec2(1,0) : vec2(0,1));
    vec2 minor=vec2(-major.y,major.x);
    vec2 sigma=min(sqrt(max(vec2(l1,l2),vec2(.15))),vec2(min(uViewport.x,uViewport.y)*.055));
    vec2 offset=(major*sigma.x*corner.x+minor*sigma.y*corner.y)*3.;
    gl_Position=clip;
    gl_Position.xy+=2.*offset/uViewport*clip.w;
    vec3 srgb=vec3(floor(p.w/256.),mod(p.w,256.),floor(s.w/256.))/255.;
    vColor=vec4(linearSRGB(srgb),opacity);
})";

constexpr const char* kSplatFragment = R"(#version 300 es
precision highp float;
in vec2 vSigma;
flat in vec4 vColor;
out vec4 outColor;
void main() {
    float r2=dot(vSigma,vSigma);
    float a=vColor.a*exp(-.5*r2);
    if (r2>9. || a<.003) discard;
    outColor=vec4(vColor.rgb*a,a);
})";

// Mode 0 is the source photo, 1 the approximate reconstruction, 2 the matte
// of the virtual phone and 3 the calibration text supplied by Android Canvas.
constexpr const char* kPhotoVertex = R"(#version 300 es
precision highp float;
precision highp int;
layout(location=0) in vec2 uv;
uniform mat4 uMVP;
uniform highp sampler2D uDepth;
uniform int uMode, uHasDepth;
out vec2 vUV;
out float vNear;
out float vEdge;
float sceneEdge(vec2 uv,float depth) {
    vec2 q=abs(2.*uv-1.);
    if (max(q.x,q.y)<.51) return 1.;
    vec2 sq=q*q;
    float border=.5*(1.-sqrt(sqrt(dot(sq,sq))));
    float u=uv.x,v=uv.y;
    float waves=.52*sin(13.1*u+6.8*v+1.6*sin(5.1*v-2.1*u))
               +.28*sin(15.4*v-17.8*u+.9*sin(8.9*u))
               +.14*sin(40.8*u+33.3*v)+.06*sin(89.1*v-51.7*u);
    float farPart=smoothstep(.08,.90,depth);
    float inset=.026+.025*waves+farPart*(.049+.063*(1.-v)+.042*waves);
    float feather=.015+.022*farPart;
    return smoothstep(inset-feather,inset+feather,border);
}
void main() {
    vUV=uv;
    vNear=.5;
    if (uMode==1 && uHasDepth==1) vNear=textureLod(uDepth,uv,0.).r;
    vEdge=uMode==1 ? sceneEdge(uv,uHasDepth==1 ? 1.-vNear : .34) : 1.;
    gl_Position=uMVP*vec4(uv.x-.5,.5-uv.y,uMode==1 ? (vNear-.5)*.34 : 0.,1.);
})";

constexpr const char* kPhotoFragment = R"(#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uPhoto;
uniform int uMode, uHasDepth;
uniform float uReveal, uAlpha;
in vec2 vUV;
in float vNear;
in float vEdge;
out vec4 outColor;
)" PORTAL_DEPTH_REVEAL_GLSL R"(
void main() {
    vec4 col=texture(uPhoto,vUV);
    float alpha=uAlpha*col.a;
    if (uMode==2) {
        vec2 q=abs(vUV-.5)-vec2(.43,.465);
        float sdf=length(max(q,0.)*vec2(1.,2.))+min(max(q.x,q.y),0.)-.064;
        col=vec4(.006,.007,.009,1.);
        alpha=uAlpha*(1.-smoothstep(-.006,.002,sdf));
    } else if (uMode==1) {
        // A pending flat photo has no measured depth to drive the reveal.
        alpha*=uHasDepth==1 ? depthReveal(1.-vNear,uReveal) : smoothstep(.2176,.5476,uReveal);
        alpha*=vEdge;
    }
    if (alpha<.003) discard;
    outColor=vec4(col.rgb*alpha,alpha);
})";

#undef PORTAL_DEPTH_REVEAL_GLSL

// The pinch carries a small, fuzzy clump of real source colors before release.
// When the model has arrived the samples use its stored SHARP RGB directly.
constexpr const char* kSeedVertex = R"(#version 300 es
precision highp float;
precision highp int;
uniform mat4 uMVP, uProjection, uSourceMVP;
uniform vec4 uArcClip;
uniform vec2 uViewport;
uniform sampler2D uPhoto;
uniform highp sampler2D uCloud;
uniform vec4 uCapture;
uniform int uCount, uHavePhoto;
uniform float uTime, uAlpha, uLift, uSide;
out vec2 vSigma;
flat out vec4 vColor;
uint scramble(uint a) {
    a^=a>>16; a*=2246822519u; a^=a>>13; a*=3266489917u; return a^(a>>16);
}
float noise(uint k) { return float(scramble(k)&65535u)/65535.; }
vec4 dataAt(int i) { return texelFetch(uCloud,ivec2(i & 1023,i >> 10),0); }
void main() {
    uint i=uint(gl_InstanceID)+1u;
    float a=noise(i*7u), b=noise(i*7u+1u), c=noise(i*7u+2u);
    vec2 uv=vec2(a,b);
    vec3 color;
    if (uCount>0) {
        int id=min(int(noise(i+701u)*float(uCount)),uCount-1)*3;
        vec4 g=dataAt(id), s=dataAt(id+1);
        uv=clamp(g.xy/g.z*uCapture.xy+uCapture.zw,0.,1.);
        vec3 rgb=vec3(floor(g.w/256.),mod(g.w,256.),floor(s.w/256.))/255.;
        color=mix(rgb/12.92,pow((rgb+.055)/1.055,vec3(2.4)),step(vec3(.04045),rgb));
    } else if (uHavePhoto==1) {
        color=textureLod(uPhoto,uv,0.).rgb;
    } else {
        color=vec3(.55,.62,.66);
    }
    float theta=6.2831853*a+uTime*.13;
    float h=2.*b-1., radial=sqrt(max(0.,1.-h*h));
    vec3 sphere=vec3(radial*cos(theta),h,radial*sin(theta))*pow(c,.42)*.48;
    sphere.xy+=vec2(uv.x-.5,.5-uv.y)*.29;
    // A lateral peel leaves a recognizable RGB sheet before it contracts.
    // Each dot starts on the measured phone plane and ends at this frame's pinch.
    float edge=uSide>0. ? 1.-uv.x : uv.x;
    float starts=.065+.40*edge+.09*c;
    float travel=smoothstep(starts,starts+.44,uLift);
    vec4 origin=uSourceMVP*vec4(uv.x-.5,.5-uv.y,0.,1.);
    vec4 clip=mix(origin,uMVP*vec4(sphere,1.),travel)+uArcClip*(4.*travel*(1.-travel));
    if (uHavePhoto==1 && uLift<1.) color=mix(textureLod(uPhoto,uv,0.).rgb,color,travel);
    color=mix(color,vec3(.88,.88,.84),.23*smoothstep(.64,1.,uLift));
    vec2 corner=vec2(gl_VertexID & 1,gl_VertexID >> 1)*2.-1.;
    vSigma=corner*2.7;
    vColor=vec4(color,uAlpha*(.23+.64*noise(i+157u)));
    if (clip.w<=.02) { gl_Position=vec4(2.,2.,2.,1.); return; }
    float radius=clamp((.00068+.0014*noise(i+23u))*mix(1.25,1.,travel)*
                       uProjection[1][1]*uViewport.y/clip.w,1.2,10.);
    gl_Position=clip;
    gl_Position.xy+=2.*corner*radius/uViewport*clip.w;
})";

constexpr const char* kHandVertex = R"(#version 300 es
precision highp float;
layout(location=0) in vec3 position;
uniform mat4 uVP;
void main() { gl_Position=uVP*vec4(position,1.); }
)";
constexpr const char* kHandFragment = R"(#version 300 es
precision mediump float;
out vec4 outColor;
void main() { outColor=vec4(0.); }
)";

}  // namespace portal::scene
