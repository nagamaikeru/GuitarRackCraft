// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <atomic>
#include <cstdint>
#include <limits>

namespace guitarrackcraft {
struct TimingCounters {
    std::atomic<uint64_t> sum{0}, count{0}, maximum{0};
    void add(uint64_t us) {
        sum.fetch_add(us,std::memory_order_relaxed);
        count.fetch_add(1,std::memory_order_relaxed);
        auto old=maximum.load(std::memory_order_relaxed);
        while (us>old && !maximum.compare_exchange_weak(old,us,std::memory_order_relaxed)) {}
    }
    void clear() { sum=0; count=0; maximum=0; }
    uint64_t average() const { auto n=count.load(); return n ? sum.load()/n : 0; }
};
struct MusicTelemetry {
    static constexpr uint32_t unset=std::numeric_limits<uint32_t>::max();
    TimingCounters work, vst;
    std::atomic<uint32_t> inputMin{unset}, outputMin{unset};
    std::atomic<uint64_t> deadline{0}, underrun{0}, overrun{0}, starved{0};
    std::atomic<uint64_t> inputClips{0}, outputClips{0}, vstErrors{0}, invalidOutput{0};
    std::atomic<uint64_t> clippedInputBlocks{0}, clippedOutputCallbacks{0};
    std::atomic<uint64_t> producerWaits{0}, callbackLate{0};
    std::atomic<int> scheduleNice{0};
    std::atomic<uint64_t> renderedFrames{0}, processedBlocks{0}, bypassBlocks{0}, deliveredFrames{0}, callbacks{0};
    std::atomic<float> prePluginPeak{0}, postPluginPeak{0}, pluginDifferencePeak{0}, deliveredPeak{0};
    static void markMin(std::atomic<uint32_t>& value, uint32_t frames) {
        auto old=value.load(std::memory_order_relaxed);
        while (frames<old && !value.compare_exchange_weak(old,frames,std::memory_order_relaxed)) {}
    }
    static int64_t minimum(const std::atomic<uint32_t>& value) {
        auto v=value.load(); return v==unset ? -1 : static_cast<int64_t>(v);
    }
    void clear() {
        work.clear(); vst.clear(); inputMin=unset; outputMin=unset;
        deadline=0; underrun=0; overrun=0; starved=0; inputClips=0; outputClips=0;
        vstErrors=0; invalidOutput=0; clippedInputBlocks=0; clippedOutputCallbacks=0;
        producerWaits=0; callbackLate=0;
        renderedFrames=0; processedBlocks=0; bypassBlocks=0; deliveredFrames=0; callbacks=0;
        prePluginPeak=0; postPluginPeak=0; pluginDifferencePeak=0; deliveredPeak=0;
    }
};
}
