// SPDX-License-Identifier: GPL-3.0-or-later
#include "engine/HeadphoneEq.h"
#include "engine/MusicGain.h"
#include "engine/StereoFifo.h"
#include <cassert>
#include <iostream>
using namespace guitarrackcraft;
int main() {
    SmoothGain gain;
    gain.retarget(0.5f,10);
    for(int i=1;i<=10;i++) assert(std::abs(gain.next()-(1.0f-i*0.05f))<1e-6f);
    gain.retarget(0.5f,10);
    assert(gain.next()==0.5f);
    StereoFifo<8> fifo;
    float s[20], read[20];
    for(int i=0;i<20;i++) s[i]=i;
    assert(fifo.push(s,10)==8); assert(fifo.pop(read,5)==5); assert(fifo.push(s,5)==5);
    assert(fifo.pop(read,8)==8);
    for(int i=0;i<6;i++) assert(read[i]==10+i);
    for(int i=6;i<16;i++) assert(read[i]==i-6);
    EqSpec f; f.enabled=true; f.irRate=48000; f.ir[0].resize(560); f.ir[0][0]=0.5f; f.ir[0][559]=-0.25f;
    f.ir[1]={1}; assert(HeadphoneEq::valid(f,48000)); assert(!HeadphoneEq::valid(f,44100));
    HeadphoneEq eq(f,48000); float l[512]{},r[512]{}; l[0]=1; r[1]=.3f; eq.process(l,r);
    assert(std::abs(l[0]-.5)<1e-5 && std::abs(r[1]-.3)<1e-5 && std::abs(r[0])<1e-5);
    std::fill_n(l,512,0); std::fill_n(r,512,0); eq.process(l,r); assert(std::abs(l[47]+.25)<1e-5);
    for(int rate:{44100,48000,88200,96000,176400,192000}) {
        EqBand b{0,1,1000,6,1.1}; Biquad section(b,rate);
        auto z=std::polar(1.0,-6.283185307179586*1000/rate);
        assert(std::abs(20*std::log10(section.magnitude(z))-6)<1e-7);
    }
    std::cout<<"PASS stereo FIFO wrap/backpressure, PEQ response and partitioned FIR overlap\n";
}
