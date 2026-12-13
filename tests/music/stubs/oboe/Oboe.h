#pragma once
// Test-only fake audio endpoint. Never linked into Android builds.
#include <cstdint>
#include <memory>
namespace oboe {
enum class Direction { Input, Output };
enum class AudioApi { AAudio, Unspecified };
enum class PerformanceMode { None, LowLatency };
enum class SharingMode { Shared, Exclusive };
enum class AudioFormat { Float };
enum class Usage { Media };
enum class Result { OK, Error };
enum class DataCallbackResult { Continue, Stop };
enum class StreamState { Uninitialized=0, Open=2, Started=4, Stopped=10, Closed=12 };
inline const char* convertToText(Result) { return "mock"; }
struct IntResult { explicit operator bool() const { return true; } int32_t value() const { return 0; } };
inline int mockRate=48000, mockDevice=0, forcedRate=0;
inline bool mockFastGranted=true;
inline PerformanceMode mockPerformance=PerformanceMode::None;
inline int32_t mockBuffer=2048;
class AudioStream {
    StreamState state=StreamState::Open;
public:
    StreamState getState() { return state; }
    AudioApi getAudioApi() { return AudioApi::AAudio; }
    SharingMode getSharingMode() { return SharingMode::Shared; }
    PerformanceMode getPerformanceMode() { return mockPerformance; }
    AudioFormat getFormat() { return AudioFormat::Float; }
    int32_t getFramesPerBurst() { return 192; }
    int32_t getChannelCount() { return 2; }
    int32_t getSampleRate() { return forcedRate ? forcedRate : mockRate; }
    int32_t getDeviceId() { return mockDevice; }
    int32_t getBufferSizeInFrames() { return mockBuffer; }
    int32_t getBufferCapacityInFrames() { return 4096; }
    int64_t getFramesWritten() { return 0; }
    int64_t getFramesRead() { return 0; }
    IntResult getXRunCount() { return {}; }
    IntResult setBufferSizeInFrames(int32_t n) { mockBuffer=n; return {}; }
    Result requestStart() { state=StreamState::Started; return Result::OK; }
    Result stop() { state=StreamState::Stopped; return Result::OK; }
    Result close() { state=StreamState::Closed; return Result::OK; }
};
class AudioStreamCallback {
public:
    virtual ~AudioStreamCallback() = default;
    virtual DataCallbackResult onAudioReady(AudioStream*, void*, int32_t)=0;
    virtual void onErrorBeforeClose(AudioStream*, Result)=0;
    virtual void onErrorAfterClose(AudioStream*, Result)=0;
};
inline AudioStream* mockStream = nullptr;
inline int mockInputOpens = 0;
class AudioStreamBuilder {
    Direction direction = Direction::Output;
public:
    AudioStreamBuilder* setDirection(Direction d) { direction=d; return this; }
    AudioStreamBuilder* setAudioApi(AudioApi) { return this; }
    AudioStreamBuilder* setPerformanceMode(PerformanceMode m) { mockPerformance=mockFastGranted ? m : PerformanceMode::None; return this; }
    AudioStreamBuilder* setSharingMode(SharingMode) { return this; }
    AudioStreamBuilder* setFormat(AudioFormat) { return this; }
    AudioStreamBuilder* setChannelCount(int32_t) { return this; }
    AudioStreamBuilder* setSampleRate(int32_t v) { mockRate=v; return this; }
    AudioStreamBuilder* setUsage(Usage) { return this; }
    AudioStreamBuilder* setCallback(AudioStreamCallback*) { return this; }
    AudioStreamBuilder* setDeviceId(int32_t v) { mockDevice=v; return this; }
    AudioStreamBuilder* setBufferCapacityInFrames(int32_t) { return this; }
    AudioStreamBuilder* setFramesPerCallback(int32_t) { return this; }
    Result openStream(std::shared_ptr<AudioStream>& s) {
        if (direction==Direction::Input) ++mockInputOpens;
        s=std::make_shared<AudioStream>(); mockStream=s.get(); return Result::OK;
    }
};
}
