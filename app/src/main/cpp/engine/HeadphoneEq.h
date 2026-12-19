// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <memory>
#include <mutex>
#include <vector>

namespace guitarrackcraft {
constexpr unsigned kMusicBlock = 512;
struct EqBand { int type, mask; double hz, db, q; }; // type: peak, low shelf, high shelf
struct EqSpec {
    std::vector<EqBand> bands;
    std::vector<float> ir[2];
    int irRate = 0;
    double preamp = 0, output = 0;
    bool enabled = false;
};

class Biquad {
    double b0_=1, b1_=0, b2_=0, a1_=0, a2_=0, z1_=0, z2_=0;
public:
    Biquad(const EqBand& band, unsigned rate) {
        const double a = std::pow(10.0, band.db/40), w = 6.283185307179586 * band.hz/rate;
        const double c=std::cos(w), alpha=std::sin(w)/(2*band.q), beta=2*std::sqrt(a)*alpha;
        double a0;
        if (band.type == 0) {
            b0_=1+alpha*a; b1_=-2*c; b2_=1-alpha*a;
            a0=1+alpha/a; a1_=-2*c; a2_=1-alpha/a;
        } else if (band.type == 1) {
            b0_=a*((a+1)-(a-1)*c+beta); b1_=2*a*((a-1)-(a+1)*c);
            b2_=a*((a+1)-(a-1)*c-beta); a0=(a+1)+(a-1)*c+beta;
            a1_=-2*((a-1)+(a+1)*c); a2_=(a+1)+(a-1)*c-beta;
        } else {
            b0_=a*((a+1)+(a-1)*c+beta); b1_=-2*a*((a-1)+(a+1)*c);
            b2_=a*((a+1)+(a-1)*c-beta); a0=(a+1)-(a-1)*c+beta;
            a1_=2*((a-1)-(a+1)*c); a2_=(a+1)-(a-1)*c-beta;
        }
        b0_/=a0; b1_/=a0; b2_/=a0; a1_/=a0; a2_/=a0;
    }
    float step(float x) {
        const double y=b0_*x+z1_;
        z1_=b1_*x-a1_*y+z2_; z2_=b2_*x-a2_*y;
        return static_cast<float>(y);
    }
    double magnitude(std::complex<double> z) const {
        return std::abs((b0_+b1_*z+b2_*z*z)/(1.0+a1_*z+a2_*z*z));
    }
};

// Uniformly partitioned overlap-add convolution. All allocation and filter
// transforms happen on the configuration thread.
class Fir {
    static constexpr unsigned B=kMusicBlock, N=2*B;
    using C=std::complex<float>;
    using Spectrum=std::array<C,N>;
    std::array<C,N/2> roots_{};
    std::array<unsigned,N> reverse_{};
    std::vector<Spectrum> filter_, history_;
    Spectrum sum_{};
    std::array<float,B> overlap_{};
    unsigned pos_=0;
    void fft(Spectrum& x,bool inverse) const {
        for(unsigned i=0;i<N;i++) if(i<reverse_[i]) std::swap(x[i],x[reverse_[i]]);
        for(unsigned len=2;len<=N;len*=2) {
            for(unsigned j=0;j<len/2;j++) {
                C w=roots_[j*N/len];
                if(inverse) w=std::conj(w);
                for(unsigned k=j;k<N;k+=len) {
                    C a=x[k], b=w*x[k+len/2]; x[k]=a+b; x[k+len/2]=a-b;
                }
            }
        }
    }
public:
    explicit Fir(const std::vector<float>& ir) {
        const auto parts=(ir.size()+B-1)/B;
        filter_.resize(parts); history_.resize(parts);
        for(unsigned i=0;i<N/2;i++) roots_[i]=std::polar(1.0f,-6.283185307179586f*i/N);
        for(unsigned i=1;i<N;i++) reverse_[i]=(reverse_[i>>1]>>1)|((i&1)*(N>>1));
        for(size_t p=0;p<parts;p++) {
            auto& f=filter_[p]; f.fill(C{});
            for(size_t i=0;i<B && p*B+i<ir.size();i++) f[i]=ir[p*B+i];
            fft(f,false);
        }
    }
    void run(float* data) {
        auto& input=history_[pos_]; input.fill(C{});
        for(unsigned i=0;i<B;i++) input[i]=data[i];
        fft(input,false); sum_.fill(C{});
        unsigned h=pos_;
        for(const auto& f:filter_) {
            for(unsigned i=0;i<N;i++) sum_[i]+=history_[h][i]*f[i];
            h=h ? h-1 : static_cast<unsigned>(filter_.size()-1);
        }
        fft(sum_,true);
        for(unsigned i=0;i<B;i++) {
            data[i]=sum_[i].real()/N+overlap_[i]; overlap_[i]=sum_[B+i].real()/N;
        }
        pos_=(pos_+1)%filter_.size();
    }
};

class HeadphoneEq {
    std::vector<Biquad> sections_[2];
    std::unique_ptr<Fir> fir_[2];
    float pre_, gain_;
public:
    static bool valid(const EqSpec& s, int rate) {
        if(rate<=0 || !std::isfinite(s.output) || std::abs(s.output)>60 ||
           !std::isfinite(s.preamp) || std::abs(s.preamp)>60 || s.bands.size()>64) return false;
        if(!s.enabled) return true;
        for(const auto& b:s.bands)
            if(b.type<0 || b.type>2 || b.mask<1 || b.mask>3 || !std::isfinite(b.hz) ||
               b.hz<=0 || b.hz>=rate*0.5 || !std::isfinite(b.db) || std::abs(b.db)>40 ||
               !std::isfinite(b.q) || b.q<0.05 || b.q>50) return false;
        for(const auto& ir:s.ir) if(!ir.empty() && (s.irRate!=rate || ir.size()>65536 ||
                !std::all_of(ir.begin(),ir.end(),[](float x){return std::isfinite(x); }))) return false;
        return true;
    }
    HeadphoneEq(const EqSpec& s, int rate)
        : pre_(s.enabled?std::pow(10.0,s.preamp/20):1),gain_(std::pow(10.0,s.output/20)) {
        if(!s.enabled) return;
        for(int ch=0;ch<2;ch++) {
            for(const auto& b:s.bands) if(b.mask & (1<<ch)) sections_[ch].emplace_back(b,rate);
            if(!s.ir[ch].empty()) fir_[ch]=std::make_unique<Fir>(s.ir[ch]);
        }
    }
    void process(float* l,float* r) {
        float* channels[]={l,r};
        for(int ch=0;ch<2;ch++) {
            float* x=channels[ch];
            if(pre_!=1) for(unsigned i=0;i<kMusicBlock;i++) x[i]*=pre_;
            for(auto& s:sections_[ch]) for(unsigned i=0;i<kMusicBlock;i++) x[i]=s.step(x[i]);
            if(fir_[ch]) fir_[ch]->run(x);
            if(gain_!=1) for(unsigned i=0;i<kMusicBlock;i++) x[i]*=gain_;
        }
    }
};
}
