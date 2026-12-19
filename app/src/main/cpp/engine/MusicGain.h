// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>

namespace guitarrackcraft {
class SmoothGain {
    float gain_=1, target_=1, step_=0;
    uint32_t remaining_=0;
public:
    static float fromDb(float db) { return std::pow(10.0f, db/20); }
    void reset(float gain) { gain_=target_=gain; remaining_=0; step_=0; }
    void retarget(float gain, uint32_t frames) {
        if (gain==target_) return;
        target_=gain;
        remaining_=std::max(1u,frames);
        step_=(target_-gain_)/remaining_;
    }
    float next() {
        if (remaining_) {
            gain_+=step_;
            if (!--remaining_) gain_=target_;
        }
        return gain_;
    }
};
}
