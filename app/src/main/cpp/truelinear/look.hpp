// SPDX-License-Identifier: MIT
#pragma once
#include "image.hpp"

namespace tl {
inline float encode(float x) {
    x = std::clamp(x,0.f,1.f);
    return x <= .0031308f ? 12.92f*x : 1.055f*std::pow(x,1.f/2.4f)-.055f;
}
inline float linearize(float x) {
    x = std::clamp(x,0.f,1.f);
    return x <= .04045f ? x/12.92f : std::pow((x+.055f)/1.055f,2.4f);
}
inline RGB srgb(RGB p) {
    return {encode(1.2249401763f*p.r-.2249401763f*p.g),
            encode(1.0420569547f*p.g-.0420569547f*p.r),
            encode(1.0982736001f*p.b-.0196375546f*p.r-.0786360456f*p.g)};
}
inline RGB toP3(RGB code) {
    const float r=linearize(code.r),g=linearize(code.g),b=linearize(code.b);
    return {.8224619687f*r+.1775380313f*g,.0331941989f*r+.9668058011f*g,
            .0170826307f*r+.0723974407f*g+.9105199286f*b};
}
class Look {
    using Index = std::array<int,3>;
    using Triple = std::array<float,3>;
    int edge = 0;
    bool encoded = false;
    std::vector<RGB> table;
    Triple origin{0,0,0}, extent{1,1,1};
    size_t index(Index c) const { return c[0]+edge*(c[1]+edge*c[2]); }
    RGB vertex(Index c) const {
        if ((c[0]|c[1]|c[2])>=0) return table[index(c)];
        Index base=c;
        for (auto& i:base) i=std::max(0,i);
        RGB first=table[index(base)],out=first;
        for (int i=0;i<3;++i) if(c[i]<0) {
            auto next=base;
            ++next[i];
            out=out+(table[index(next)]-first)*float(c[i]);
        }
        return out;
    }
public:
    Look() = default;
    Look(const std::string& path, bool encodedSrgb);
    int dimension() const {return edge;}
    bool isEncoded() const {return encoded;}
    const Triple& lutOrigin() const {return origin;}
    const Triple& lutExtent() const {return extent;}
    const std::vector<RGB>& entries() const {return table;}
    RGB apply(RGB linear) const {
        RGB v=p3::shape(linear);
        if (!edge) return v;
        if (encoded) v=srgb(v);
        Triple f{v.r,v.g,v.b};
        Index cell{};
        for (int i=0;i<3;++i) {
            const float minValue=!encoded && origin[i]==0 ? -65504.f : 0.f;
            f[i]=std::clamp((f[i]-origin[i])/extent[i],minValue,1.f)*float(edge-1);
            cell[i]=std::min(int(std::floor(f[i])),edge-2);
            f[i]-=float(cell[i]);
        }
        int i=0,j=1,k=2;
        if(f[i]<f[j]) std::swap(i,j);
        if(f[j]<f[k]) std::swap(j,k);
        if(f[i]<f[j]) std::swap(i,j);
        RGB a=vertex(cell);
        ++cell[i]; RGB b=vertex(cell);
        ++cell[j]; RGB c=vertex(cell);
        ++cell[k]; RGB d=vertex(cell);
        RGB result=a+(b-a)*f[i]+(c-b)*f[j]+(d-c)*f[k];
        return encoded ? toP3(result) : result;
    }
};
} // namespace tl
