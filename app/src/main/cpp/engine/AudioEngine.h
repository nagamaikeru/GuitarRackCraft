/*
 * Copyright (C) 2026 Kamil Lulko <kamil.lulko@gmail.com>
 *
 * This file is part of Guitar RackCraft.
 *
 * Guitar RackCraft is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Guitar RackCraft is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Guitar RackCraft. If not, see <https://www.gnu.org/licenses/>.
 */

#ifndef GUITARRACKCRAFT_AUDIO_ENGINE_H
#define GUITARRACKCRAFT_AUDIO_ENGINE_H

#include <oboe/Oboe.h>
#include <atomic>
#include <algorithm>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#include "plugin/PluginChain.h"
#include "AudioRecorder.h"
#include "StereoFifo.h"
#include "MusicGain.h"
#include "MusicTelemetry.h"
#include <array>
#include <chrono>
#include "HeadphoneEq.h"
#include <thread>

namespace guitarrackcraft {

/**
 * Audio engine using Oboe for low-latency audio I/O.
 * Processes audio through the plugin chain in real-time.
 */
class AudioEngine : public oboe::AudioStreamCallback {
public:
    AudioEngine();
    ~AudioEngine();

    /**
     * Start audio processing.
     * @param sampleRate Desired sample rate (will use device default if not supported)
     * @return true if started successfully
     */
    bool start(float sampleRate = 48000.0f, int32_t inputDeviceId = 0,
               int32_t outputDeviceId = 0, int32_t bufferFrames = 0);

    /**
     * Stop audio processing.
     */
    void stop();

    /**
     * Check if engine is running.
     */
    bool isRunning() const;

    /**
     * Get the plugin chain (for adding/removing plugins).
     */
    PluginChain& getChain() { return chain_; }
    const PluginChain& getChain() const { return chain_; }

    /**
     * Get current sample rate.
     */
    float getSampleRate() const { return sampleRate_.load(); }

    /**
     * Get actual callback frame count (buffer size used by the audio callback).
     */
    uint32_t getCallbackFrameCount() const { return callbackFrameCount_; }

    struct StreamInfo {
        bool isAAudio = false;         // AAudio vs OpenSL ES
        bool inputExclusive = false;   // Exclusive sharing mode granted
        bool outputExclusive = false;
        bool inputLowLatency = false;  // LowLatency performance mode granted
        bool outputLowLatency = false;
        bool outputMMap = false;       // MMAP used (lowest path)
        bool outputCallback = true;    // Using data callback
        int32_t framesPerBurst = 0;    // Hardware burst size
    };

    /**
     * Get stream configuration info for the low-latency checklist.
     */
    StreamInfo getStreamInfo() const;

    /**
     * Get current latency in milliseconds.
     */
    double getLatencyMs() const;

    /**
     * Get input peak level (0.0–1.0).
     */
    float getInputLevel() const;

    /**
     * Get output peak level (0.0–1.0).
     */
    float getOutputLevel() const;

    /**
     * Get CPU load (0.0–1.0) from processing time vs buffer duration.
     */
    float getCpuLoad() const;

    /**
     * Get cumulative audio xrun (underrun/overrun) count from the output stream.
     */
    int32_t getXRunCount() const;

    /**
     * True if input has clipped (peak above full scale).
     */
    bool isInputClipping() const;

    /**
     * True if output has clipped (peak above full scale).
     */
    bool isOutputClipping() const;

    /**
     * Clear clipping indicators (call when user taps to reset).
     */
    void resetClipping();

    /**
     * Bypass chain processing (audio passthrough). Use during preset loading
     * to prevent the audio thread from processing a partially-built chain.
     */
    void setChainBypass(bool bypass) { chainBypass_.store(bypass); }
    void setWavBypassChain(bool bypass) { wavBypassChain_.store(bypass); }

    /**
     * Get the audio recorder for real-time recording of raw input and processed output.
     */
    AudioRecorder& getRecorder() { return recorder_; }

    bool beginMusic(int64_t token, int rate, int64_t startFrame, double duration, int device, int prefetchMs=100, int outputFrames=2048, bool live=false);
    int offerMusic(int64_t token, const float* stereo, uint32_t frames);
    void endMusic(int64_t token);
    void unloadWav();
    void wavPlay();
    void wavPause();
    bool isWavPlaying() const { return playing_.load(); }
    bool isWavLoaded() const { return loaded_.load(); }
    double getWavDurationSec() const { return duration_.load(); }
    double getWavPositionSec() const { return double(position_.load()) / sampleRate_.load(); }
    bool reopenRoute(int device);
    int32_t reportedDeviceId() const;
    void muteRoute() { routeMuted_.store(true); }
    bool setEq(EqSpec spec, int intendedRate);
    int error() const { return error_.load(); }
    uint32_t buffered() const { return outputQueue_.available(); }
    uint32_t sourceBuffered() const { return inputQueue_.available(); }
    uint64_t starvations() const { return telemetry_.starved.load(); }
    void setMusicGains(float inputDb, float outputDb);
    static constexpr size_t kDiagnosticFields = 69;
    std::array<int64_t,kDiagnosticFields> diagnostics() const;
    void resetDiagnostics();
    void noteCaptureOverrun() { telemetry_.overrun.fetch_add(1, std::memory_order_relaxed); }

    // Oboe AudioStreamCallback implementation
    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        int32_t numFrames) override;

    void onErrorBeforeClose(oboe::AudioStream* oboeStream, oboe::Result error) override;
    void onErrorAfterClose(oboe::AudioStream* oboeStream, oboe::Result error) override;

private:
    mutable std::recursive_mutex control_;
    std::shared_ptr<oboe::AudioStream> outputStream_;
    std::atomic<oboe::AudioStream*> endpoint_{nullptr};
    PluginChain chain_;
    std::atomic<float> sampleRate_;
    int32_t outputDeviceId_ = 0, requestedBufferFrames_ = 1024;
    std::atomic<uint32_t> callbackFrameCount_{1024};
    std::atomic<bool> isRunning_, chainBypass_{false}, wavBypassChain_{false};
    std::atomic<float> inputPeakLevel_{0}, outputPeakLevel_{0}, cpuLoad_{0};
    std::atomic<bool> inputClipping_{false}, outputClipping_{false};
    std::atomic<bool> routeMuted_{false}, serving_{false}, workerOn_{false};
    std::atomic<unsigned> readers_{0};
    static constexpr uint32_t kQueueCapacity = 524288;
    StereoFifo<kQueueCapacity> inputQueue_, outputQueue_;
    uint32_t sourceLimit_ = 32768;
    uint32_t primeTarget_ = 2048, renderTarget_ = 8192;
    int outputBufferRequest_ = 2048;
    bool headTrackingProfile_ = false, openedHeadTrackingProfile_ = false;
    bool headTrackingSharedRetry_ = false;
    std::atomic<int> actualLowLatency_{0}, actualBurst_{0};
    std::atomic<uint32_t> headTrackingQueueFloor_{0};
    uint32_t effectiveRenderTarget() const {
        return headTrackingProfile_ ? std::max(renderTarget_,headTrackingQueueFloor_.load(std::memory_order_relaxed)) : renderTarget_;
    }
    std::atomic<int> streamRate_{0}, hardwareRate_{0}, androidCapacity_{0}, androidBuffer_{0}, vstRate_{0};
    std::atomic<uint32_t> warmupFrames_{2048};
    std::atomic<float> inputGain_{1}, outputGain_{1};
    SmoothGain inRamp_, outRamp_;
    MusicTelemetry telemetry_;
    // Lifetime output diagnostics survive resetDiagnostics and unloading a source.
    std::atomic<int> lastOpenResult_{-9999}, lastStartResult_{-9999};
    std::atomic<int> reusedOutput_{-1}, stateAtReuse_{-1}, stateBeforeClose_{-1};
    std::atomic<int> lastErrorBefore_{-9999}, lastErrorAfter_{-9999}, offerReject_{0};
    std::atomic<uint64_t> streamGeneration_{0}, streamErrors_{0}, lifetimeCallbacks_{0}, callbacksAtOpen_{0};
    std::atomic<int64_t> lastCallbackMs_{-1};
    std::atomic<int> xRunBaseline_{0};
    std::chrono::steady_clock::time_point lastCallback_{};
    int32_t lastCallbackFrames_=0;
    bool startedOutput_=false;
    OutputEnvelope envelope_;
    std::thread worker_;
    std::atomic<bool> playing_{false}, loaded_{false}, eof_{false}, renderedEnd_{false};
    std::atomic<int64_t> position_{0};
    std::atomic<double> duration_{0};
    std::atomic<int> error_{0};
    int64_t token_ = 0;
    int chainRate_ = 0;
    bool primed_ = false;
    EqSpec eqSpec_;
    std::unique_ptr<HeadphoneEq> eq_, pendingEq_, retiredEq_;
    std::mutex eqMutex_;
    void render();
    void quiesce();
    bool openAt(int rate, int device);
    AudioRecorder recorder_;

    bool createAudioStreams(float sampleRate);
    void closeStreams();

};

} // namespace guitarrackcraft

#endif // GUITARRACKCRAFT_AUDIO_ENGINE_H
