// SPDX-License-Identifier: GPL-3.0-or-later
#include "engine/StereoPlayback.h"
#include "utils/WavIO.h"
#include <cassert>
#include <iostream>
#include <cmath>
#include <string>
using namespace guitarrackcraft;
int main(int argc, char** argv) {
    assert(argc == 2);
    const std::string path = argv[1];
    std::vector<float> samples, stereo;
    uint32_t rate = 0, channels = 0;
    for (auto name : {"pcm16.wav", "pcm24.wav", "pcm32.wav", "float32.wav", "ext24.wav", "extfloat.wav", "oddchunk.wav"}) {
        assert(readWavFile(path+"/"+name,samples,rate,channels));
        assert(rate==48000 && channels==2 && samples.size()==4);
        assert(std::abs(samples[0]-0.5f)<1e-6f && samples[1]==0);
        assert(samples[2]==0 && std::abs(samples[3]+0.5f)<1e-6f);
        assert(makeStereoPlayback(samples, channels, rate, 48000, stereo));
        assert(stereo == samples);
        std::cout << name << ": PASS\n";
    }
    for (auto name : {"truncated.wav", "badformat.wav", "surround.wav", "badmask.wav", "nan.wav"}) {
        assert(!readWavFile(path+"/"+name,samples,rate,channels));
        std::cout << name << ": correctly rejected\n";
    }
    assert(makeStereoPlayback({1,0,0,1},2,48000,48000,stereo));
    float l[4], r[4];
    assert(copyStereoPlayback(stereo,0,l,r,4)==2);
    assert(l[0]==1 && r[0]==0 && l[1]==0 && r[1]==1 && l[2]==0 && r[2]==0 && l[3]==0 && r[3]==0);
    assert(copyStereoPlayback(stereo,1,l,r,4)==1 && l[0]==0 && r[0]==1 && l[1]==0 && r[1]==0);
    assert(copyStereoPlayback(stereo,4,l,r,4)==0 && l[0]==0 && r[0]==0);
    assert(makeStereoPlayback({1,0,1,0},2,24000,48000,stereo));
    for (size_t i=0;i<stereo.size();i+=2) assert(stereo[i]==1 && stereo[i+1]==0);
    assert(makeStereoPlayback({1,-1},1,48000,48000,stereo));
    assert((stereo==std::vector<float>{1,1,-1,-1}));
    assert(!makeStereoPlayback({1,2,3},2,48000,48000,stereo));
    assert(!makeStereoPlayback({1,2,3},3,48000,48000,stereo));
    // 96 kHz input: left 1 kHz passband, right 30 kHz stopband.
    // The right channel would alias to 18 kHz without a low-pass filter.
    std::vector<float> tones(9600*2);
    for (size_t i=0;i<9600;++i) {
        tones[2*i]=std::sin(2*3.14159265358979323846*1000*i/96000);
        tones[2*i+1]=std::sin(2*3.14159265358979323846*30000*i/96000);
    }
    assert(makeStereoPlayback(tones,2,96000,48000,stereo));
    assert(stereo.size()==9600);
    double eL=0,eR=0;
    for (size_t i=200;i<4600;++i) {
        eL+=double(stereo[2*i])*stereo[2*i];
        eR+=double(stereo[2*i+1])*stereo[2*i+1];
    }
    assert(eL/4400>0.48 && eL/4400<0.52);
    assert(eR/4400<1e-7); // at least 67 dB attenuation relative to sine power
    std::cout << "96k -> 48k passband, anti-alias and L/R: PASS\n";
    std::cout << "Stereo separation, mono duplication, resampling, seek and EOF: PASS\n";
}
