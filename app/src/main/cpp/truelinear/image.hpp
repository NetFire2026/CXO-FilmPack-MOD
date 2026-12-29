// SPDX-License-Identifier: MIT
#pragma once
#include "reconstruct.hpp"
#include <functional>

namespace tl {
struct Image {
    Size size{0,0};
    std::vector<Half4> pixels;
    explicit Image(Size dim = {0,0}) : size(dim), pixels(dim.n()) {}
    Half4& pixel(int x,int y) {return pixels[size_t(y)*size.w+x];}
    View view() const {return {pixels.data(),size};}
};
struct Source {
    Image image;
    int orientation = 1;
    bool mosaic = false;
    int compression = 0;
};
using Progress = std::function<bool(int)>;
struct Cancelled : std::runtime_error { Cancelled() : std::runtime_error("Cancelled") {} };
inline void report(const Progress& observer, int percent) {
    if (observer && !observer(percent)) throw Cancelled();
}
inline Size upright(Size s, int o) { return o >= 5 ? Size{s.h,s.w} : s; }
struct XY { int x,y; };
// Map upright output coordinates back to the unrotated sensor.
inline XY sensor(int x, int y, Size s, int o) {
    switch (o) {
        case 1:return {x,y};
        case 2:return {s.w-1-x,y};
        case 3:return {s.w-1-x,s.h-1-y};
        case 4:return {x,s.h-1-y};
        case 5:return {y,x};
        case 6:return {y,s.h-1-x};
        case 7:return {s.w-1-y,s.h-1-x};
        case 8:return {s.w-1-y,x};
        default:throw std::invalid_argument("Invalid orientation");
    }
}
Source decode(const std::string& input, const Progress& progress = {});
std::vector<uint8_t> displayProfile();
std::vector<uint8_t> srgbProfile();
} // namespace tl
