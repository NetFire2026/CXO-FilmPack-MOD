// SPDX-License-Identifier: MIT
#include "look.hpp"
#include <cstdlib>
#include <fstream>
#include <set>
#include <sstream>

namespace tl {
Look::Look(const std::string& path,bool encodedSrgb):encoded(encodedSrgb) {
    std::ifstream f(path,std::ios::binary|std::ios::ate);
    require(f && f.tellg()>0 && f.tellg()<=32*1024*1024,"Invalid .cube size (limit 32 MiB)");
    std::string bytes(static_cast<size_t>(f.tellg()),'\0');
    f.seekg(0);
    require(bool(f.read(bytes.data(),bytes.size())),"Cannot read .cube");
    require(bytes.find('\0')==std::string::npos,"Unexpected NUL in .cube");
    Triple top{1,1,1};
    size_t expected=0, lineNumber=0;
    std::set<std::string> headers;
    auto check=[&](bool ok,const char* error) {
        if(!ok) throw std::invalid_argument(".cube line "+std::to_string(lineNumber)+": "+error);
    };
    auto number=[&](const std::string& s) {
        char* end=nullptr;
        float v=std::strtof(s.c_str(),&end);
        check(end==s.c_str()+s.size() && !s.empty() && std::isfinite(v),"Invalid number");
        return v;
    };
    size_t start=bytes.compare(0,3,"\xEF\xBB\xBF")==0 ? 3:0;
    while(start<bytes.size()) {
        ++lineNumber;
        size_t end=bytes.find_first_of("\r\n",start);
        if(end==std::string::npos) end=bytes.size();
        check(end-start<=8192,"Line too long");
        auto line=bytes.substr(start,end-start);
        start=end+1;
        if(start<bytes.size() && bytes[end]=='\r' && bytes[start]=='\n') ++start;
        bool quoted=false;
        for(size_t i=0;i<line.size();++i) {
            if(line[i]=='"') quoted=!quoted;
            if(line[i]=='#' && !quoted) {line.resize(i);break;}
        }
        std::istringstream parts(line);
        std::string key,a,b,c;
        if(!(parts>>key)) continue;
        if(key=="TITLE" || key=="LUT_3D_SIZE" || key=="DOMAIN_MIN" ||
           key=="DOMAIN_MAX" || key=="LUT_3D_INPUT_RANGE") {
            check(table.empty() && headers.insert(key).second,"Late or duplicate header");
            if(key=="TITLE") {
                std::getline(parts,a);
                auto pos=a.find_first_not_of(" \t"), last=a.find_last_not_of(" \t");
                check(pos!=std::string::npos && last>pos && a[pos]=='"' && a[last]=='"' && !quoted,"Expected quoted title");
                continue;
            }
            if(key=="LUT_3D_SIZE") {
                check(bool(parts>>edge) && edge>=2 && edge<=65,"Expected edge 2 to 65");
                check(encoded || edge==65,"Linear Display P3 requires a 65-point cube");
                expected=edge*edge*edge;
                table.reserve(expected);
            } else if(key=="LUT_3D_INPUT_RANGE") {
                check(!headers.count("DOMAIN_MIN") && !headers.count("DOMAIN_MAX") &&
                    bool(parts>>a>>b),"Invalid input range");
                origin.fill(number(a)); top.fill(number(b));
            } else {
                check(!headers.count("LUT_3D_INPUT_RANGE") && bool(parts>>a>>b>>c),"Invalid domain");
                (key=="DOMAIN_MIN"?origin:top)=Triple{number(a),number(b),number(c)};
            }
        } else {
            check(table.size()<expected && bool(parts>>a>>b),"Expected RGB after LUT_3D_SIZE");
            RGB value{number(key),number(a),number(b)};
            check(p3::absmax(value)<=65504.f,"Entry outside half-float range");
            table.push_back(value);
        }
        check(!(parts>>c),"Too many fields");
    }
    check(edge!=0 && table.size()==expected,"Wrong number of RGB entries");
    for(int i=0;i<3;++i) {
        extent[i]=top[i]-origin[i];
        check(std::isfinite(extent[i]) && extent[i]>0,"Empty or non-finite domain");
    }
}
} // namespace tl
