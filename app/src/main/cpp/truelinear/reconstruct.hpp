#pragma once
#include "p3.hpp"
#include <atomic>
#include <cstdint>
#include <cstring>
#include <exception>
#include <limits>
#include <mutex>
#include <string>
#include <thread>

namespace tl {
using p3::RGB;
inline void require(bool ok,const std::string& reason){if(!ok)throw std::runtime_error(reason);}
struct Half4 { _Float16 r,g,b,a; };
static_assert(sizeof(Half4)==8 && sizeof(float)==4 && std::numeric_limits<float>::is_iec559);
inline Half4 pack(RGB v){return {(_Float16)v.r,(_Float16)v.g,(_Float16)v.b,(_Float16)1.f};}
inline RGB unpack(Half4 a){return {float(a.r),float(a.g),float(a.b)};}
struct Size {int w,h; size_t n()const{return size_t(w)*h;}};
struct Box {int x0,y0,x1,y1;int w()const{return x1-x0;}int h()const{return y1-y0;}};
struct View {
    const Half4* p;
    Size size;
    RGB get(int x,int y) const {
        return unpack(p[size_t(std::clamp(y,0,size.h-1))*size.w+std::clamp(x,0,size.w-1)]);
    }
};
inline Size canvas(Size src,int mp){
    require(mp==24||mp==48,"expected 24 or 48");
    auto scale=[&](int n){return mp==48 ? n*2 : 2*int(std::round(n*.707f));};
    return {scale(src.w),scale(src.h)};
}
template<class F> void parallel(int total,int workers,F work){
    std::atomic<int> next{0};
    std::vector<std::thread> pool;
    std::mutex lock;
    std::exception_ptr failure;
    auto loop = [&]{
        try {
            for (;;) { int j = next++; if (j >= total) break; work(j); }
        } catch (...) {
            std::lock_guard<std::mutex> guard(lock);
            if (!failure) failure = std::current_exception();
            next = total;
        }
    };
    // Keep the caller as one worker. Resource-starved devices can fall back
    // to fewer threads without leaving any joinable threads behind.
    pool.reserve(std::max(0,std::min(total,workers)-1));
    for (int i=1; i<std::min(total,workers); ++i) {
        try { pool.emplace_back(loop); }
        catch (const std::system_error&) { break; }
        catch (...) { next = total; for (auto& t : pool) t.join(); throw; }
    }
    loop();
    for(auto& thread:pool)thread.join();
    if(failure)std::rethrow_exception(failure);
}

struct Basis {
    float left,right; // Linear point interpolation.
    float start,end; // Integrated tent corrections towards the two outer neighbours.
    float area; // Box footprint falling on the right side.
};
struct Span {
    int first=0,n=0;
    float f[2]={},mixed=0;
    Basis basis[2]={};
};
// Global center convention. Integer divisions also specify the exact cell for negative coordinates.
struct Axis {
    int in,out;
    std::vector<Span> cells;
    std::vector<int> cellFor;
    Axis(int src,int dst):in(src),out(dst),cells(src+1),cellFor(dst){
        require(in>0 && in<=16000 && out>=in && out<=2*in,"unsupported axis");
        std::vector<float> nodes(in,0.f);
        for(int d=0;d<out;d++){
            int num=(2*d+1)*in-out, den=2*out;
            int cell=num<0?-1:num/den;
            cellFor[d]=cell;
            Span& s=cells[cell+1];
            if(!s.n)s.first=d;
            require(s.n<2 && d==s.first+s.n,"center grouping");
            const float f=float(num-cell*den)/float(den);
            s.f[s.n]=f;
            const float width=float(in)/float(out);
            const float radius=std::max(0.f,width*.5f-std::min(f,1.f-f));
            const float delta=(radius*radius)*(.5f/width);
            float area=float(std::clamp((d+1)*in-(cell+1)*out,0,in))/float(in);
            s.basis[s.n++]={1.f-f,f,f<.5f?delta:0.f,f>.5f?delta:0.f,area};
            if(delta>0)nodes[cell+(f>.5f)]+=delta;
        }
        for(int i=0;i<in-1;i++)cells[i+1].mixed=nodes[i]-nodes[i+1];
    }
    const Span& operator[](int k)const{return cells[size_t(k+1)];}
};

constexpr int halo=24;
struct Point {RGB v; float z;};
struct Patch {
    int left,top,stride,height;
    std::vector<Point> pts;
    Patch(View base,Box core,Size out){
        const Size s=base.size;
        left=std::max(-2,core.x0*s.w/out.w-halo);
        top=std::max(-2,core.y0*s.h/out.h-halo);
        stride=std::min(s.w+2,(core.x1*s.w+out.w-1)/out.w+halo)-left;
        height=std::min(s.h+2,(core.y1*s.h+out.h-1)/out.h+halo)-top;
        pts.resize(size_t(height)*stride);
        for(int y=0;y<height;y++)for(int x=0;x<stride;x++){
            RGB rgb=base.get(left+x,top+y);
            // Signed asinh is confined to local direction, structure and weight estimation.
            pts[size_t(y)*stride+x]={rgb,std::asinh(p3::y(rgb)/.06f)};
        }
    }
    const Point* at(int i,int j) const {return pts.data()+size_t(j-top)*stride+(i-left);}
};

// Canonical 12-sample EASU cross, omitting the four corners of a 4x4 neighbourhood.
//             0  1
//          2  3  4  5
//          6  7  8  9
//            10 11
constexpr int dx[]={0,1,-1,0,1,2,-1,0,1,2,0,1};
constexpr int dy[]={-1,-1,0,0,0,0,1,1,1,1,2,2};
constexpr int center[]={3,4,7,8},up[]={0,1,3,4},down[]={7,8,10,11};
struct Ellipse {float xx,xy,yy,sharp;};
inline float exchange(float a,float b,bool mild){
    const float delta=a-b, d2=delta*delta;
    // A symmetric edge conductance makes the transfer area-preserving, even at image edges.
    return .00625f/(1.f+20.f*d2)+(mild?.012f*d2/(.04f+d2):0.f);
}
struct Couplings {float g[4][4]={};};
inline Ellipse prepare(const Point taps[12],int ix,int iy,Size size,bool mild,Couplings& links){
    float xx=0,xy=0,yy=0,curve=0,range=.0001f;
    for(int i=0;i<4;i++){
        const int k=center[i];
        float gx=(taps[k+1].z-taps[k-1].z)*.5f,gy=(taps[down[i]].z-taps[up[i]].z)*.5f;
        xx+=gx*gx;xy+=gx*gy;yy+=gy*gy;
        const int px=ix+dx[k],py=iy+dy[k];
        if(px<0 || py<0 || px>=size.w || py>=size.h)continue;
        const int other[]={k-1,k+1,up[i],down[i]};
        curve+=std::abs(taps[k-1].z+taps[k+1].z-2.f*taps[k].z)
              +std::abs(taps[up[i]].z+taps[down[i]].z-2.f*taps[k].z);
        for(int d=0;d<4;d++){
            const int j=other[d];
            range+=std::abs(taps[k].z-taps[j].z);
            const int x=ix+dx[j],y=iy+dy[j];
            if(x<0 || y<0 || x>=size.w || y>=size.h)continue;
            links.g[i][d]=exchange(taps[k].z,taps[j].z,mild);
        }
    }
    const float inv=1.f/(xx+yy+.0025f);
    const float coh=std::sqrt((xx-yy)*(xx-yy)+4.f*xy*xy)*inv;
    const float uni=.96f-.23f*coh;
    const float strength=(mild?1.65f:2.5f)*inv;
    const float sharp=.32f*std::clamp((curve/range-.15f)/.6f,0.f,1.f);
    return {uni+strength*xx,2.f*strength*xy,uni+strength*yy,sharp};
}
inline float kernel(Ellipse g,float x,float y){
    // Positive rational ellipse. No negative Lanczos lobes, no display-space clipping.
    const float d=g.xx*x*x+g.xy*x*y+g.yy*y*y;
    float w=1.f/(1.f+d); w*=w;return w*w;
}

// Integrate the linear tent over one output footprint, without exceeding the
// 12-tap cross. Reassign the tensor-product mixed term as a central 2x2 stencil.
// It preserves both first moments, and restores the total mass of every source tap.
template<int N> inline void prior(const Span& xs,const Span& ys,const Couplings& links,
                                    float (&base)[N][12],float (&mass)[12]){
    float mix=xs.mixed*ys.mixed,capacity=0.f,room[N]={};
    for(int j=0;j<N;j++){
        auto& b=base[j];
        const Basis& x=xs.basis[j%xs.n];
        const Basis& y=ys.basis[j/xs.n];
        const float lx[]={x.left,x.right},ly[]={y.left,y.right};
        const float tx[]={x.end-2*x.start,x.start-2*x.end};
        const float ty[]={y.end-2*y.start,y.start-2*y.end};
        b[0]=lx[0]*y.start;b[1]=lx[1]*y.start;
        b[2]=x.start*ly[0];b[5]=x.end*ly[0];b[6]=x.start*ly[1];b[9]=x.end*ly[1];
        b[10]=lx[0]*y.end;b[11]=lx[1]*y.end;
        for(int i=0;i<4;i++){
            const int k=center[i],u=dx[k],v=dy[k];
            b[k]=lx[u]*ly[v]+tx[u]*ly[v]+lx[u]*ty[v];
        }
        for(int i=0;i<4;i++){
            const int k=center[i],p[]={k-1,k+1,up[i],down[i]};
            const float area=(dx[k]?x.area:1.f-x.area)*(dy[k]?y.area:1.f-y.area);
            for(int d=0;d<4;d++){
                float transfer=area*links.g[i][d];
                b[p[d]]+=transfer;b[k]-=transfer;
            }
        }
        room[j]=mix>0?std::min(b[4],b[7]):std::min(b[3],b[8]);
        capacity+=room[j];
    }
    if(std::abs(mix)>capacity+1.e-6f)throw std::runtime_error("unsupported mixed moment");
    for(int j=0;j<N;j++){
        auto& b=base[j];
        float delta=capacity>0 ? mix*room[j]/capacity : 0.f;
        b[3]+=delta;b[4]-=delta;b[7]-=delta;b[8]+=delta;
        for(int k=0;k<12;k++)mass[k]+=b[k];
    }
}

template<int N> inline void weights(const Span& xs,const Span& ys,Ellipse g,
        const Couplings& links,float (&a)[N][12]){
    float base[N][12],mass[12]={};
    prior(xs,ys,links,base,mass);
    float sum[N]={};
    for(int k=0;k<12;k++){
        float denom=0.f;
        for(int j=0;j<N;j++){
            float q=N==1?1.f:kernel(g,float(dx[k])-xs.f[j%xs.n],float(dy[k])-ys.f[j/xs.n]);
            a[j][k]=q;denom+=q;
        }
        float factor=mass[k]/denom;
        for(int j=0;j<N;j++){
            a[j][k]*=factor;sum[j]+=a[j][k];
        }
    }
    // Reallocate row surplus inside this cell. Column masses are unchanged by the redistribution.
    float deficit=0.f,carry[12]={};
    for(int j=0;j<N;j++){
        if(sum[j]<=1.f){deficit+=1.f-sum[j];continue;}
        float factor=1.f/sum[j];
        for(int k=0;k<12;k++){
            float v=a[j][k]*factor;
            carry[k]+=a[j][k]-v;
            a[j][k]=v;
        }
    }
    float blend=.90f;
    for(int j=0;j<N;j++){
        const float part=(sum[j]<1.f && deficit>0)?(1.f-sum[j])/deficit:0.f;
        float ex=0,ey=0;
        for(int k=0;k<12;k++){
            a[j][k]+=part*carry[k];
            ex+=(base[j][k]-a[j][k])*dx[k];
            ey+=(base[j][k]-a[j][k])*dy[k];
        }
        // Restore the footprint centroid on ramps. Keep limited directional sharpening
        // only when the signed guide shows curvature. All rows share one positivity limiter.
        const float m=.5f*(1.f-g.sharp);
        a[j][3]-=m*(ex+ey);a[j][4]+=m*(ex-ey);
        a[j][7]+=m*(ey-ex);a[j][8]+=m*(ex+ey);
        for(int k:center)if(a[j][k]<0.f)
            blend=std::min(blend,base[j][k]/(base[j][k]-a[j][k]));
    }
    for(int j=0;j<N;j++){
        float norm=0.f;
        for(int k=0;k<12;k++){
            a[j][k]=std::max(0.f,base[j][k]+blend*(a[j][k]-base[j][k]));
            norm+=a[j][k];
        }
        float inv=1.f/norm;
        for(int k=0;k<12;k++)a[j][k]*=inv;
    }
}

struct Target {
    Half4* data;
    int stride;
    Box bounds;
    void put(int x,int y,RGB value)const{
        if(x>=bounds.x0 && x<bounds.x1 && y>=bounds.y0 && y<bounds.y1)
            data[size_t(y-bounds.y0)*stride+(x-bounds.x0)]=pack(value);
    }
};
template<int N> inline void cell(const Point taps[12],const Span& xs,const Span& ys,
                                 Ellipse g,const Couplings& links,Target target){
    float a[N][12];
    weights<N>(xs,ys,g,links,a);
    for(int j=0;j<N;j++){
        RGB rgb={0,0,0};
        // These are the original scene-linear RGB samples, never the compressed guide.
        for(int k=0;k<12;k++)rgb=rgb+taps[k].v*a[j][k];
        target.put(xs.first+j%xs.n,ys.first+j/xs.n,rgb);
    }
}
struct Plan {
    Size src,dst;
    Axis xs,ys;
    bool mild;
    Plan(Size input,Size output,bool enableMild=false):
        src(input),dst(output),xs(input.w,output.w),ys(input.h,output.h),mild(enableMild){}
    void row(const Patch& p,int iy,Target target) const {
        const int first=xs.cellFor[target.bounds.x0],last=xs.cellFor[target.bounds.x1-1];
        const Span& sy=ys[iy];
        if(first-1<p.left||last+2>=p.left+p.stride||iy-1<p.top||iy+2>=p.top+p.height)
            throw std::runtime_error("insufficient tile halo");
        const Point* origin=p.at(first,iy);
        for(int ix=first;ix<=last;ix++,origin++){
            const Span& sx=xs[ix];
            Point taps[12];
            for(int k=0;k<12;k++)taps[k]=origin[dx[k]+dy[k]*p.stride];
            Couplings links;
            auto g=prepare(taps,ix,iy,src,mild,links);
            switch(sx.n*sy.n){
            case 1:cell<1>(taps,sx,sy,g,links,target);break;
            case 2:cell<2>(taps,sx,sy,g,links,target);break;
            case 4:cell<4>(taps,sx,sy,g,links,target);break;
            default:throw std::runtime_error("missing cell");
            }
        }
    }

    void render(View input,Box area,Half4* pixels,int stride) const {
        require(area.w()>0 && area.h()>0 && area.x0>=0 && area.y0>=0 &&
                area.x1<=dst.w && area.y1<=dst.h && stride>=area.w(),"invalid tile");
        Patch patch(input,area,dst);
        Target t{pixels,stride,area};
        for(int iy=ys.cellFor[area.y0];iy<=ys.cellFor[area.y1-1];iy++) row(patch,iy,t);
    }
};

} // namespace tl
