package dev.cxo.filmpack.app

// Android GLSL port of alfred8huang/CXO-FilmPack-IOS 451bdcc LensBokeh.metal.
// A full preview texture replaces the tiled Metal buffers. All distances are in output pixels.
private const val LENS_SHADER_BODY = """
precision highp float;
precision highp int;
layout(local_size_x=8,local_size_y=8) in;
uniform highp sampler2D scene;
uniform ivec2 sizePx;
uniform float focusDepth, dofWidth, maxRadius, catEye, swirl, boost, chromatic, blades, roundness, ring;
uniform int taps;
uniform ivec4 stripe;
uniform int orientation;
float coc(float z) {
    float dist=abs(z-focusDepth);
    float halfDof=dofWidth*0.5;
    float raw=clamp((dist-halfDof)/max(0.08,1.0-halfDof),0.0,1.0);
    return maxRadius*smoothstep(0.0,1.0,raw);
}
float hdr(vec3 c) {
    float luma=dot(c,vec3(.2126,.7152,.0722));
    return 1.0+boost*3.8*pow(max(0.0,luma-.30),1.65);
}
void main() {
    ivec2 p=ivec2(gl_GlobalInvocationID.xy);
    if(p.x>=sizePx.x || p.y>=stripe.w) return;
    vec2 size=vec2(sizePx);
    vec2 uv=(vec2(p+ivec2(0,stripe.z))+.5)/size;
    vec4 center=textureLod(scene,uv,0.0);
    float radius=coc(center.a);
    if(maxRadius<.75){ storePixel(p,center.rgb,center.a); return; }
    vec2 fullSize=vec2(sizePx.x,stripe.y);
    vec2 pos=2.0*(vec2(p+ivec2(0,stripe.x))+.5)-fullSize;
    float r=clamp(length(pos)/length(fullSize),0.0,1.0);
    vec2 radial=r>.0001?normalize(pos):vec2(1,0);
    vec2 tangent=vec2(-radial.y,radial.x);
    float turn=swirl*r*r;
    float centerW=hdr(center.rgb)*mix(1.0,.40,max(0.0,ring))*mix(4.0,1.0,smoothstep(.5,3.0,radius));
    vec3 sum=center.rgb*centerW;
    vec3 weights=vec3(centerW);
    float gatherRadius=max(radius,.55*maxRadius);
    for(int i=0;i<taps;i++) {
        float fi=float(i)+.5;
        float rho=sqrt(fi/float(taps));
        float phi=fi*2.39996323;
        vec2 disk=vec2(cos(phi),sin(phi))*rho;
        float limit=1.0;
        if(blades>=3.0 && roundness<.99) {
            float sector=6.283185307/blades;
            float local=mod(phi+6.283185307,sector)-.5*sector;
            limit=mix(cos(.5*sector)/max(.25,cos(local)),1.0,roundness);
        }
        if(orientation>=5) disk=disk.yx;
        if(orientation==2 || orientation==3 || orientation==7 || orientation==8) disk.x=-disk.x;
        if(orientation==3 || orientation==4 || orientation==6 || orientation==7) disk.y=-disk.y;
        float pupil=1.0-smoothstep(limit-.10,limit+.03,rho);
        float shift=catEye*.92*r;
        if(shift>.01) pupil*=1.0-smoothstep(.90,1.04,length(disk-radial*shift));
        if(pupil<=.001) continue;
        vec2 offset=gatherRadius*(radial*dot(disk,radial)*max(.32,1.0-.58*turn)
                                    +tangent*dot(disk,tangent)*(1.0+.42*turn));
        float dist=length(offset);
        vec4 s=textureLod(scene,uv+offset/size,0.0);
        float other=coc(s.a);
        float dz=s.a-center.a;
        float layer;
        if(dz>.035) layer=smoothstep(dist-1.5,dist+1.5,other)*smoothstep(.6,2.2,other);
        else if(dz<-.035) layer=smoothstep(1.0,3.5,radius)*smoothstep(dist-1.5,dist+1.5,radius);
        else layer=smoothstep(dist-1.5,dist+1.5,max(radius,other));
        if(layer<=.001) continue;
        float profile=ring<0.0?mix(1.0,exp(-1.65*rho*rho),-ring):
            mix(1.0,.30+2.35*smoothstep(.60,.95,rho),ring);
        vec3 w=vec3(pupil*layer*profile*hdr(s.rgb));
        float fringe=smoothstep(.50,.98,rho)*chromatic*.48;
        if(s.a-focusDepth<-.02) w*=1.0+vec3(-.38,.30,.14)*fringe;
        if(s.a-focusDepth>.02) w*=1.0+vec3(.28,-.30,.22)*fringe;
        sum+=s.rgb*w;
        weights+=w;
    }
    storePixel(p,sum/weights,center.a);
}
"""

internal const val LENS_SHADER = """#version 310 es
layout(std430,binding=0) writeonly buffer Result { uint pixels[]; };
void storePixel(ivec2 p,vec3 rgb,float depth);
""" + LENS_SHADER_BODY + """
void storePixel(ivec2 p,vec3 rgb,float depth) {
    uvec3 code=uvec3(round(clamp(rgb,0.0,1.0)*65535.0));
    int k=(p.y*sizePx.x+p.x)*2;
    pixels[k]=code.r|(code.g<<16);
    pixels[k+1]=code.b;
}
"""

internal const val LENS_HALF_IMAGE_SHADER = """#version 310 es
layout(rgba16f,binding=0) writeonly uniform highp image2D halfOut;
void storePixel(ivec2 p,vec3 rgb,float depth);
""" + LENS_SHADER_BODY + """
void storePixel(ivec2 p,vec3 rgb,float depth) {
    imageStore(halfOut,p,vec4(max(rgb,vec3(0.0)),depth));
}
"""

internal const val LENS_COMPOSITE_SHADER = """#version 310 es
precision highp float;
precision highp int;
layout(local_size_x=8,local_size_y=8) in;
uniform highp sampler2D fullSrcTex;
uniform highp sampler2D halfBokehTex;
layout(std430,binding=0) writeonly buffer Result { uint pixels[]; };
uniform ivec2 sizePx;
uniform float focusDepth, dofWidth, maxRadius;
float coc(float z) {
    float dist=abs(z-focusDepth);
    float halfDof=dofWidth*0.5;
    float raw=clamp((dist-halfDof)/max(0.08,1.0-halfDof),0.0,1.0);
    return maxRadius*smoothstep(0.0,1.0,raw);
}
void storePixel(ivec2 p,vec3 rgb) {
    uvec3 code=uvec3(round(clamp(rgb,0.0,1.0)*65535.0));
    int k=(p.y*sizePx.x+p.x)*2;
    pixels[k]=code.r|(code.g<<16);
    pixels[k+1]=code.b;
}
void main() {
    ivec2 p=ivec2(gl_GlobalInvocationID.xy);
    if(p.x>=sizePx.x || p.y>=sizePx.y) return;
    vec2 uv=(vec2(p)+0.5)/vec2(sizePx);
    vec4 sharp=textureLod(fullSrcTex,uv,0.0);
    vec4 blurred=textureLod(halfBokehTex,uv,0.0);
    float cCoC=coc(sharp.a);
    float blend=smoothstep(0.6,2.5,cCoC);
    vec3 outRGB=mix(sharp.rgb,blurred.rgb,blend);
    storePixel(p,max(outRGB,vec3(0.0)));
}
"""
