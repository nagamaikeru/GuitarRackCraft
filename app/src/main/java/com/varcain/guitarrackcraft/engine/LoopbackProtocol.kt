// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

internal object LoopbackProtocol {
    const val MAX_BLOCK_BYTES=8192
    const val QUEUE_BLOCKS=16
    const val STARTUP_RETRY_WINDOW_MS=2000L
    const val STARTUP_RETRY_DELAY_MS=750L
    const val OUTPUT_READY_WAIT_MS=350L
    const val OUTPUT_HANDSHAKE_TIMEOUT_MS=3000L
    // Native diagnostic fields: lifetime callbacks, callback age, engine/worker
    // state. RequestStart success or a nominal Started state alone is not proof.
    fun outputCallbacks(stats: LongArray): Long = stats.getOrElse(55){-1L}
    fun outputReady(stats: LongArray, baseline: Long): Boolean =
        baseline>=0 && outputCallbacks(stats)-baseline>=2 &&
            stats.getOrElse(56){-1L} in 0L..60L &&
            stats.getOrElse(46){-1L}==4L &&
            stats.getOrElse(57){-1L}==1L &&
            stats.getOrElse(58){-1L}==1L &&
            stats.getOrElse(59){-1L}==1L &&
            stats.getOrElse(27){-1L}==0L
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
