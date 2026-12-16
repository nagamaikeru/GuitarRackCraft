// SPDX-License-Identifier: GPL-3.0-or-later
#include "engine/AudioEngine.h"
#include <cassert>
#include <chrono>
#include <iostream>
#include <thread>
using namespace guitarrackcraft;

class Gain : public IPlugin {
public:
    int rate=0, configurations=0;
    void activate(float r,uint32_t n) override { assert(n==512); rate=r; configurations++; }
    void deactivate() override {}
    void process(const float* const* in,float* const* out,uint32_t n) override {
        for(uint32_t i=0;i<n;i++) { out[0][i]=in[0][i]/2; out[1][i]=in[1][i]/2; }
    }
    PluginInfo getInfo() const override { return {}; }
    void setParameter(uint32_t,float) override {}
    float getParameter(uint32_t) const override { return 0; }
    uint32_t getNumInputPorts() const override { return 2; }
    uint32_t getNumOutputPorts() const override { return 2; }
};
int main() {
    AudioEngine e;
    assert(e.start());
    auto gain=std::make_unique<Gain>(); auto* g=gain.get(); e.getChain().addPlugin(std::move(gain));
    for(int rate : {44100,48000,88200,96000,176400,192000}) {
        assert(e.beginMusic(rate,rate,0,2000.0/rate,7));
        assert(g->rate==rate && oboe::mockInputOpens==0);
        std::vector<float> src(4000);
        for(int i=0;i<2000;i++) src[2*i+(i>=1000)]=0.5f;
        assert(e.offerMusic(rate-1,src.data(),1)==-1);
        assert(e.offerMusic(rate,src.data(),2000)==2000); e.endMusic(rate);
        for(unsigned i=0;e.buffered()<2000 && i<2000;i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        assert(e.buffered()==2000);
        float out[512]{};
        e.wavPlay();
        for(int i=0;e.getWavPositionSec()==0 && i<2000;i++) {
            e.onAudioReady(oboe::mockStream,out,256);
            if(e.getWavPositionSec()==0) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        assert(out[510]==.25f && out[511]==0);
        const auto position=e.getWavPositionSec(); auto configs=g->configurations;
        e.muteRoute();
        e.onAudioReady(oboe::mockStream,out,256);
        assert(out[510]==0 && e.getWavPositionSec()==position);
        assert(e.reopenRoute(8) && e.getWavPositionSec()==position && g->configurations==configs);
        assert(e.reportedDeviceId()==8);
        // Simulate a changed endpoint ID while the stream still reports running.
        oboe::mockDevice=9;
        assert(e.reportedDeviceId()==9);
        assert(e.reopenRoute(8) && e.reportedDeviceId()==8);
        for(int i=0;i<4;i++) e.onAudioReady(oboe::mockStream,out,256);
        assert(out[510]==0 && out[511]==.25f);
        for(int i=0;i<5;i++) e.onAudioReady(oboe::mockStream,out,256);
        assert(!e.isWavPlaying() && e.getWavPositionSec()==2000.0/rate);
    }
    // Keep the incomplete callback in the FIFO through an underrun and refill,
    // with no change in source position until another whole callback can play.
    assert(e.beginMusic(20,48000,0,1,7,20,4096));
    e.setWavBypassChain(true);
    std::array<float,2048> input{};
    for(size_t i=0;i<input.size()/2;i++) { input[2*i]=0.75f; input[2*i+1]=-0.5f; }
    assert(e.offerMusic(20,input.data(),1024)==1024);
    for(int i=0;e.buffered()<1024 && i<2000;i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    assert(e.buffered()==1024);
    e.wavPlay();
    std::array<float,800> pcm{};
    e.onAudioReady(oboe::mockStream,pcm.data(),400);
    e.onAudioReady(oboe::mockStream,pcm.data(),400);
    e.onAudioReady(oboe::mockStream,pcm.data(),400);
    assert(e.getWavPositionSec()==800.0/48000 && e.buffered()==224);
    assert(e.diagnostics()[17]==1 && e.starvations()==400);
    assert(e.offerMusic(20,input.data(),1024)==1024);
    for(int i=0;e.buffered()<1248 && i<2000;i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    e.setMusicGains(0,12);
    e.onAudioReady(oboe::mockStream,pcm.data(),400);
    assert(e.getWavPositionSec()==1200.0/48000 && pcm[798]==1 && pcm[799]==-1);
    assert(!e.isInputClipping() && e.isOutputClipping());
    e.resetDiagnostics();
    assert(e.starvations()==0 && !e.isOutputClipping());
    // Record a stopped but cached endpoint without changing routing behavior.
    auto before=e.diagnostics();
    assert(before.size()==AudioEngine::kDiagnosticFields && before[46]==4 && before[50]==0);
    assert(before[55]>0 && before[56]>=0);
    oboe::mockStream->stop();
    assert(e.beginMusic(21,48000,0,1,7,20,4096));
    auto reused=e.diagnostics();
    assert(reused[46]==10 && reused[47]==1 && reused[48]==10 && reused[51]==before[51]);
    assert(reused[45]==0 && reused[55]==before[55]);
    assert(e.offerMusic(20,input.data(),1)==-1 && e.diagnostics()[62]==1);
    e.onErrorBeforeClose(oboe::mockStream,oboe::Result::Error);
    e.onErrorAfterClose(oboe::mockStream,oboe::Result::Error);
    auto failure=e.diagnostics();
    assert(failure[52]==static_cast<int>(oboe::Result::Error) && failure[53]==failure[52]);
    assert(failure[54]>0 && failure[57]==0);
    // Explicit head-tracking profile: bound post-DSP queue; preserve exact rate and 512 VST block.
    assert(e.beginMusic(22,48000,0,1,7,20,512));
    auto fast=e.diagnostics();
    assert(fast[65]==1 && fast[66]==1 && fast[67]==192 && fast[6]==384);
    assert(fast[61]==1024 && fast[4]==512);
    std::vector<float> many(8192,0.1f);
    assert(e.offerMusic(22,many.data(),4096)==4096);
    for(int i=0;e.buffered()<1024 && i<2000;i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    assert(e.buffered()==1024);
    // An endpoint can request a larger callback than its reported burst.
    // A partial remainder must not prevent the worker from filling again.
    e.wavPlay();
    std::array<float,2400> big{};
    e.onAudioReady(oboe::mockStream,big.data(),1200);
    assert(e.diagnostics()[61]>=1712);
    for(int i=0;e.buffered()<1200 && i<2000;i++) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    assert(e.buffered()>=1200);
    e.onAudioReady(oboe::mockStream,big.data(),1200);
    assert(e.getWavPositionSec()==1200.0/48000);
    // An explicit Bluetooth recovery profile skips the fast endpoint even when granted.
    assert(e.beginMusic(25,48000,0,0,7,20,513,true));
    auto stableRetry=e.diagnostics();
    assert(stableRetry[65]==1 && stableRetry[66]==0 && stableRetry[61]==2048 && stableRetry[4]==512);
    // The next ordinary head tracking session must still request fast output.
    assert(e.beginMusic(26,48000,0,0,7,20,512,true));
    auto fastAgain=e.diagnostics();
    assert(fastAgain[65]==1 && fastAgain[66]==1 && fastAgain[61]==1024);
    oboe::mockFastGranted=false;
    assert(e.beginMusic(23,48000,0,1,7,20,512));
    auto fallback=e.diagnostics();
    assert(fallback[65]==1 && fallback[66]==0 && fallback[61]==2048);
    assert(e.beginMusic(24,48000,0,1,7,60,2048));
    auto balanced=e.diagnostics();
    assert(balanced[65]==0 && balanced[61]==4928 && balanced[6]==2048);
    oboe::forcedRate=48000;
    assert(!e.beginMusic(9,44100,0,1,7)); assert(e.error()==2);
    e.stop();
    assert(e.reportedDeviceId()==-1);
    std::cout<<"PASS music worker, six rates, stereo VST path, stale input, route retention, EOF and rejection\n";
}
