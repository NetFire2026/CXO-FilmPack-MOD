#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <stdexcept>
#include <utility>
#include <vector>

namespace p3 {
struct RGB { float r,g,b; };
static_assert(sizeof(RGB)==12);
inline RGB operator+(RGB a,RGB b){return {a.r+b.r,a.g+b.g,a.b+b.b};}
inline RGB operator-(RGB a,RGB b){return {a.r-b.r,a.g-b.g,a.b-b.b};}
inline RGB operator*(RGB a,float s){return {a.r*s,a.g*s,a.b*s};}
inline float peak(RGB a){return std::max({a.r,a.g,a.b});}
inline float absmax(RGB a){return std::max({std::abs(a.r),std::abs(a.g),std::abs(a.b)});}
inline float y(RGB a){return .22897456f*a.r+.69173852f*a.g+.07928691f*a.b;}
inline bool finite(RGB a){return std::isfinite(a.r)&&std::isfinite(a.g)&&std::isfinite(a.b);}

// Scene-referred D65 Extended Linear Display P3. Finite RGBA16Float domain, evaluated in f32.
inline float shoulder(float m){
    if(m<=.75f) return m;
    float t=(m-.75f)*4.f;
    return 1.f-.25f*(1.f+2.f*t)/(1.f+3.f*t*(1.f+t));
}
inline RGB shape(RGB a){
    float m=peak(a);
    return m<=.75f ? a : a*(shoulder(m)/m);
}
} // namespace p3
