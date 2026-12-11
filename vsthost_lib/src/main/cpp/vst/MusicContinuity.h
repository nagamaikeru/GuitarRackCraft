// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>
#include <algorithm>
namespace vsthost {
// A short, bounded transition into/out of silence, inspired by NNAGA's
// WineFailClosedAudioState. No allocation, lock or dry-signal substitution.
class MusicContinuity {
public:
    void reset() noexcept { *this = MusicContinuity{}; }
    void process(float* left, float* right, uint32_t frames, bool valid) noexcept {
        if (!left || !right || !frames) return;
        if (valid != valid_) {
            originL_ = lastL_; originR_ = lastR_;
            elapsed_ = 0; valid_ = valid;
        }
        for (uint32_t i = 0; i < frames; ++i) {
            const float targetL = valid ? left[i] : 0.0f;
            const float targetR = valid ? right[i] : 0.0f;
            if (elapsed_ < kRamp) ++elapsed_;
            const float a = static_cast<float>(elapsed_) / kRamp;
            left[i] = elapsed_ < kRamp ? originL_ * (1.0f - a) + targetL * a : targetL;
            right[i] = elapsed_ < kRamp ? originR_ * (1.0f - a) + targetR * a : targetR;
        }
        lastL_ = left[frames - 1]; lastR_ = right[frames - 1];
    }
private:
    static constexpr uint32_t kRamp = 128;
    bool valid_ = false;
    uint32_t elapsed_ = kRamp;
    float originL_ = 0.0f, originR_ = 0.0f, lastL_ = 0.0f, lastR_ = 0.0f;
};
} // namespace vsthost
