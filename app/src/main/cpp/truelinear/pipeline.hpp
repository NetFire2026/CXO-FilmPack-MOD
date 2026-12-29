// SPDX-License-Identifier: MIT
#pragma once
#include "look.hpp"
#include "vk_backend.hpp"
#include <memory>

namespace tl {
enum class Backend { Auto, Vulkan, Cpu };

struct Settings {
    int mp=24;
    bool mild=false;
    float diffusion=.12f,glow=.25f,halation=.10f;
    int workers=4;
    Backend backend=Backend::Auto;
    bool optical() const { return diffusion || glow || halation; }
    void validate() const {
        for(float v:{diffusion,glow,halation})
            require(v>=0.f && v<=1.f,"Optical gains must be in [0,1]");
        require((mp==24 || mp==48) && workers>=1 && workers<=8,"Invalid render settings");
    }
};
struct Optics {
    Image soft,glow,halo;
    Optics() = default;
    Optics(View source,const Settings& settings,const Progress& progress);
    RGB compose(RGB v,float x,float y,const Settings& settings) const;
};

enum class Stage {Scene, Graded};
class Pipeline {
    const Source& source;
    const Look& look;
    Settings settings;
    Plan plan;
    Optics optics;
    std::unique_ptr<VulkanSession> vulkan;
public:
    Pipeline(const Source& input,const Look& lut,const Settings& config,const Progress& progress={});
    ~Pipeline();
    Backend activeBackend() const { return vulkan ? Backend::Vulkan : Backend::Cpu; }
    Size sensorSize() const {return plan.dst;}
    Size displaySize() const {return upright(plan.dst,source.orientation);}
    void tile(Box bounds, Half4* out, int stride, Stage stage, bool orient) const;
    using Rows = std::function<void(int,const Half4*,int)>;
    void bands(Stage stage, bool orient, const Rows& receive, const Progress& progress={}) const;
    void canvas24(Half4* out, Stage stage, const Progress& progress={}) const;
};
struct Preview {
    Size size;
    std::vector<uint32_t> argb;
};
// A bounded proxy for interactive grading. Exports always read the original.
Preview preview(const Source& src,const Look& lut,Settings settings,int longest,
                const Progress& progress={});
} // namespace tl
