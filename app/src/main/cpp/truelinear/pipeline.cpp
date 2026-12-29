// SPDX-License-Identifier: MIT
#include "pipeline.hpp"

namespace tl {
namespace {
Half4 checked(RGB c) {
    if(!p3::finite(c) || p3::absmax(c)>65504.f) throw std::runtime_error("Color outside FP16 range");
    return pack(c);
}
}
Pipeline::Pipeline(const Source& input,const Look& lut,const Settings& config,const Progress& progress)
    : source(input),look(lut),settings(config),
      plan(input.image.size,canvas(input.image.size,config.mp),config.mild) {
    settings.validate();
    if (settings.backend != Backend::Cpu) {
        std::string vkErr;
        vulkan = VulkanSession::tryCreate(source, look, plan, settings, progress, &vkErr);
        if (!vulkan && settings.backend == Backend::Vulkan) {
            throw std::runtime_error("Vulkan backend requested but unavailable: " + vkErr);
        }
    }
    if (!vulkan) {
        optics = Optics(input.image.view(), config, progress);
    }
}
Pipeline::~Pipeline() = default;

void Pipeline::tile(Box b,Half4* out,int stride,Stage stage,bool orient) const {
    const int o=orient?source.orientation:1;
    const Size s=plan.dst, display=upright(s,o);
    require(b.x0>=0 && b.y0>=0 && b.x1<=display.w && b.y1<=display.h &&
            b.w()>0 && b.h()>0 && stride>=b.w() && out,"Invalid tile");
    const auto a=sensor(b.x0,b.y0,s,o),z=sensor(b.x1-1,b.y1-1,s,o);
    const Box area{std::min(a.x,z.x),std::min(a.y,z.y),std::max(a.x,z.x)+1,std::max(a.y,z.y)+1};
    std::vector<Half4> tmp;
    if(o!=1) tmp.resize(size_t(area.w())*area.h());
    Half4* data=o==1?out:tmp.data();
    int pitch=o==1?stride:area.w();
    if (vulkan) {
        vulkan->renderTile(area, data, pitch, stage);
    } else {
        plan.render(source.image.view(),area,data,pitch);
        float sx=float(plan.src.w)/s.w,sy=float(plan.src.h)/s.h;
        for(int y=0;y<area.h();++y) for(int x=0;x<area.w();++x) {
            Half4& v=data[size_t(y)*pitch+x];
            if(settings.optical()) {
                v=checked(optics.compose(unpack(v),(area.x0+x+.5f)*sx,(area.y0+y+.5f)*sy,settings));
            }
            if(stage==Stage::Graded) v=checked(look.apply(unpack(v)));
        }
    }
    if(o!=1) {
        for(int y=b.y0;y<b.y1;++y) for(int x=b.x0;x<b.x1;++x) {
            const auto p=sensor(x,y,s,o);
            out[size_t(y-b.y0)*stride+(x-b.x0)]=data[size_t(p.y-area.y0)*pitch+(p.x-area.x0)];
        }
    }
}
void Pipeline::bands(Stage stage,bool orient,const Rows& receive,const Progress& progress) const {
    const Size s=orient?displaySize():sensorSize();
    const int band = vulkan ? 320 : 128;
    const int step = vulkan ? 576 : 512;
    std::vector<Half4> rows(size_t(s.w)*std::min(band,s.h));
    for(int y=0;y<s.h;y+=band) {
        report(progress,12+86*y/s.h);
        const int h=std::min(band,s.h-y);
        if (vulkan) {
            for (int x = 0; x < s.w; x += step) {
                tile({x,y,std::min(x+step,s.w),y+h},rows.data()+x,s.w,stage,orient);
            }
        } else {
            parallel((s.w+step-1)/step,settings.workers,[&](int j){
                int x=j*step;
                tile({x,y,std::min(x+step,s.w),y+h},rows.data()+x,s.w,stage,orient);
            });
        }
        receive(y,rows.data(),h);
    }
    report(progress,99);
}
void Pipeline::canvas24(Half4* out,Stage stage,const Progress& progress) const {
    require(settings.mp==24 && out,"A 24 MP canvas is required");
    bands(stage,false,[&](int y,const Half4* band,int rows) {
        std::memcpy(out+size_t(y)*plan.dst.w,band,size_t(rows)*plan.dst.w*sizeof(Half4));
    },progress);
    report(progress,100);
}

Preview preview(const Source& original,const Look& lut,Settings settings,int longest,const Progress& progress) {
    require(longest>=64 && longest<=2048,"Preview long edge should be 64 to 2048");
    settings.validate();
    report(progress,0);
    Size s=original.image.size;
    // The proxy shares the export kernels, with a smaller, area-averaged input.
    float scale=settings.mp==24 ? .707f:.5f;
    double ratio=std::min(1.,double(longest*scale)/std::max(s.w,s.h));
    Size small{std::max(4,int(s.w*ratio)),std::max(4,int(s.h*ratio))};
    Source proxy{Image(small),original.orientation,original.mosaic,original.compression};
    parallel(small.h,settings.workers,[&](int y) {
        for(int x=0;x<small.w;++x) {
            const int x0=x*s.w/small.w,x1=(x+1)*s.w/small.w;
            const int y0=y*s.h/small.h,y1=(y+1)*s.h/small.h;
            RGB sum{};
            for(int j=y0;j<y1;++j) for(int i=x0;i<x1;++i)
                sum=sum+original.image.view().get(i,j);
            proxy.image.pixel(x,y)=pack(sum*(1.f/float((x1-x0)*(y1-y0))));
        }
    });
    Pipeline pipe(proxy,lut,settings,progress);
    Preview out{pipe.displaySize(),{}};
    out.argb.resize(out.size.n());
    auto code=[](float x){return uint32_t(x*255.f+.5f);};
    pipe.bands(Stage::Graded,true,[&](int y,const Half4* data,int count) {
        auto dest=out.argb.data()+size_t(y)*out.size.w;
        for(int i=0;i<out.size.w*count;++i) {
            auto v=srgb(unpack(data[i]));
            dest[i]=0xff000000u|(code(v.r)<<16)|(code(v.g)<<8)|code(v.b);
        }
    },progress);
    report(progress,100);
    return out;
}
} // namespace tl
