// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

internal object LoopbackProtocol {
    const val MAX_BLOCK_BYTES=8192
    const val QUEUE_BLOCKS=16
    const val STARTUP_RETRY_WINDOW_MS=2000L
    const val STARTUP_RETRY_DELAY_MS=750L
    const val STARTUP_OVERRUN_RESTORED="Exclusive startup IPC queue full; unregister=ok"
    fun startupOverrun(firstPcmMs: Long, nowMs: Long): Boolean =
        firstPcmMs>=0L && nowMs>=firstPcmMs && nowMs-firstPcmMs<STARTUP_RETRY_WINDOW_MS
    fun retryStartup(attempt: Int, reason: String): Boolean =
        attempt==0 && reason==STARTUP_OVERRUN_RESTORED
    fun shellIdentity(processUid: Int, packageUid: Int, attributionUid: Int, attributionPackage: String?): Boolean =
        processUid==2000 && packageUid==processUid && attributionUid==processUid &&
            attributionPackage=="com.android.shell"
    fun isolatedUid(caller: Int, target: Int, packageCount: Int): Boolean =
        caller%100000>=10000 && target%100000>=10000 && caller!=target &&
            caller/100000==target/100000 && packageCount==1
    fun blockValid(bytes: Int, frameBytes: Int): Boolean =
        frameBytes in listOf(4,8) && bytes in frameBytes..MAX_BLOCK_BYTES && bytes%frameBytes==0
}
