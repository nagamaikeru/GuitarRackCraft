// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace guitarrackcraft {
// Offline band-limited resampler: polyphase Blackman-windowed sinc.
// Cutoff and support scale for downsampling to suppress aliasing.
// The exact-rate path copies stereo unchanged; mono is duplicated.
inline bool makeStereoPlayback(const std::vector<float>& src, uint32_t channels,
                               uint32_t srcRate, uint32_t dstRate,
                               std::vector<float>& dst) {
    if ((channels != 1 && channels != 2) || !srcRate || !dstRate ||
        srcRate > 768000 || dstRate > 768000 ||
        src.empty() || src.size() % channels != 0) return false;
    const size_t frames = src.size() / channels;
    const double count = static_cast<double>(frames) * dstRate / srcRate;
    if (count < 0.5 || count > 50000000.0) return false;
    const size_t outFrames = static_cast<size_t>(std::llround(count));
    if (srcRate == dstRate) {
        if (channels == 2) dst = src;
        else {
            dst.resize(frames * 2);
            for (size_t i=0; i<frames; ++i) dst[2*i] = dst[2*i+1] = src[i];
        }
        return true;
    }
    constexpr double pi = 3.14159265358979323846;
    constexpr size_t phases = 1024;
    const double ratio = std::min(1.0, double(dstRate) / srcRate);
    const double cutoff = 0.94 * ratio;
    const double support = 64.0 / ratio;
    // The music engine uses 48 kHz. Bound allocations for unexpected callers.
    if (support > 2048.0) return false;
    const int radius = static_cast<int>(std::ceil(support));
    const size_t taps = static_cast<size_t>(2 * radius);
    std::vector<float> kernel((phases+1)*taps);
    for (size_t p=0; p<=phases; ++p) {
        const double frac = double(p)/phases;
        double sum=0.0;
        for (size_t k=0; k<taps; ++k) {
            const double d = double(static_cast<int>(k)-radius+1) - frac;
            double value=0.0;
            if (std::abs(d)<support) {
                const double x=pi*cutoff*d;
                const double sinc=std::abs(x)<1e-12 ? 1.0 : std::sin(x)/x;
                const double w=0.42+0.5*std::cos(pi*d/support)+0.08*std::cos(2*pi*d/support);
                value=cutoff*sinc*w;
            }
            kernel[p*taps+k]=static_cast<float>(value);
            sum+=value;
        }
        if (std::abs(sum)<1e-12) return false;
        for (size_t k=0; k<taps; ++k) kernel[p*taps+k]=static_cast<float>(kernel[p*taps+k]/sum);
    }
    dst.resize(outFrames*2);
    for (size_t i=0; i<outFrames; ++i) {
        const uint64_t position=uint64_t(i)*srcRate;
        const int64_t base=static_cast<int64_t>(position/dstRate);
        const double phase=double(position%dstRate)*phases/dstRate;
        const size_t p=std::min(static_cast<size_t>(phase),phases-1);
        const double f=phase-p;
        const float* a=kernel.data()+p*taps;
        const float* b=a+taps;
        double l=0.0,r=0.0,weightSum=0.0;
        for (size_t k=0;k<taps;++k) {
            const auto index=std::clamp<int64_t>(base-radius+1+static_cast<int64_t>(k),0,static_cast<int64_t>(frames)-1);
            const double w=a[k]+f*(double(b[k])-a[k]);
            const size_t j=static_cast<size_t>(index)*channels;
            l+=w*src[j];
            if (channels==2) r+=w*src[j+1];
            weightSum+=w;
        }
        dst[2*i]=static_cast<float>(l/weightSum);
        dst[2*i+1]=channels==2 ? static_cast<float>(r/weightSum) : dst[2*i];
    }
    return true;
}
inline size_t copyStereoPlayback(const std::vector<float>& src, size_t pos,
                                 float* left, float* right, size_t frames) {
    const size_t len = src.size() / 2;
    const size_t n = std::min(frames, len > pos ? len - pos : 0);
    for (size_t i = 0; i < n; ++i) {
        left[i] = src[2*(pos+i)]; right[i] = src[2*(pos+i)+1];
    }
    std::fill(left+n, left+frames, 0.0f);
    std::fill(right+n, right+frames, 0.0f);
    return n;
}
}
