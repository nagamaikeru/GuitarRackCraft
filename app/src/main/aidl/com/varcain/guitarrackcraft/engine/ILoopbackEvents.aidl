package com.varcain.guitarrackcraft.engine;
interface ILoopbackEvents {
    boolean ready(int sampleRate, int encoding) = 1;
    boolean pcm(in byte[] block) = 2;
    void ended(String reason) = 3;
    void state(String state) = 4;
}
