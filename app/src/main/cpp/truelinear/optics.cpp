// SPDX-License-Identifier: MIT
#include "pipeline.hpp"

namespace tl {
namespace {
Size reduce(Size n,int factor) {return {(n.w+factor-1)/factor,(n.h+factor-1)/factor};}
RGB interpolate(View image,float x,float y) {
    int i=int(std::floor(x)),j=int(std::floor(y));
    float fx=x-i,fy=y-j;
    auto a=image.get(i,j),b=image.get(i+1,j),c=image.get(i,j+1),d=image.get(i+1,j+1);
    auto top=a+(b-a)*fx,bot=c+(d-c)*fx;
    return top+(bot-top)*fy;
}
void scatter(Image& level,int workers) {
    // Separable radius-8 Gaussian, sigma 3. Round to FP16 after each pass.
    float w[9],mass=0;
    for(int i=0;i<=8;++i) {w[i]=std::exp(-float(i*i)/18.f);mass+=w[i];}
    mass=2*mass-w[0];
    for(float& v:w) v/=mass;
    Image tmp(level.size);
    for(int pass=0;pass<2;++pass) {
        View in=pass?tmp.view():level.view();
        Image& dest=pass?level:tmp;
        parallel(in.size.h,workers,[&](int y) {
            for(int x=0;x<in.size.w;++x) {
                RGB v{};
                for(int k=-8;k<=8;++k) v=v+in.get(x+(!pass)*k,y+pass*k)*w[std::abs(k)];
                dest.pixel(x,y)=pack(v);
            }
        });
    }
}
}
Optics::Optics(View input,const Settings& settings,const Progress& progress) {
    settings.validate();
    report(progress,0);
    if(!settings.optical()) return;
    const int workers=settings.workers;
    Image fine(reduce(input.size,2));
    soft=Image(reduce(input.size,4));
    glow=Image(soft.size);
    halo=Image(reduce(input.size,8));
    parallel(glow.size.h,workers,[&](int y) {
        for(int x=0;x<glow.size.w;++x) {
            RGB energy{};
            float total=0;
            for(int v=0;v<2;++v) for(int u=0;u<2;++u) {
                RGB sum{};
                for(int j=0;j<2;++j) for(int i=0;i<2;++i) {
                    RGB rgb=input.get(x*4+u*2+i,y*4+v*2+j);
                    sum=sum+rgb;
                    float m=p3::peak(rgb);
                    if(m>1.f) {
                        energy=energy+rgb*((m-1.f)/m);
                        total+=m-1.f;
                    }
                }
                if(x*2+u<fine.size.w && y*2+v<fine.size.h) fine.pixel(x*2+u,y*2+v)=pack(sum*.25f);
            }
            auto seed=pack(energy*.0625f);
            seed.a=_Float16(total*.0625f);
            glow.pixel(x,y)=seed;
        }
    });
    report(progress,4);
    const float kernel[]={1,7,21,35,35,21,7,1};
    parallel(soft.size.h,workers,[&](int y) {
        for(int x=0;x<soft.size.w;++x) {
            RGB sum{};
            for(int j=0;j<8;++j) for(int i=0;i<8;++i)
                sum=sum+fine.view().get(x*2+i-3,y*2+j-3)*(kernel[i]*kernel[j]);
            soft.pixel(x,y)=pack(sum*(1.f/16384.f));
        }
    });
    fine=Image();
    parallel(halo.size.h,workers,[&](int y) {
        for(int x=0;x<halo.size.w;++x) {
            float sum=0;
            for(int j=0;j<2;++j) for(int i=0;i<2;++i)
                sum+=float(glow.pixel(std::min(2*x+i,glow.size.w-1),std::min(2*y+j,glow.size.h-1)).a);
            halo.pixel(x,y)=pack({sum*.25f,0,0});
        }
    });
    report(progress,8);
    if(settings.glow) scatter(glow,workers);
    if(settings.halation) scatter(halo,workers);
    report(progress,12);
}
RGB Optics::compose(RGB v,float x,float y,const Settings& s) const {
    auto diff=interpolate(soft.view(),x*.25f-.5f,y*.25f-.5f);
    auto bloom=interpolate(glow.view(),x*.25f-.5f,y*.25f-.5f);
    auto red=interpolate(halo.view(),x*.125f-.5f,y*.125f-.5f).r;
    return v+(diff-v)*s.diffusion+bloom*s.glow+RGB{1,.22f,.055f}*(s.halation*red);
}
} // namespace tl
