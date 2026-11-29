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
    if (isRunning_ && chainRate_==rate && sampleRate_==rate && outputDeviceId_==device) return true;
    closeStreams();
    outputDeviceId_ = device;
    if (rate <= 0 || !createAudioStreams(rate)) { error_ = 2; return false; }
    if (chainRate_ != rate && recorder_.isRecording()) recorder_.stopRecording();
    if (chainRate_ != rate) {
        if (!chain_.configureMusic(rate, kMusicBlock)) {
            chainRate_ = 0;
            error_ = 3; closeStreams(); return false;
        }
        chainRate_ = rate;
    }
    sampleRate_ = static_cast<float>(rate);
    endpoint_ = outputStream_.get();
    isRunning_ = true;
    if (outputStream_->requestStart() != oboe::Result::OK) {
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
}

bool AudioEngine::isRunning() const { return isRunning_.load(); }

bool AudioEngine::beginMusic(int64_t token, int rate, int64_t startFrame, double duration, int device) {
    std::lock_guard lock(control_);
    if (rate < 8000 || rate > 384000 || startFrame < 0 || !std::isfinite(duration)) return false;
    if (!HeadphoneEq::valid(eqSpec_, rate)) { error_=4; return false; }
    quiesce();
    loaded_=false; playing_=false;
    if (!openAt(rate, device)) return false;
    token_=token;
    inputQueue_.clear(); outputQueue_.clear();
    position_=startFrame; duration_=duration;
    eof_=false; renderedEnd_=false; primed_=false; envelope_={}; error_=0;
    starvedFrames_=0;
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
    if (token!=token_ || !loaded_ || eof_ || error_==1) return -1;
    return static_cast<int>(inputQueue_.push(pcm, frames));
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
#endif
    std::array<float,kMusicBlock*2> interleaved{};
    std::array<float,kMusicBlock> l{}, r{}, outL{}, outR{}, oldL{}, oldR{};
    const float* in[2]={l.data(), r.data()};
    float* out[2]={outL.data(),outR.data()};
    const auto target = std::min<uint32_t>(12288, std::max<uint32_t>(4096,static_cast<uint32_t>(sampleRate_.load()/12)));
    for (;workerOn_; ) {
        const bool end=eof_.load();
        const uint32_t n=std::min(kMusicBlock,inputQueue_.available());
        if (!n && end) { renderedEnd_=true; break; }
        if (routeMuted_ || !n ||
            (n<kMusicBlock && !end) || outputQueue_.available()>=target) {
            std::this_thread::sleep_for(playing_ ? 1ms : 5ms); continue;
        }
        auto t=std::chrono::steady_clock::now();
        inputQueue_.pop(interleaved.data(),n);
        float inPeak=0;
        for (unsigned i=0;i<kMusicBlock;i++) {
            l[i]=i<n?interleaved[2*i]:0; r[i]=i<n?interleaved[2*i+1]:0;
            inPeak=std::max({inPeak,std::abs(l[i]),std::abs(r[i])});
        }
        if (chainBypass_ || wavBypassChain_) { outL=l; outR=r; }
        else if (!chain_.processMusic(in,out,kMusicBlock)) {
            error_=1; playing_=false;
            LOGE("VST block failed, pausing at frame %lld",static_cast<long long>(position_.load()));
            break;
        }
        std::unique_ptr<HeadphoneEq> previous;
        {
            std::unique_lock lock(eqMutex_,std::try_to_lock);
            if (lock && pendingEq_) { previous=std::move(eq_); eq_=std::move(pendingEq_); }
        }
        if (previous) { oldL=outL; oldR=outR; previous->process(oldL.data(),oldR.data()); }
        eq_->process(outL.data(),outR.data());
        float peak=0;
        for (unsigned i=0;i<n;i++) {
            if (previous) {
                float a=static_cast<float>(i+1)/kMusicBlock;
                outL[i]=oldL[i]+a*(outL[i]-oldL[i]); outR[i]=oldR[i]+a*(outR[i]-oldR[i]);
            }
            interleaved[2*i]=outL[i]; interleaved[2*i+1]=outR[i];
            peak=std::max({peak,std::abs(outL[i]),std::abs(outR[i])});
        }
        if (previous) { std::lock_guard lock(eqMutex_); retiredEq_=std::move(previous); }
        if (recorder_.isRecording()) recorder_.feedAudio(l.data(),outL.data(),outR.data(),n);
        inputPeakLevel_=inPeak; outputPeakLevel_=peak;
        if (inPeak>=1) inputClipping_=true;
        if (peak>=1) outputClipping_=true;
        cpuLoad_=std::chrono::duration<float>(std::chrono::steady_clock::now()-t).count()*sampleRate_/kMusicBlock;
        outputQueue_.push(interleaved.data(),n);
    }
}

oboe::DataCallbackResult AudioEngine::onAudioReady(oboe::AudioStream* stream,void* buffer,int32_t frames) {
    if (frames<=0) return oboe::DataCallbackResult::Continue;
    auto* dst=static_cast<float*>(buffer);
    readers_.fetch_add(1);
    if (!serving_ || !isRunning_ || endpoint_.load()!=stream || routeMuted_) {
        std::fill_n(dst,2u*frames,0.0f);
    } else {
        uint32_t got=0;
        if (playing_) {
            const bool end=renderedEnd_.load();
            if (!primed_ && (outputQueue_.available()>=std::max<uint32_t>(2*frames,2048) || end)) primed_=true;
            if (primed_) {
                got=outputQueue_.pop(dst,frames);
                position_.fetch_add(got);
                if (got<static_cast<uint32_t>(frames)) {
                    primed_=false;
                    if (end && !outputQueue_.available()) playing_=false;
                    else starvedFrames_.fetch_add(frames-got);
                }
            }
        }
        if (got) envelope_.apply(dst,got,true);
        if (got<static_cast<uint32_t>(frames)) envelope_.apply(dst+2*got,frames-got,false);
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
    envelope_={}; primed_=false;
    bool ok=openAt(static_cast<int>(sampleRate_.load()),device);
    if (ok && isRunning_) routeMuted_=false;
    return ok;
}
void AudioEngine::onErrorBeforeClose(oboe::AudioStream* s,oboe::Result error) {
    if (endpoint_==s) { routeMuted_=true; isRunning_=false; }
    LOGE("before close error=%s",oboe::convertToText(error));
}
void AudioEngine::onErrorAfterClose(oboe::AudioStream* s,oboe::Result error) {
    if (endpoint_==s) { routeMuted_=true; isRunning_=false; }
    LOGE("after close error=%s",oboe::convertToText(error));
}

bool AudioEngine::createAudioStreams(float rate) {
    oboe::AudioStreamBuilder b;
    b.setDirection(oboe::Direction::Output)->setAudioApi(oboe::AudioApi::AAudio)
     ->setPerformanceMode(oboe::PerformanceMode::None)->setSharingMode(oboe::SharingMode::Shared)
     ->setFormat(oboe::AudioFormat::Float)->setChannelCount(2)->setSampleRate(static_cast<int32_t>(rate))
     ->setUsage(oboe::Usage::Media)->setFramesPerCallback(requestedBufferFrames_)->setCallback(this);
    if (outputDeviceId_) b.setDeviceId(outputDeviceId_);
    auto result=b.openStream(outputStream_);
    if (result!=oboe::Result::OK || !outputStream_) return false;
    const auto& s=outputStream_;
    if (s->getSampleRate()!=rate || s->getChannelCount()!=2 || s->getFormat()!=oboe::AudioFormat::Float ||
        (outputDeviceId_ && s->getDeviceId()!=outputDeviceId_)) {
        LOGE("requested %.0f Hz device %d, opened %d Hz device %d",rate,outputDeviceId_,s->getSampleRate(),s->getDeviceId());
        closeStreams(); return false;
    }
    callbackFrameCount_=requestedBufferFrames_;
    s->setBufferSizeInFrames(s->getBufferCapacityInFrames());
    LOGI("opened rate=%d device=%d burst=%d capacity=%d",s->getSampleRate(),s->getDeviceId(),
         s->getFramesPerBurst(),s->getBufferCapacityInFrames());
    return true;
}

void AudioEngine::closeStreams() {
    endpoint_=nullptr; isRunning_=false;
    if (outputStream_) { outputStream_->stop(); outputStream_->close(); outputStream_.reset(); }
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
void AudioEngine::resetClipping() { inputClipping_=false; outputClipping_=false; }
}
