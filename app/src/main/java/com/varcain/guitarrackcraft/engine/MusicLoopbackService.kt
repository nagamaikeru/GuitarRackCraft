// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import android.media.AudioRecord
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/** Shizuku owns the route. Process death is the final rollback mechanism. */
class MusicLoopbackService(private val context: Context) : IMusicLoopback.Stub() {
    private val running=AtomicBoolean(false)
    private val used=AtomicBoolean(false)
    private val owner=context.applicationInfo.uid
    @Volatile private var reader: Thread?=null
    @Volatile private var recorder: AudioRecord?=null
    private fun callerAllowed()=Binder.getCallingUid()==owner && Process.myUid()==2000

    override fun start(targetPackage: String, formatIndex: Int, events: ILoopbackEvents) {
        check(callerAllowed())
        check(used.compareAndSet(false,true)) { "Use a new service for each capture" }
        require(formatIndex in CaptureFormats.exclusiveCandidates.indices)
        val uid=context.packageManager.getApplicationInfo(targetPackage,0).uid
        require(LoopbackProtocol.isolatedUid(owner,uid,context.packageManager.getPackagesForUid(uid)?.size ?: 0))
        val death=IBinder.DeathRecipient { requestStop(); exitProcess(0) }
        running.set(true)
        try { events.asBinder().linkToDeath(death,0) } catch(e: Exception) {
            running.set(false); throw e
        }
        val worker=Thread({
            var policy: ExclusiveAudioPolicy?=null
            var phase="shell context"
            var reason="stopped"
            try {
                events.state("shell preflight: begin")
                val shell=ExclusiveAudioPolicy.shellContext(context) { events.state(it) }
                phase="policy API initialization"
                val p=ExclusiveAudioPolicy(shell,uid)
                policy=p
                phase="source consent"
                check(p.sourceAllowed(targetPackage)) { "Source application does not allow playback capture" }
                events.state("waiting for permitted source playback")
                val deadline=SystemClock.elapsedRealtime()+20000L
                while(running.get() && p.permittedActiveCount()==0) {
                    check(SystemClock.elapsedRealtime()<deadline) { "No identifiable permitted source playback" }
                    Thread.sleep(100)
                }
                if(!running.get()) return@Thread
                val f=CaptureFormats.exclusiveCandidates[formatIndex]
                events.state("source preflight passed; exclusive format=${f.label}")
                val r=p.open(f) { step ->
                    phase="route/$step"
                    events.state(phase)
                }
                recorder=r
                if(!running.get()) return@Thread
                phase="start sink"
                r.startRecording()
                phase="start sink state=${r.recordingState}"
                check(r.recordingState==AudioRecord.RECORDSTATE_RECORDING) { "loopback_sink_not_recording" }
                events.state("sink recording started")
                fun formatReport(): String = runCatching {
                    val config=r.activeRecordingConfiguration
                    if(config==null) "record path format unavailable"
                    else {
                        val client=config.clientFormat
                        val device=config.format
                        "record path client=${client.sampleRate}/${client.encoding} device=${device.sampleRate}/${device.encoding}"
                    }
                }.getOrDefault("record path format unavailable")
                var lastFormatReport=formatReport()
                events.state(lastFormatReport)
                // The sink is configured, but opening the output is deferred
                // until we have a verified nonzero source block.
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val buffer=ByteBuffer.allocateDirect(LoopbackProtocol.MAX_BLOCK_BYTES).order(ByteOrder.nativeOrder())
                var lastRead=SystemClock.elapsedRealtime()
                var lastSignal=lastRead
                var firstSignal=false
                var nextCheck=0L
                var activeCount=0
                var previousCount=-1
                var lastSourceRates=""
                var nextFormatCheck=0L
                var handshake: LoopbackProtocol.SourceHandshake?=null
                var handshakeStart=0L
                var startupDiscardedFrames=0L
                phase="capture"
                while(running.get()) {
                    val now=SystemClock.elapsedRealtime()
                    if(now>=nextCheck) {
                        check(p.sourceAllowed(targetPackage)) { "Source capture permission changed" }
                        activeCount=p.permittedActiveCount()
                        if(activeCount!=previousCount) {
                            events.state("permitted active players=$activeCount")
                            previousCount=activeCount
                        }
                        nextCheck=now+100
                    }
                    if(now>=nextFormatCheck) {
                        val report=formatReport()
                        if(report!=lastFormatReport) { events.state(report); lastFormatReport=report }
                        val rates=p.reportedSourceRates
                        if(rates!=lastSourceRates) { events.state("source player reported rates=$rates"); lastSourceRates=rates }
                        nextFormatCheck=now+2000
                    }
                    // Check the result even during silence, a paused player or a
                    // zero-byte read. Failure must still reach policy rollback.
                    val pending=handshake
                    if(pending!=null) {
                        when(pending.state(SystemClock.elapsedRealtime())) {
                            LoopbackProtocol.HandshakeState.PENDING -> Unit
                            LoopbackProtocol.HandshakeState.REJECTED -> error("loopback_client_rejected_format")
                            LoopbackProtocol.HandshakeState.TIMED_OUT -> error("loopback_output_handshake_timeout")
                            LoopbackProtocol.HandshakeState.ACCEPTED -> {
                                if(!running.get()) return@Thread
                                check(p.sourceAllowed(targetPackage)) { "Source capture permission changed" }
                                activeCount=p.permittedActiveCount()
                                handshake=null
                                phase="capture"
                                events.state("output handshake complete elapsedMs=${SystemClock.elapsedRealtime()-handshakeStart} discardedStartupFrames=$startupDiscardedFrames sinkBufferFrames=${r.bufferSizeInFrames} rate=${f.rate}")
                            }
                        }
                    }
                    buffer.clear()
                    val bytes=r.read(buffer,buffer.capacity(),AudioRecord.READ_NON_BLOCKING)
                    if(bytes<0) error("Sink read failed: $bytes")
                    if(bytes==0) {
                        check(now-lastRead<5000) { "Sink stalled" }
                        Thread.sleep(3); continue
                    }
                    lastRead=now
                    check(LoopbackProtocol.blockValid(bytes,f.frameBytes)) { "Invalid sink block" }
                    // Continuously drain the exclusive sink while the output is
                    // unverified. Do not enqueue old PCM, which would create a
                    // burst (and stale audio) once playback starts.
                    if(handshake!=null) {
                        startupDiscardedFrames+=bytes/f.frameBytes
                        continue
                    }
                    // Never forward blocks when source policy/identity is not verified.
                    if(activeCount==0) {
                        lastSignal=now
                        continue
                    }
                    var signal=false
                    for(i in 0 until bytes step if(f.floating) 4 else 2) {
                        if(if(f.floating) kotlin.math.abs(buffer.getFloat(i))>0.000001f else buffer.getShort(i).toInt()!=0) {
                            signal=true; break
                        }
                    }
                    if(signal) {
                        lastSignal=now
                        if(!firstSignal) {
                            events.state("nonzero sink PCM received")
                            phase="output handshake"
                            firstSignal=true
                            handshakeStart=SystemClock.elapsedRealtime()
                            val gate=LoopbackProtocol.SourceHandshake(handshakeStart)
                            handshake=gate
                            val rate=r.sampleRate
                            val encoding=r.audioFormat
                            // The synchronous Binder wait belongs on a separate,
                            // one-shot thread, not the AudioRecord reader.
                            Thread({
                                gate.complete(runCatching { events.ready(rate,encoding) }.getOrDefault(false))
                            },"Music exclusive output handshake").apply { isDaemon=true }.start()
                            startupDiscardedFrames+=bytes/f.frameBytes
                            continue
                        }
                    }
                    if(!firstSignal && now-lastSignal>10000) error("No permitted PCM after route registration")
                    if(!firstSignal) continue
                    val block=ByteArray(bytes)
                    buffer.position(0); buffer.get(block)
                    // Synchronous, bounded callback: no unbounded Binder transaction backlog.
                    if(!running.get()) return@Thread
                    check(events.pcm(block)) { "Client backpressure or cancellation" }
                }
            } catch(e: Throwable) {
                if(running.get()) {
                    // Exception types only, no raw source metadata.
                    val cause=(e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
                    reason="$phase: ${cause.javaClass.simpleName}"
                    // Export only our fixed internal stage codes, not arbitrary framework messages.
                    val code=cause.message
                    if(code in setOf("shell_process_identity","shell_package_uid","shell_routing_permission",
                        "shell_activity_thread_missing","shell_loaded_package_missing","shell_independent_context_missing",
                        "shell_attribution_mismatch","shell_context_permission",
                        "loopback_buffer_unsupported","loopback_policy_registration_failed",
                        "loopback_sink_unavailable","loopback_sink_format_mismatch",
                        "loopback_record_permission_missing","loopback_registered_address_missing",
                        "loopback_sink_not_recording","loopback_client_rejected_format","loopback_output_handshake_timeout")) reason="$phase: $code"
                    if(cause is IllegalStateException && cause.message?.startsWith("Source")==true)
                        reason="$phase: source permission or identity rejected"
                    if(cause is IllegalStateException && cause.message?.startsWith("Selected")==true)
                        reason="$phase: source player capture restricted"
                }
            } finally {
                running.set(false); recorder=null
                val restored=runCatching { policy?.close() }.isSuccess
                runCatching { events.asBinder().unlinkToDeath(death,0) }
                runCatching { events.ended("$reason; unregister=${if(restored) "ok" else "failed, terminating service"}") }
                // Even if unregister failed, binder death releases the policy.
                exitProcess(0)
            }
        },"Music exclusive source")
        reader=worker
        worker.start()
    }
    private fun requestStop() { running.set(false); runCatching { recorder?.stop() }; reader?.interrupt() }
    override fun stop() { check(callerAllowed()); requestStop() }
    override fun destroy() {
        check(Binder.getCallingUid()==owner || Binder.getCallingUid()==2000)
        requestStop(); exitProcess(0)
    }
}
