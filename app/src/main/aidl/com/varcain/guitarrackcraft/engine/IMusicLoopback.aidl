package com.varcain.guitarrackcraft.engine;
import com.varcain.guitarrackcraft.engine.ILoopbackEvents;
interface IMusicLoopback {
    void start(String targetPackage, int formatIndex, ILoopbackEvents events) = 1;
    void stop() = 2;
    void destroy() = 16777114;
}
