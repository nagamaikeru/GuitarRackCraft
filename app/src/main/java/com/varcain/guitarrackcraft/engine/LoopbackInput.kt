// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.media.AudioDeviceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import rikka.shizuku.Shizuku
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class LoopbackInput(private val ctx: Context, private val pkg: String, formatIndex: Int, private val retry: Boolean,
    private val message: (String)->Unit,private val terminated: (String)->Unit) : MusicCapture {
    private val selectedIndex=CaptureFormats.exclusiveIndex(formatIndex)
    private val f=CaptureFormats.exclusiveCandidates[selectedIndex]
    private val active=AtomicBoolean(true)
    private val closed=AtomicBoolean(false)
    private val main=Handler(Looper.getMainLooper())
    private val queue=ArrayBlockingQueue<ByteArray>(LoopbackProtocol.QUEUE_BLOCKS)
    private val args=Shizuku.UserServiceArgs(ComponentName(ctx,MusicLoopbackService::class.java))
        .processNameSuffix("music_exclusive_v7").daemon(false).version(7)
    private val sourceReady=CountDownLatch(1)
    private val outputReady=CountDownLatch(1)
    @Volatile private var outputVerified=false
    @Volatile private var token=0L
    @Volatile private var ready=false
    @Volatile private var firstPcmMs=-1L
    @Volatile private var startupQueueOverrun=false
    @Volatile private var bound=false
    @Volatile private var worker: Thread?=null
    @Volatile private var service: IMusicLoopback?=null
    @Volatile override var monitoring=false
        private set
    @Volatile override var routeAvailable=true
        set(value) { field=value; if(!value) fail("Exclusive output lost. Restoring original audio.") }
    private val dead=Shizuku.OnBinderDeadListener { fail("Shizuku disconnected") }
    private val callback=object: ILoopbackEvents.Stub() {
        override fun ready(sampleRate: Int, encoding: Int): Boolean {
            if(!active.get() || !routeAvailable || sampleRate!=f.rate || encoding!=f.encoding) return false
            // The source has already captured permitted nonzero PCM and keeps
            // draining it until the new Android output moves.
            MusicDiagnostics.event("loopback","policy and first signal ready rate=$sampleRate encoding=$encoding")
            sourceReady.countDown()
            val completed=try { outputReady.await(LoopbackProtocol.OUTPUT_HANDSHAKE_TIMEOUT_MS,TimeUnit.MILLISECONDS) }
                catch(_: InterruptedException) { Thread.currentThread().interrupt(); false }
            ready=completed && outputVerified && active.get() && routeAvailable
            return ready
        }
        override fun pcm(block: ByteArray): Boolean {
            if(!active.get() || !ready || !routeAvailable || !LoopbackProtocol.blockValid(block.size,f.frameBytes)) return false
            val now=SystemClock.elapsedRealtime()
            if(firstPcmMs<0L) firstPcmMs=now
            var accepted=queue.offer(block)
            // Give a short startup render spike a chance to clear without
            // increasing the queue capacity or dropping any delivered PCM.
            if(!accepted && LoopbackProtocol.startupOverrun(firstPcmMs,now)) {
                accepted=try { queue.offer(block,LoopbackProtocol.STARTUP_IPC_OFFER_WAIT_MS,TimeUnit.MILLISECONDS) }
                    catch(_: InterruptedException) { Thread.currentThread().interrupt(); return false }
            }
            if(!active.get() || !routeAvailable) return false
            if(!accepted) {
                startupQueueOverrun=LoopbackProtocol.startupOverrun(firstPcmMs,now)
                MusicDiagnostics.event("capture_overrun","exclusive IPC queue full; restoring original audio; startup=$startupQueueOverrun ageMs=${now-firstPcmMs}")
            }
            return accepted
        }
        override fun ended(reason: String) {
            // Retry only a locally observed startup overflow with confirmed policy restoration.
            // Permission, identity, format, device and service-death failures remain terminal.
            if(startupQueueOverrun && reason=="capture: IllegalStateException; unregister=ok")
                fail(LoopbackProtocol.STARTUP_OVERRUN_RESTORED)
            else fail("Exclusive route ended: "+reason.take(160))
        }
        override fun state(state: String) {
            if(active.get()) {
                MusicDiagnostics.event("loopback",state.take(160))
                message(state.take(160))
            }
        }
    }
    private val connection=object: ServiceConnection {
        override fun onServiceConnected(name: ComponentName,binder: IBinder) {
            if(!active.get()) return
            val remote=IMusicLoopback.Stub.asInterface(binder)
            service=remote
            // Do not block the UI on policy service calls.
            Thread({ runCatching { remote.start(pkg,selectedIndex,callback) }
                .onFailure { fail("Exclusive route start rejected: ${it.javaClass.simpleName}") } },"Music policy start").start()
        }
        override fun onServiceDisconnected(name: ComponentName) { fail("Exclusive policy service disconnected") }
    }
    override fun start() {
        check(LiveInput.shizukuReady())
        val uid=ctx.packageManager.getApplicationInfo(pkg,0).uid
        require(LoopbackProtocol.isolatedUid(android.os.Process.myUid(),uid,ctx.packageManager.getPackagesForUid(uid)?.size ?: 0))
        Shizuku.addBinderDeadListener(dead)
        MusicDiagnostics.source("Shizuku exclusive loopback",f.rate,f.label)
        val thread=Thread({ run() },"Music exclusive VST")
        worker=thread; thread.start()
    }
    private fun run() {
        var phase="select_output"
        try {
            val device=MusicRoutes.find(ctx,true) ?: error("Selected output unavailable")
            phase="configure_eq"
            EqProfiles.apply(ctx,EqProfiles.load(ctx,device),f.rate)
            if(!active.get()) return
            // Prepare memory and establish the permitted source route first.
            // Opening AAudio before the policy switch can leave it Started
            // but without callbacks when the first captured PCM arrives.
            val raw=ByteBuffer.allocateDirect(LoopbackProtocol.MAX_BLOCK_BYTES).order(ByteOrder.nativeOrder())
            val pcm=ByteBuffer.allocateDirect(LoopbackProtocol.MAX_BLOCK_BYTES*2).order(ByteOrder.nativeOrder())
            MusicRoutes.bind(device)
            phase="wait_source_ready"
            main.post {
                if(active.get()) {
                    try { bound=true; Shizuku.bindUserService(args,connection) }
                    catch(e: Exception) { fail("Exclusive bind failed: ${e.javaClass.simpleName}") }
                }
            }
            check(sourceReady.await(35000L,TimeUnit.MILLISECONDS)) { "Exclusive source handshake timeout" }
            if(!active.get() || !routeAvailable) return
            check(MusicRoutes.find(ctx,true)?.id==device.id) { "Selected output unavailable" }
            MusicDiagnostics.event("loopback","requested VST and output rate=${f.rate}")
            phase="begin_live"
            MusicDiagnostics.checkpoint("before_begin_live",queue.size)
            val stableBluetooth=retry && device.type in listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,AudioDeviceInfo.TYPE_HEARING_AID)
            val started=WavPlayer.beginLive(ctx,f.rate,device.id,stableBluetooth)
            token=started
            MusicDiagnostics.checkpoint("after_begin_live",queue.size)
            MusicDiagnostics.event("loopback","opened VST processing rate=${AudioEngine.getSampleRate().toInt()}")
            if(!active.get() || !routeAvailable) return
            phase="verify_output_callbacks"
            val native=NativeEngine.getInstance()
            fun awaitCallbacks(): Boolean {
                val proof=LoopbackProtocol.OutputCallbackProof(native.nativeMusicDiagnostics())
                val deadline=SystemClock.elapsedRealtime()+LoopbackProtocol.OUTPUT_READY_WAIT_MS
                while(active.get() && routeAvailable && SystemClock.elapsedRealtime()<deadline) {
                    if(proof.observe(native.nativeMusicDiagnostics())) return true
                    Thread.sleep(10)
                }
                return false
            }
            var moving=awaitCallbacks()
            if(!active.get() || !routeAvailable) return
            if(!moving) {
                // No PCM has been handed off yet: reopen the same selected
                // endpoint once without discarding or bypassing VST data.
                MusicDiagnostics.checkpoint("output_callback_startup_stalled",queue.size)
                check(MusicRoutes.find(ctx,true)?.id==device.id) { "Selected output unavailable" }
                if(native.nativeMusicRoute(device.id)) moving=awaitCallbacks()
            }
            check(moving && active.get() && routeAvailable) { "Exclusive output callbacks unavailable" }
            MusicDiagnostics.checkpoint("output_callbacks_verified",queue.size)
            outputVerified=true
            outputReady.countDown()
            val startup=SystemClock.elapsedRealtime()+5000L
            var lastReport=SystemClock.elapsedRealtime()
            var framesSeen=0L
            var peak=0f
            var invalid=0L
            var nonzero=0L
            var off16Grid=0L
            var firstBackpressureLogged=false
            while(active.get()) {
                phase="wait_pcm"
                val bytes=queue.poll(100,TimeUnit.MILLISECONDS)
                if(bytes==null) {
                    if(!monitoring && SystemClock.elapsedRealtime()>startup) error("Exclusive route did not deliver PCM")
                    continue
                }
                if(!active.get() || !routeAvailable) break
                phase="convert_pcm"
                val frames=bytes.size/f.frameBytes
                raw.clear(); raw.put(bytes)
                val out=if(f.floating) raw else pcm.also { CaptureFormats.toFloat32(raw,it,frames) }
                for(i in 0 until frames*2) {
                    val sample=out.getFloat(i*4)
                    if(!sample.isFinite()) { invalid++; out.putFloat(i*4,0f) }
                    else {
                        peak=maxOf(peak,kotlin.math.abs(sample))
                        if(sample!=0f) {
                            nonzero++
                            if(!CaptureFormats.onPcm16Grid(sample)) off16Grid++
                        }
                    }
                }
                val firstBlock=!monitoring
                if(firstBlock) {
                    phase="start_playback"
                    MusicDiagnostics.checkpoint("first_pcm_before_play",queue.size)
                    NativeEngine.getInstance().wavPlay()
                    MusicDiagnostics.checkpoint("first_pcm_after_play",queue.size)
                    monitoring=true
                    MusicDiagnostics.capture("processing exclusive ${f.label}")
                    message("Processing exclusive · ${f.label}")
                }
                out.position(0)
                phase="offer_pcm"
                val deadline=SystemClock.elapsedRealtime()+250L
                WavPlayer.offer(started,out,frames) {
                    if(!active.get() || !routeAvailable) false
                    else {
                        if(!firstBackpressureLogged) {
                            firstBackpressureLogged=true
                            MusicDiagnostics.checkpoint("first_render_backpressure",queue.size)
                        }
                        check(SystemClock.elapsedRealtime()<deadline) { "Exclusive render backpressure" }
                        true
                    }
                }
                if(firstBlock) MusicDiagnostics.checkpoint("first_offer_complete",queue.size)
                framesSeen+=frames
                val now=SystemClock.elapsedRealtime()
                if(now-lastReport>=2000L) {
                    MusicDiagnostics.event("capture_pcm","mode=shizuku-exclusive frames=$framesSeen peak=$peak nonFinite=$invalid queue=${queue.size} format=${f.label} nonzero=$nonzero offPcm16Grid=$off16Grid")
                    lastReport=now; framesSeen=0L; peak=0f; invalid=0L; nonzero=0L; off16Grid=0L
                }
            }
        } catch(e: Exception) {
            if(active.get()) {
                val code=when(e.message) {
                    "Exclusive render backpressure" -> "offer_timeout_250ms"
                    "Music render worker stopped" -> "native_offer_rejected"
                    "Exclusive route did not deliver PCM" -> "pcm_startup_timeout"
                    "Exclusive source handshake timeout" -> "source_handshake_timeout"
                    "Exclusive output callbacks unavailable" -> "output_callbacks_unavailable"
                    "Selected output unavailable" -> "output_not_found"
                    else -> "exception"
                }
                // Only fixed stage/code and exception type, never arbitrary messages.
                fail("Exclusive render stopped at ${f.label}: $phase/$code/${e.javaClass.simpleName}")
            }
        } finally {
            outputReady.countDown()
            monitoring=false
            if(token!=0L) WavPlayer.releaseLive(token)
        }
    }
    private fun fail(reason: String) {
        if(active.compareAndSet(true,false)) {
            sourceReady.countDown()
            outputReady.countDown()
            MusicDiagnostics.event("capture_failure",reason)
            // Take the snapshot before the worker finally block unloads the queues.
            MusicDiagnostics.checkpoint("before_failure_cleanup",queue.size,reason.take(200))
            main.post { terminated(reason) }
        }
    }
    override fun confirmOriginalSilent()=false
    override fun reportOriginalAudible(): Boolean {
        if(!active.get()) return false
        MusicDiagnostics.event("loopback","listener reported original audible")
        fail("Original audio audible on exclusive route; restoring original audio")
        return true
    }
    override fun close() {
        if(!closed.compareAndSet(false,true)) return
        active.set(false); monitoring=false; queue.clear()
        sourceReady.countDown()
        outputReady.countDown()
        worker?.interrupt()
        if(token!=0L) WavPlayer.releaseLive(token)
        Shizuku.removeBinderDeadListener(dead)
        val remote=service
        service=null
        // Destroy the owner process even if a synchronous callback or recorder stalls.
        if(bound) {
            runCatching { Shizuku.unbindUserService(args,connection,true) }
            bound=false
        }
        if(remote!=null) Thread({ runCatching { remote.stop() } },"Music policy stop").start()
        MusicDiagnostics.capture("inactive")
        MusicDiagnostics.projection("inactive")
    }
}
