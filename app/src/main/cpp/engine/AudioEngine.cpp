// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Kamil Lulko and contributors
#include "AudioEngine.h"
#include <oboe/OboeExtensions.h>
#include <android/log.h>
#include <chrono>
#include <thread>
#ifdef __ANDROID__
#include <sys/resource.h>
#endif
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "MusicEngine", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "MusicEngine", __VA_ARGS__)

namespace guitarrackcraft {
using namespace std::chrono_literals;

template<class Stream> static auto hardwareRate(const Stream& stream, int)
    -> decltype(stream.getHardwareSampleRate()) { return stream.getHardwareSampleRate(); }
template<class Stream> static int hardwareRate(const Stream&, long) { return 0; }

static uint64_t micros(std::chrono::steady_clock::duration t) {
    return std::chrono::duration_cast<std::chrono::microseconds>(t).count();
}
AudioEngine::AudioEngine() : sampleRate_(48000), isRunning_(false) {}
AudioEngine::~AudioEngine() { stop(); }

bool AudioEngine::start(float rate, int32_t, int32_t device, int32_t buffer) {
    std::lock_guard lock(control_);
    if (isRunning_) return true;
    requestedBufferFrames_ = buffer > 0 && buffer <= 512 ? 512 : 1024;
    // A newly created rack can open before the first file is selected.
    if (loaded_) rate = sampleRate_;
    return openAt(static_cast<int>(rate), device);
}

bool AudioEngine::openAt(int rate, int device) {
    reusedOutput_=0; stateAtReuse_=-1;
    if (!headTrackingProfile_ && !openedHeadTrackingProfile_ && isRunning_ && chainRate_==rate && sampleRate_==rate && outputDeviceId_==device &&
        androidCapacity_>=outputBufferRequest_ && outputStream_ &&
        (!device || outputStream_->getDeviceId()==device)) {
        reusedOutput_=1;
        stateAtReuse_=static_cast<int>(outputStream_->getState());
        outputStream_->setBufferSizeInFrames(outputBufferRequest_);
        androidBuffer_=outputStream_->getBufferSizeInFrames();
        return true;
    }
    closeStreams();
    lastOpenResult_=-9999; lastStartResult_=-9999;
    outputDeviceId_ = device;
    if (rate <= 0 || !createAudioStreams(rate)) { error_ = 2; return false; }
    if (chainRate_ != rate && recorder_.isRecording()) recorder_.stopRecording();
    if (chainRate_ != rate) {
        if (!chain_.configureMusic(rate, kMusicBlock)) {
            chainRate_ = 0;
            error_ = 3; closeStreams(); return false;
        }
        chainRate_ = rate;
        vstRate_=rate;
    }
    sampleRate_ = static_cast<float>(rate);
    endpoint_ = outputStream_.get();
    isRunning_ = true;
    const auto startResult=outputStream_->requestStart();
    lastStartResult_=static_cast<int>(startResult);
    if (startResult != oboe::Result::OK) {
        error_ = 2; closeStreams(); return false;
    }
    error_ = 0;
    return true;
}

void AudioEngine::quiesce() {
    serving_ = false;
    workerOn_ = false;
    if (worker_.joinable()) worker_.join();
    while (readers_.load() != 0) std::this_thread::yield();
}

void AudioEngine::stop() {
    std::lock_guard lock(control_);
    quiesce();
    playing_ = false;
    closeStreams();
    if (recorder_.isRecording()) recorder_.stopRecording();
    chain_.deactivate();
    chainRate_ = 0;
    vstRate_=0;
}

bool AudioEngine::isRunning() const { return isRunning_.load(); }

bool AudioEngine::beginMusic(int64_t token, int rate, int64_t startFrame, double duration, int device, int prefetchMs, int outputFrames, bool live) {
    std::lock_guard lock(control_);
    if (rate < 8000 || rate > 384000 || startFrame < 0 || !std::isfinite(duration)) return false;
    if (!HeadphoneEq::valid(eqSpec_, rate)) { error_=4; return false; }
    quiesce();
    loaded_=false; playing_=false;
    // 513 requests standard shared AAudio on a Bluetooth recovery attempt only.
    headTrackingSharedRetry_ = live && outputFrames == 513;
    headTrackingProfile_ = outputFrames == 512 || headTrackingSharedRetry_;
    headTrackingQueueFloor_=0;
    outputBufferRequest_=std::clamp(outputFrames, 1024, 8192);
    prefetchMs=std::clamp(prefetchMs, 20, live ? 250 : 1000);
    primeTarget_=static_cast<uint32_t>(int64_t(rate)*prefetchMs/1000);
    renderTarget_=primeTarget_+std::max<uint32_t>(2048,primeTarget_/4);
    sourceLimit_=std::min(kQueueCapacity, std::max<uint32_t>(2048,
        live ? static_cast<uint32_t>(int64_t(rate)*std::max(prefetchMs/2,25)/1000) : primeTarget_+8192));
    warmupFrames_=primeTarget_;
    if (!openAt(rate, device)) return false;
    if (headTrackingProfile_) {
        // Only post-DSP PCM determines how long the old head pose remains audible.
        // Maintain at most two blocks ahead on ordinary low-latency endpoints;
        // keep a conservative margin on a non-fast or large-burst endpoint.
        const uint32_t burst = std::max(1, actualBurst_.load());
        const uint32_t quantum = actualLowLatency_ ? burst : std::max<uint32_t>(burst,512);
        primeTarget_ = std::max<uint32_t>(512, quantum);
        renderTarget_ = std::max<uint32_t>(1024, 2*quantum);
        if (!actualLowLatency_) renderTarget_ = std::max<uint32_t>(2048,renderTarget_);
        warmupFrames_=primeTarget_;
        // Preserve producer-side buffering. It contains unrotated PCM.
        if (!live) sourceLimit_=std::max<uint32_t>(sourceLimit_,8192);
    }
    token_=token;
    offerReject_=0;
    inputQueue_.clear(); outputQueue_.clear();
    position_=startFrame; duration_=duration;
    eof_=false; renderedEnd_=false; primed_=false; envelope_={}; error_=0;
    startedOutput_=false;
    lastCallback_={};
    inRamp_.reset(inputGain_.load());
    outRamp_.reset(outputGain_.load());
    resetDiagnostics();
    eq_=std::make_unique<HeadphoneEq>(eqSpec_,rate);
    pendingEq_.reset(); retiredEq_.reset();
    loaded_=true; routeMuted_=false; serving_=true;
    workerOn_=true; worker_=std::thread(&AudioEngine::render,this);
    LOGI("input rate=%d route=%d position=%lld duration=%.3f",rate,device,
         static_cast<long long>(startFrame),duration);
    return true;
}

int AudioEngine::offerMusic(int64_t token, const float* pcm, uint32_t frames) {
    std::lock_guard lock(control_);
    if (token!=token_ || !loaded_ || eof_ || error_==1) {
        offerReject_=token!=token_ ? 1 : !loaded_ ? 2 : eof_ ? 3 : 4;
        return -1;
    }
    const auto room=sourceLimit_-std::min(sourceLimit_,inputQueue_.available());
    if (!room && frames) telemetry_.producerWaits.fetch_add(1,std::memory_order_relaxed);
    return static_cast<int>(inputQueue_.push(pcm, std::min(frames,room)));
}
void AudioEngine::endMusic(int64_t token) {
    std::lock_guard lock(control_); if (token==token_) eof_=true;
}
void AudioEngine::unloadWav() {
    std::lock_guard lock(control_);
    quiesce(); ++token_;
    loaded_=false; playing_=false; position_=0; duration_=0;
    outputQueue_.clear(); inputQueue_.clear();
}
void AudioEngine::wavPlay() { if (loaded_ && !routeMuted_ && !error_) playing_=true; }
void AudioEngine::wavPause() { playing_=false; }

bool AudioEngine::setEq(EqSpec spec, int intendedRate) {
    std::lock_guard lock(control_);
    if (!HeadphoneEq::valid(spec,intendedRate)) return false;
    if (intendedRate!=static_cast<int>(sampleRate_.load())) { eqSpec_=std::move(spec); return true; }
    auto next=std::make_unique<HeadphoneEq>(spec,static_cast<int>(sampleRate_.load()));
    std::lock_guard publish(eqMutex_);
    eqSpec_=std::move(spec);
    retiredEq_.reset();
    pendingEq_=std::move(next);
    return true;
}

void AudioEngine::render() {
#ifdef __ANDROID__
    setpriority(PRIO_PROCESS,0,-12);
    telemetry_.scheduleNice=getpriority(PRIO_PROCESS,0);
#endif
    std::array<float,kMusicBlock*2> interleaved{};
    std::array<float,kMusicBlock> l{}, r{}, outL{}, outR{}, oldL{}, oldR{};
    const float* in[2]={l.data(), r.data()};
    float* out[2]={outL.data(),outR.data()};
    const float sampleRate=sampleRate_.load();
    const auto rampFrames=static_cast<uint32_t>(sampleRate/100); // 10 ms at the current rate.
    const auto budgetUs=static_cast<uint64_t>(kMusicBlock*1000000.0/sampleRate);
    for (;workerOn_; ) {
        const bool end=eof_.load();
        const auto sourceAvailable=inputQueue_.available();
        const uint32_t n=std::min(kMusicBlock,sourceAvailable);
        if (!n && end) { renderedEnd_=true; break; }
        if (routeMuted_ || !n ||
            (n<kMusicBlock && !end) || outputQueue_.available()>=effectiveRenderTarget()) {
            // Finish a whole VST block; occupancy may exceed target by <512 frames.
            // A hard cap here can deadlock re-priming with a fractional callback remainder.
            std::this_thread::sleep_for(playing_ ? 1ms : 5ms); continue;
        }
        auto t=std::chrono::steady_clock::now();
        inputQueue_.pop(interleaved.data(),n);
        if (playing_) MusicTelemetry::markMin(telemetry_.inputMin,sourceAvailable-n);
        float inPeak=0;
        uint32_t inputOvers=0;
        inRamp_.retarget(inputGain_.load(std::memory_order_relaxed),rampFrames);
        for (unsigned i=0;i<kMusicBlock;i++) {
            const float gain=inRamp_.next();
            l[i]=i<n ? interleaved[2*i]*gain : 0;
            r[i]=i<n ? interleaved[2*i+1]*gain : 0;
            const auto left=std::abs(l[i]), right=std::abs(r[i]);
            inPeak=std::max({inPeak,left,right});
            inputOvers+=(left>1)+(right>1);
        }
        inputPeakLevel_=inPeak;
        telemetry_.prePluginPeak.store(inPeak,std::memory_order_relaxed);
        if (inputOvers) {
            inputClipping_=true;
            telemetry_.inputClips.fetch_add(inputOvers,std::memory_order_relaxed);
            telemetry_.clippedInputBlocks.fetch_add(1,std::memory_order_relaxed);
        }
        if (chainBypass_ || wavBypassChain_) {
            outL=l; outR=r;
            telemetry_.bypassBlocks.fetch_add(1,std::memory_order_relaxed);
        }
        else {
            const auto vstStart=std::chrono::steady_clock::now();
            const bool ok=chain_.processMusic(in,out,kMusicBlock);
            telemetry_.vst.add(micros(std::chrono::steady_clock::now()-vstStart));
            if (!ok) {
                telemetry_.vstErrors.fetch_add(1,std::memory_order_relaxed);
                error_=1; playing_=false;
                LOGE("VST block failed, pausing at frame %lld",static_cast<long long>(position_.load()));
                break;
            }
        }
        float postPeak=0, difference=0;
        for (uint32_t i=0;i<n;i++) {
            if (std::isfinite(outL[i])) { postPeak=std::max(postPeak,std::abs(outL[i])); difference=std::max(difference,std::abs(outL[i]-l[i])); }
            if (std::isfinite(outR[i])) { postPeak=std::max(postPeak,std::abs(outR[i])); difference=std::max(difference,std::abs(outR[i]-r[i])); }
        }
        telemetry_.postPluginPeak.store(postPeak,std::memory_order_relaxed);
        telemetry_.pluginDifferencePeak.store(difference,std::memory_order_relaxed);
        telemetry_.processedBlocks.store(telemetry_.vst.count.load(std::memory_order_relaxed),std::memory_order_relaxed);
        telemetry_.renderedFrames.fetch_add(n,std::memory_order_relaxed);
        std::unique_ptr<HeadphoneEq> previous;
        {
            std::unique_lock lock(eqMutex_,std::try_to_lock);
            if (lock && pendingEq_) { previous=std::move(eq_); eq_=std::move(pendingEq_); }
        }
        if (previous) { oldL=outL; oldR=outR; previous->process(oldL.data(),oldR.data()); }
        eq_->process(outL.data(),outR.data());
        for (unsigned i=0;i<n;i++) {
            if (previous) {
                float a=static_cast<float>(i+1)/kMusicBlock;
                outL[i]=oldL[i]+a*(outL[i]-oldL[i]); outR[i]=oldR[i]+a*(outR[i]-oldR[i]);
            }
            interleaved[2*i]=outL[i]; interleaved[2*i+1]=outR[i];
        }
        if (previous) { std::lock_guard lock(eqMutex_); retiredEq_=std::move(previous); }
        if (recorder_.isRecording()) recorder_.feedAudio(l.data(),outL.data(),outR.data(),n);
        const auto renderUs=micros(std::chrono::steady_clock::now()-t);
        telemetry_.work.add(renderUs);
        if (renderUs>budgetUs) telemetry_.deadline.fetch_add(1,std::memory_order_relaxed);
        cpuLoad_=static_cast<float>(renderUs)/budgetUs;
        outputQueue_.push(interleaved.data(),n);
    }
}

oboe::DataCallbackResult AudioEngine::onAudioReady(oboe::AudioStream* stream,void* buffer,int32_t frames) {
    if (frames<=0) return oboe::DataCallbackResult::Continue;
    auto* dst=static_cast<float*>(buffer);
    telemetry_.callbacks.fetch_add(1,std::memory_order_relaxed);
    lifetimeCallbacks_.fetch_add(1,std::memory_order_relaxed);
    lastCallbackMs_.store(std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count(),std::memory_order_relaxed);
    readers_.fetch_add(1);
    if (!serving_ || !isRunning_ || endpoint_.load()!=stream || routeMuted_) {
        std::fill_n(dst,2u*frames,0.0f);
        telemetry_.deliveredPeak.store(0,std::memory_order_relaxed);
    } else {
        uint32_t got=0;
        if (playing_) {
            const auto now=std::chrono::steady_clock::now();
            const auto rate=static_cast<uint32_t>(sampleRate_.load(std::memory_order_relaxed));
            if (lastCallbackFrames_>0 && startedOutput_) {
                const auto period=static_cast<uint64_t>(lastCallbackFrames_)*1000000/rate;
                if (micros(now-lastCallback_)>period+std::max<uint64_t>(period/2,2000))
                    telemetry_.callbackLate.fetch_add(1,std::memory_order_relaxed);
            }
            lastCallback_=now;
            lastCallbackFrames_=frames;
            const bool end=renderedEnd_.load();
            if (headTrackingProfile_) {
                // Real callback sizes can exceed the nominal hardware burst, especially
                // after a route change. Grow the queue target before re-priming.
                const uint32_t need=static_cast<uint32_t>(frames)+kMusicBlock;
                auto floor=headTrackingQueueFloor_.load(std::memory_order_relaxed);
                while(need>floor && !headTrackingQueueFloor_.compare_exchange_weak(floor,need,std::memory_order_relaxed)) {}
            }
            const auto available=outputQueue_.available();
            if (startedOutput_ && !end) MusicTelemetry::markMin(telemetry_.outputMin,available);
            if (primed_ && !end && available<static_cast<uint32_t>(frames)) {
                primed_=false;
                telemetry_.underrun.fetch_add(1,std::memory_order_relaxed);
            }
            if (!primed_ && (available>=std::max(primeTarget_,static_cast<uint32_t>(frames)) || end))
                primed_=true;
            if (primed_) {
                got=outputQueue_.pop(dst,frames);
                position_.fetch_add(got);
                startedOutput_=startedOutput_ || got!=0;
                if (end && !outputQueue_.available()) playing_=false;
            }
            if (startedOutput_ && !end && got<static_cast<uint32_t>(frames))
                telemetry_.starved.fetch_add(frames-got,std::memory_order_relaxed);
            outRamp_.retarget(outputGain_.load(std::memory_order_relaxed),rate/100);
            float peak=0;
            uint32_t outputOvers=0, invalid=0;
            for (uint32_t i=0;i<got;i++) {
                const float gain=outRamp_.next();
                for (uint32_t ch=0;ch<2;ch++) {
                    float& sample=dst[2*i+ch];
                    const float scaled=sample*gain;
                    if (!std::isfinite(scaled)) { sample=0; ++invalid; continue; }
                    const float magnitude=std::abs(scaled);
                    peak=std::max(peak,magnitude);
                    outputOvers+=magnitude>1;
                    sample=std::clamp(scaled,-1.0f,1.0f);
                }
            }
            outputPeakLevel_=peak;
            if (outputOvers) {
                outputClipping_=true;
                telemetry_.outputClips.fetch_add(outputOvers,std::memory_order_relaxed);
                telemetry_.clippedOutputCallbacks.fetch_add(1,std::memory_order_relaxed);
            }
            if (invalid) telemetry_.invalidOutput.fetch_add(invalid,std::memory_order_relaxed);
        } else {
            lastCallbackFrames_=0; outputPeakLevel_=0;
        }
        if (got) envelope_.apply(dst,got,true);
        if (got<static_cast<uint32_t>(frames)) envelope_.apply(dst+2*got,frames-got,false);
        float delivered=0;
        for (uint32_t i=0;i<2u*static_cast<uint32_t>(frames);i++)
            if (std::isfinite(dst[i])) delivered=std::max(delivered,std::abs(dst[i]));
        telemetry_.deliveredPeak.store(delivered,std::memory_order_relaxed);
        telemetry_.deliveredFrames.fetch_add(got,std::memory_order_relaxed);
    }
    readers_.fetch_sub(1);
    return oboe::DataCallbackResult::Continue;
}

bool AudioEngine::reopenRoute(int device) {
    std::lock_guard lock(control_);
    routeMuted_=true;
    // Close on the control thread. Leave both queues and the Wine chain alive.
    closeStreams();
    while (readers_.load() != 0) std::this_thread::yield();
    envelope_={}; primed_=false; startedOutput_=false; lastCallbackFrames_=0;
    bool ok=openAt(static_cast<int>(sampleRate_.load()),device);
    if (ok && isRunning_) routeMuted_=false;
    return ok;
}
void AudioEngine::onErrorBeforeClose(oboe::AudioStream* s,oboe::Result error) {
    if (endpoint_==s) {
        lastErrorBefore_=static_cast<int>(error); streamErrors_.fetch_add(1,std::memory_order_relaxed);
        routeMuted_=true; isRunning_=false;
    }
    LOGE("before close error=%s",oboe::convertToText(error));
}
void AudioEngine::onErrorAfterClose(oboe::AudioStream* s,oboe::Result error) {
    if (endpoint_==s) {
        lastErrorAfter_=static_cast<int>(error);
        routeMuted_=true; isRunning_=false;
    }
    LOGE("after close error=%s",oboe::convertToText(error));
}

bool AudioEngine::createAudioStreams(float rate) {
    // Request a fast shared endpoint first. Exclusive can conflict with
    // the existing capture/output route; do not change that routing policy.
    auto open = [&](bool fast) {
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Output)->setAudioApi(oboe::AudioApi::AAudio)
         ->setPerformanceMode(fast ? oboe::PerformanceMode::LowLatency : oboe::PerformanceMode::None)
         ->setSharingMode(oboe::SharingMode::Shared)
         ->setFormat(oboe::AudioFormat::Float)->setChannelCount(2)->setSampleRate(static_cast<int32_t>(rate))
         ->setUsage(oboe::Usage::Media)->setCallback(this);
        if (!fast) b.setBufferCapacityInFrames(outputBufferRequest_)->setFramesPerCallback(
            headTrackingProfile_ ? 512 : requestedBufferFrames_);
        if (outputDeviceId_) b.setDeviceId(outputDeviceId_);
        auto result=b.openStream(outputStream_);
        lastOpenResult_=static_cast<int>(result);
        if (result!=oboe::Result::OK || !outputStream_) { closeStreams(); return false; }
        if (outputStream_->getSampleRate()!=rate || outputStream_->getChannelCount()!=2 ||
            outputStream_->getFormat()!=oboe::AudioFormat::Float ||
            (outputDeviceId_ && outputStream_->getDeviceId()!=outputDeviceId_)) {
            closeStreams(); return false;
        }
        if (fast && outputStream_->getPerformanceMode()!=oboe::PerformanceMode::LowLatency) {
            closeStreams(); return false;
        }
        return true;
    };
    const bool fast = headTrackingProfile_ && !headTrackingSharedRetry_ && open(true);
    if (!fast && !open(false)) return false;
    openedHeadTrackingProfile_=headTrackingProfile_;
    actualLowLatency_=fast ? 1 : 0;
    actualBurst_=outputStream_->getFramesPerBurst();
    if(headTrackingProfile_) {
        const auto need=std::max<uint32_t>(fast ? 1024 : 2048,2*std::max(1,actualBurst_.load()));
        auto floor=headTrackingQueueFloor_.load(std::memory_order_relaxed);
        while(need>floor && !headTrackingQueueFloor_.compare_exchange_weak(floor,need,std::memory_order_relaxed)) {}
    }
    streamGeneration_.fetch_add(1,std::memory_order_relaxed);
    callbacksAtOpen_=lifetimeCallbacks_.load(std::memory_order_relaxed);
    const auto& s=outputStream_;
    if (s->getSampleRate()!=rate || s->getChannelCount()!=2 || s->getFormat()!=oboe::AudioFormat::Float ||
        (outputDeviceId_ && s->getDeviceId()!=outputDeviceId_)) {
        LOGE("requested %.0f Hz device %d, opened %d Hz device %d",rate,outputDeviceId_,s->getSampleRate(),s->getDeviceId());
        closeStreams(); return false;
    }
    callbackFrameCount_=fast ? std::max(1,s->getFramesPerBurst()) : headTrackingProfile_ ? 512 : requestedBufferFrames_;
    s->setBufferSizeInFrames(fast ? std::max(1,s->getFramesPerBurst())*2 : outputBufferRequest_);
    streamRate_=s->getSampleRate();
    hardwareRate_=hardwareRate(*s,0);
    androidCapacity_=s->getBufferCapacityInFrames();
    androidBuffer_=s->getBufferSizeInFrames();
    xRunBaseline_=0;
    LOGI("opened rate=%d device=%d burst=%d capacity=%d",s->getSampleRate(),s->getDeviceId(),
         s->getFramesPerBurst(),s->getBufferCapacityInFrames());
    return true;
}

void AudioEngine::closeStreams() {
    endpoint_=nullptr; isRunning_=false; streamRate_=0; hardwareRate_=0; androidCapacity_=0; androidBuffer_=0;
    actualLowLatency_=0; actualBurst_=0; openedHeadTrackingProfile_=false;
    if (outputStream_) {
        stateBeforeClose_=static_cast<int>(outputStream_->getState());
        outputStream_->stop(); outputStream_->close(); outputStream_.reset();
    }
}
AudioEngine::StreamInfo AudioEngine::getStreamInfo() const {
    std::lock_guard lock(control_);
    StreamInfo info;
    if (outputStream_) {
        info.isAAudio=outputStream_->getAudioApi()==oboe::AudioApi::AAudio;
        info.outputLowLatency=outputStream_->getPerformanceMode()==oboe::PerformanceMode::LowLatency;
        info.framesPerBurst=outputStream_->getFramesPerBurst();
    }
    return info;
}
int32_t AudioEngine::reportedDeviceId() const {
    std::unique_lock lock(control_, std::try_to_lock);
    if (!lock || !outputStream_ || !isRunning_) return -1;
    return outputStream_->getDeviceId();
}
double AudioEngine::getLatencyMs() const {
    std::unique_lock lock(control_, std::try_to_lock);
    if (!lock) return 0;
    return outputStream_ ? 1000.0*(outputStream_->getBufferSizeInFrames()+outputQueue_.available())/sampleRate_ : 0;
}
int32_t AudioEngine::getXRunCount() const {
    std::unique_lock lock(control_, std::try_to_lock);
    if (!lock || !outputStream_) return 0;
    auto v=outputStream_->getXRunCount();
    return v ? v.value() : 0;
}
float AudioEngine::getInputLevel() const { return inputPeakLevel_; }
float AudioEngine::getOutputLevel() const { return outputPeakLevel_; }
float AudioEngine::getCpuLoad() const { return cpuLoad_; }
bool AudioEngine::isInputClipping() const { return inputClipping_; }
bool AudioEngine::isOutputClipping() const { return outputClipping_; }
void AudioEngine::setMusicGains(float inputDb,float outputDb) {
    if (std::isfinite(inputDb)) inputGain_=SmoothGain::fromDb(std::clamp(inputDb,-30.0f,12.0f));
    if (std::isfinite(outputDb)) outputGain_=SmoothGain::fromDb(std::clamp(outputDb,-30.0f,12.0f));
}

std::array<int64_t,AudioEngine::kDiagnosticFields> AudioEngine::diagnostics() const {
    const int rate=static_cast<int>(sampleRate_.load());
    // Never wait for the control lock while collecting an error snapshot.
    std::unique_lock lock(control_,std::try_to_lock);
    const int state=!lock ? -2 : outputStream_ ? static_cast<int>(outputStream_->getState()) : -1;
    const int64_t sourceLimit=lock ? static_cast<int64_t>(sourceLimit_) : -1;
    const int64_t renderTarget=lock ? static_cast<int64_t>(effectiveRenderTarget()) : -1;
    const auto last=lastCallbackMs_.load(std::memory_order_relaxed);
    const auto now=std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
    const int64_t callbackAge=last<0 ? -1 : std::max<int64_t>(0,now-last);
    const auto& t=telemetry_;
    const auto peakMicro=[](float v)->int64_t {
        return std::isfinite(v) ? static_cast<int64_t>(std::clamp(v,0.0f,1000000.0f)*1000000.0) : -1;
    };
    return {
        rate, vstRate_, streamRate_, hardwareRate_, kMusicBlock, androidCapacity_, androidBuffer_,
        inputQueue_.available(), outputQueue_.available(), MusicTelemetry::minimum(t.inputMin),
        MusicTelemetry::minimum(t.outputMin), static_cast<int64_t>(t.work.average()),
        static_cast<int64_t>(t.work.maximum.load()), static_cast<int64_t>(t.vst.average()),
        static_cast<int64_t>(t.vst.maximum.load()), static_cast<int64_t>(t.deadline.load()),
        std::max(0,getXRunCount()-xRunBaseline_.load()), static_cast<int64_t>(t.underrun.load()),
        static_cast<int64_t>(t.overrun.load()), static_cast<int64_t>(t.starved.load()),
        static_cast<int64_t>(t.inputClips.load()), static_cast<int64_t>(t.outputClips.load()),
        static_cast<int64_t>(t.vstErrors.load()), static_cast<int64_t>(t.invalidOutput.load()),
        static_cast<int64_t>(t.producerWaits.load()), static_cast<int64_t>(t.callbackLate.load()),
        warmupFrames_, error_, t.scheduleNice, kQueueCapacity,
        static_cast<int64_t>(t.clippedInputBlocks.load()), static_cast<int64_t>(t.clippedOutputCallbacks.load()),
        chainBypass_.load(), wavBypassChain_.load(), playing_.load(), routeMuted_.load(), loaded_.load(),
        static_cast<int64_t>(t.renderedFrames.load()), static_cast<int64_t>(t.processedBlocks.load()),
        static_cast<int64_t>(t.bypassBlocks.load()), static_cast<int64_t>(t.deliveredFrames.load()),
        peakMicro(t.prePluginPeak.load()), peakMicro(t.postPluginPeak.load()), peakMicro(t.deliveredPeak.load()),
        peakMicro(t.pluginDifferencePeak.load()), static_cast<int64_t>(t.callbacks.load()),
        state, reusedOutput_, stateAtReuse_, lastOpenResult_, lastStartResult_,
        static_cast<int64_t>(streamGeneration_.load()), lastErrorBefore_, lastErrorAfter_,
        static_cast<int64_t>(streamErrors_.load()), static_cast<int64_t>(lifetimeCallbacks_.load()), callbackAge,
        isRunning_.load(), serving_.load(), workerOn_.load(), sourceLimit, renderTarget, offerReject_,
        stateBeforeClose_, static_cast<int64_t>(callbacksAtOpen_.load()),
        lock ? static_cast<int64_t>(headTrackingProfile_) : -1, actualLowLatency_, actualBurst_, callbackFrameCount_
    };
}
void AudioEngine::resetDiagnostics() {
    telemetry_.clear();
    xRunBaseline_=getXRunCount();
    resetClipping();
}
void AudioEngine::resetClipping() { inputClipping_=false; outputClipping_=false; }
}
