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
        e.wavPlay(); e.onAudioReady(oboe::mockStream,out,256);
        assert(out[510]==.25f && out[511]==0);
        const auto position=e.getWavPositionSec(); auto configs=g->configurations;
        e.muteRoute();
        e.onAudioReady(oboe::mockStream,out,256);
        assert(out[510]==0 && e.getWavPositionSec()==position);
        assert(e.reopenRoute(8) && e.getWavPositionSec()==position && g->configurations==configs);
        for(int i=0;i<4;i++) e.onAudioReady(oboe::mockStream,out,256);
        assert(out[510]==0 && out[511]==.25f);
        for(int i=0;i<5;i++) e.onAudioReady(oboe::mockStream,out,256);
        assert(!e.isWavPlaying() && e.getWavPositionSec()==2000.0/rate);
    }
    oboe::forcedRate=48000;
    assert(!e.beginMusic(9,44100,0,1,7)); assert(e.error()==2);
    e.stop();
    std::cout<<"PASS music worker, six rates, stereo VST path, stale input, route retention, EOF and rejection\n";
}
