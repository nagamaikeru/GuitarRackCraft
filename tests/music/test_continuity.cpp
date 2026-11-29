#include "vst/MusicContinuity.h"
#include <cassert>
#include <cmath>
#include <algorithm>
#include <iostream>
int main() {
    vsthost::MusicContinuity f;
    float l[256], r[256];
    auto fill = [&] { std::fill_n(l,256,0.75f); std::fill_n(r,256,-0.25f); };
    fill(); f.process(l,r,256,true);
    assert(l[0] > 0 && l[0] < .01f && r[0] < 0);
    assert(l[127] == .75f && r[127] == -.25f);
    f.process(l,r,32,false); assert(l[0] < .75f && l[0] > .74f);
    assert(l[31] > 0 && r[31] < 0);
    f.process(l,r,128,false); assert(l[95] == 0 && r[95] == 0);
    f.process(l,r,256,false); assert(l[0] == 0 && r[255] == 0);
    fill(); f.process(l,r,256,true); assert(l[0] < .01f && l[255] == .75f && r[255] == -.25f);
    f.reset(); f.process(l,r,256,false); assert(l[0] == 0 && l[255] == 0);
    std::cout << "Music continuity: stereo fade-in, fade-out, sustained silence, reset PASS\n";
}
