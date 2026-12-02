package com.varcain.guitarrackcraft.engine;
interface IMusicSessions {
    int[] startedSessions(int uid) = 1;
    // Positive IDs are started; negative IDs are known but inactive.
    int[] sessionSnapshot(int uid) = 2;
    String[] playerSnapshot(int uid) = 3;
    void destroy() = 16777114;
}
