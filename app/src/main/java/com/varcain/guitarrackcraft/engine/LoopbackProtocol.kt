// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import java.util.concurrent.atomic.AtomicReference

internal object LoopbackProtocol {
    const val MAX_BLOCK_BYTES=8192
    const val QUEUE_BLOCKS=16
    const val STARTUP_RETRY_WINDOW_MS=2000L
    const val STARTUP_RETRY_DELAY_MS=750L
    const val OUTPUT_READY_WAIT_MS=350L
    const val OUTPUT_HANDSHAKE_TIMEOUT_MS=3000L
    // Source-side deadline also covers Binder scheduling around the client wait.
    const val SOURCE_HANDSHAKE_TIMEOUT_MS=OUTPUT_HANDSHAKE_TIMEOUT_MS+500L
    const val STARTUP_IPC_OFFER_WAIT_MS=20L

    enum class HandshakeState { PENDING, ACCEPTED, REJECTED, TIMED_OUT }
    /** Only the reader starts/checks the gate; the Binder worker publishes the result. */
    class SourceHandshake(private val startedMs: Long) {
        private val result=AtomicReference<Boolean?>(null)
        fun complete(accepted: Boolean) { result.compareAndSet(null,accepted) }
        fun state(nowMs: Long): HandshakeState = when {
            nowMs-startedMs>=SOURCE_HANDSHAKE_TIMEOUT_MS -> HandshakeState.TIMED_OUT
            else -> when(result.get()) {
                true -> HandshakeState.ACCEPTED
                false -> HandshakeState.REJECTED
                null -> HandshakeState.PENDING
            }
        }
    }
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
    // Two distinct valid callback observations from the same stream; polling
    // the same snapshot twice cannot pass. Retain the existing age tolerance
    // for shared/Bluetooth routes, whose callback periods may be longer.
    class OutputCallbackProof(baseline: LongArray) {
        private val count=outputCallbacks(baseline)
        private val generation=baseline.getOrElse(51){-1L}
        private var previous=-1L
        fun observe(stats: LongArray): Boolean {
            if(generation<0 || stats.getOrElse(51){-1L}!=generation || !outputReady(stats,count)) {
                previous=-1L
                return false
            }
            val current=outputCallbacks(stats)
            val confirmed=previous>=0 && current>previous
            previous=current
            return confirmed
        }
    }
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
