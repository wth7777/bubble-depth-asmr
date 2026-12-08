#version 300 es
precision highp float;
in vec2 vUv;
out vec4 fragColor;
uniform vec2 uResolution;
uniform float uTime;
uniform vec3 uAudio;
uniform float uMood;
uniform vec2 uCamera;
uniform vec2 uTouch;
uniform float uTouchActive;
uniform float uQuality;

#define PI 3.14159265359

float hash21(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}
float noise2(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f*f*(3.0-2.0*f);
    return mix(mix(hash21(i),hash21(i+vec2(1,0)),f.x),
               mix(hash21(i+vec2(0,1)),hash21(i+vec2(1,1)),f.x),f.y);
}
float fbm(vec2 p) {
    float v=0.0, a=0.5;
    for(int i=0;i<5;i++){ v += a*noise2(p); p=mat2(1.62,-1.18,1.18,1.62)*p; a*=0.5; }
    return v;
}
vec3 palette(float t) {
    vec3 a=vec3(0.018,0.045,0.13);
    vec3 b=vec3(0.10,0.42,0.48);
    vec3 c=vec3(0.46,0.22,0.66);
    vec3 d=vec3(0.08,0.13,0.24);
    return a+b*cos(6.28318*(c*t+d));
}
float lineGlow(float d,float width){ return exp(-abs(d)*width); }

vec3 landscape(vec2 p,float t) {
    float drift=t*0.035 + uCamera.x*0.18;
    float z=p.y + 0.12*sin(p.x*1.7+drift) + uCamera.y*0.08;
    float ridge=fbm(vec2(p.x*2.1+drift,p.x*0.7))*0.42;
    float h=0.18 + ridge + 0.08*sin(p.x*3.2+drift*1.4);
    float horizon=smoothstep(h+0.025,h-0.025,z);
    float valley=exp(-abs(z-h)*17.0);
    float striation=0.5+0.5*sin((z-h)*75.0+fbm(p*3.0)*8.0);
    vec3 sky=palette(0.12+0.10*fbm(p*1.2+t*0.01));
    vec3 land=palette(0.38+ridge*0.5+uAudio.y*0.12);
    land*=0.38+0.62*striation;
    vec3 col=mix(sky,land,horizon);
    col+=vec3(0.05,0.55,0.62)*valley*(0.24+uAudio.x*0.8);
    float river=exp(-abs(p.x-0.12*sin(p.y*4.0+t*0.08))*42.0);
    col+=vec3(0.08,0.65,0.78)*river*0.25;
    return col;
}
vec3 forest(vec2 p,float t) {
    vec3 col=palette(0.18+0.06*sin(p.y*2.0));
    col*=0.25+0.3*fbm(p*2.0);
    float x=p.x;
    for(int i=0;i<7;i++){
        float fi=float(i);
        float root=(fi-3.0)*0.22;
        float sway=0.10*sin(t*0.18+fi*1.7+p.y*2.4)+uCamera.x*0.05;
        float trunk=abs(x-root-sway*p.y);
        float trunkGlow=lineGlow(trunk,85.0);
        float branchCurve=abs(x-root-sway*p.y-0.18*sin(p.y*5.0+fi));
        float branchGlow=lineGlow(branchCurve,115.0)*smoothstep(-0.1,0.8,p.y);
        float pulse=0.55+0.45*sin(t*0.7+fi*2.0+uAudio.y*4.0);
        col+=vec3(0.04,0.48,0.40)*trunkGlow*0.22;
        col+=vec3(0.15,0.85,0.69)*branchGlow*pulse*0.42;
        float mote=pow(max(0.0,noise2(p*vec2(18.0,25.0)+fi*8.0)-0.72),2.0);
        col+=vec3(0.36,0.85,0.68)*mote*branchGlow*2.0;
    }
    return col;
}
vec3 geometry(vec2 p,float t) {
    vec2 q=p;
    float a=0.18*sin(t*0.13)+uCamera.x*0.16;
    q=mat2(cos(a),-sin(a),sin(a),cos(a))*q;
    float scale=1.0;
    float glow=0.0;
    for(int i=0;i<6;i++){
        q=abs(q);
        q-=vec2(0.42+0.025*sin(t*0.2+float(i)),0.31);
        float d=abs(length(q)-0.34);
        glow+=exp(-d*48.0)/scale;
        q*=1.55;
        scale*=1.35;
    }
    float orbit=abs(length(p)-0.58-0.04*sin(atan(p.y,p.x)*6.0+t*0.1));
    glow+=exp(-orbit*90.0)*0.55;
    vec3 col=palette(0.55+glow*0.08);
    col*=0.18;
    col+=vec3(0.16,0.58,0.9)*glow*0.32;
    col+=vec3(0.65,0.34,0.85)*exp(-abs(glow-0.4)*8.0)*0.22;
    return col;
}
void main() {
    vec2 p=(vUv-0.5)*vec2(uResolution.x/uResolution.y,1.0);
    float t=uTime;
    // Smooth guided expedition: each world has a long, quiet dwell and blended handoff.
    float cycle=mod(t/48.0,3.0);
    float blend=smoothstep(0.82,1.0,fract(t/48.0));
    float realm=floor(cycle);
    float realmNext=mod(realm+1.0,3.0);
    float mood=mod(floor(uMood+0.5),3.0);
    if(uMood>0.1) realm=mood;
    float zoom=1.0+0.12*sin(t*0.045)+0.08*uAudio.x;
    vec2 cam=vec2(uCamera.x*0.25,uCamera.y*0.18);
    vec2 q=(p+cam)/zoom;
    float touchDist=length((vUv-uTouch)*vec2(uResolution.x/uResolution.y,1.0));
    float touchWave=exp(-touchDist*7.0);
    float persistent=touchWave*(0.22+0.12*sin(t*1.2-touchDist*18.0));
    q += normalize(q+vec2(0.0001))*persistent*0.035;
    vec3 a=landscape(q,t);
    vec3 b=forest(q,t);
    vec3 c=geometry(q,t);
    vec3 current=realm<0.5?a:(realm<1.5?b:c);
    vec3 next=realmNext<0.5?a:(realmNext<1.5?b:c);
    vec3 col=mix(current,next,blend*0.72);
    // Bass breathes the world; mids enrich structure; highs awaken fine detail.
    col*=0.88+uAudio.x*0.30;
    col+=vec3(0.04,0.12,0.18)*uAudio.y*fbm(q*8.0+t*0.05);
    float stars=pow(max(0.0,noise2(vUv*uResolution*0.12+t*0.015)-0.82),5.0);
    col+=vec3(0.35,0.58,0.92)*stars*(0.3+uAudio.z);
    col+=vec3(0.08,0.42,0.58)*persistent*0.22;
    if(uTouchActive>0.5) col+=vec3(0.10,0.48,0.58)*touchWave*0.12;
    float vignette=1.0-0.42*smoothstep(0.35,0.9,length(p));
    col*=vignette;
    col=col/(1.0+col*0.55);
    fragColor=vec4(pow(max(col,vec3(0.0)),vec3(0.88)),1.0);
}
