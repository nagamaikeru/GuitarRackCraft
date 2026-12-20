// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <algorithm>
#include <memory>
#include <atomic>
#include <cstdint>
#include <cstring>

namespace guitarrackcraft {
// One producer and one consumer. Indices count frames, including across uint32 wrap.
template<uint32_t N> class StereoFifo {
    static_assert(N && (N & (N - 1)) == 0 && N < (1u << 30));
    alignas(64) std::atomic<uint32_t> head_{0};
    alignas(64) std::atomic<uint32_t> tail_{0};
    std::unique_ptr<float[]> data_ = std::make_unique<float[]>(2 * N);
public:
    uint32_t available() const {
        const auto tail = tail_.load(std::memory_order_acquire);
        return std::min(N, head_.load(std::memory_order_acquire) - tail);
    }
    uint32_t space() const { return N - available(); }
    void clear() { head_.store(0); tail_.store(0); } // Both endpoints must be quiescent.
    uint32_t push(const float* src, uint32_t n) {
        const auto head = head_.load(std::memory_order_relaxed);
        n = std::min(n, N - (head - tail_.load(std::memory_order_acquire)));
        const auto off = head & (N - 1), first = std::min(n, N - off);
        std::memcpy(data_.get() + 2 * off, src, 2 * first * sizeof(float));
        std::memcpy(data_.get(), src + 2 * first, 2 * (n - first) * sizeof(float));
        head_.store(head + n, std::memory_order_release);
        return n;
    }
    uint32_t pop(float* dst, uint32_t n) {
        const auto tail = tail_.load(std::memory_order_relaxed);
        n = std::min(n, head_.load(std::memory_order_acquire) - tail);
        const auto off = tail & (N - 1), first = std::min(n, N - off);
        std::memcpy(dst, data_.get() + 2 * off, 2 * first * sizeof(float));
        std::memcpy(dst + 2 * first, data_.get(), 2 * (n - first) * sizeof(float));
        tail_.store(tail + n, std::memory_order_release);
        return n;
    }
};

// Smooth discontinuities at pause, starvation and route re-entry. Once settled,
// the steady-state path leaves every input float untouched.
class OutputEnvelope {
    float last_[2]{}, origin_[2]{};
    bool audible_ = false;
    unsigned elapsed_ = 128;
public:
    void apply(float* stereo, uint32_t n, bool audible) {
        if (audible != audible_) {
            audible_ = audible;
            elapsed_ = 0;
            std::copy_n(last_, 2, origin_);
        }
        if (!audible) std::fill_n(stereo, 2 * n, 0.0f);
        for (uint32_t i = 0; i < n && elapsed_ < 128; ++i) {
            float gain = static_cast<float>(++elapsed_) / 128;
            for (int c = 0; c < 2; ++c) {
                auto& x = stereo[2 * i + c];
                x = origin_[c] * (1 - gain) + x * gain;
            }
        }
        if (n) std::copy_n(stereo + 2 * (n - 1), 2, last_);
    }
};
}
