// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.*
import android.media.*
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.media.projection.MediaProjection
import android.os.*
import android.util.Log
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal class LiveInput(private val ctx: Context, private val projection: MediaProjection,
                         private val pkg: String, private val privileged: Boolean, private val preferredFormat: Int,
                         private val message: (String)->Unit, private val terminated: (String)->Unit) {
    private val uid=ctx.packageManager.getApplicationInfo(pkg,0).uid
    private val on=AtomicBoolean(true)
    private val capture=Executors.newSingleThreadExecutor { r -> Thread(r,"Playback capture") }
    private val sessions=Executors.newSingleThreadScheduledExecutor()
    private val main=Handler(Looper.getMainLooper())
    @Volatile private var ids=setOf<Int>()
    @Volatile var routeAvailable=true
    @Volatile private var inspected=0L
    @Volatile private var api: IMusicSessions?=null
    private var args: Shizuku.UserServiceArgs?=null
    private var receiverRegistered=false
    private val dead=Shizuku.OnBinderDeadListener {
        MusicDiagnostics.event("shizuku","binder disconnected")
        fail("Shizuku disconnected")
    }
    private val connection=object: ServiceConnection {
        override fun onServiceConnected(name: ComponentName,binder: IBinder) { api=IMusicSessions.Stub.asInterface(binder) }
        override fun onServiceDisconnected(name: ComponentName) { fail("Session inspector disconnected") }
    }
    private val projectionEvents=object: MediaProjection.Callback() {
        override fun onStop() {
            MusicDiagnostics.projection("revoked")
            fail("Android ended playback capture. Start again to authorize.")
        }
    }
    private val sessionBroadcast=object: BroadcastReceiver() {
        override fun onReceive(context: Context,intent: Intent) {
            if(Build.VERSION.SDK_INT<34 || sentFromUid!=uid ||
                intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME)!=pkg) return
            val sid=intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION,0)
            if(sid<=0) return
            ids=if(intent.action==AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) ids+sid else ids-sid
        }
    }

    fun start() {
        require(Build.VERSION.SDK_INT>=29 && uid!=android.os.Process.myUid())
        require(ctx.packageManager.getPackagesForUid(uid)?.size==1) { "A shared UID cannot isolate this app" }
        projection.registerCallback(projectionEvents,main)
        if(privileged) {
            check(shizukuReady()) { "Start Shizuku with wireless debugging and grant permission" }
            Shizuku.addBinderDeadListener(dead)
            args=Shizuku.UserServiceArgs(ComponentName(ctx,SessionInspector::class.java))
                .processNameSuffix("music_sessions").daemon(false).version(1)
            Shizuku.bindUserService(requireNotNull(args),connection)
            sessions.scheduleWithFixedDelay({
                try {
                    if(!shizukuReady()) {
                        MusicDiagnostics.event("shizuku","authorization unavailable")
                        fail("Shizuku permission lost"); return@scheduleWithFixedDelay
                    }
                    val service=api ?: return@scheduleWithFixedDelay
                    ids=service.startedSessions(uid).toSet(); inspected=SystemClock.elapsedRealtime()
                } catch(e: Exception) { fail(e.message ?: "Session inspection failed") }
            },0,600,java.util.concurrent.TimeUnit.MILLISECONDS)
        } else {
            val f=IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION).apply {
                addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
            }
            if(Build.VERSION.SDK_INT>=33) ctx.registerReceiver(sessionBroadcast,f,Context.RECEIVER_EXPORTED)
            else ctx.registerReceiver(sessionBroadcast,f)
            receiverRegistered=true
        }
        capture.execute { recordLoop() }
    }
    private fun recordLoop() {
        var rec: AudioRecord?=null
        val effects=mutableMapOf<Int,DynamicsProcessing>()
        var streaming=false
        fun releaseEffects() {
            for(e in effects.values) runCatching { e.release() }
            effects.clear()
        }
        try {
            val probes=CaptureFormats.candidates.map { f ->
                val minimum=AudioRecord.getMinBufferSize(f.rate,AudioFormat.CHANNEL_IN_STEREO,f.encoding)
                val detail="probe ${f.label} minBytes=$minimum"
                Log.i("MusicCapture",detail)
                MusicDiagnostics.event("capture_probe",detail)
                minimum
            }
            val supported=CaptureFormats.order(preferredFormat).filter { i ->
                CaptureFormats.aligned(probes[i],CaptureFormats.candidates[i].frameBytes)
            }
            val selected=supported.firstOrNull() ?: error("No supported stereo AudioRecord format")
            val candidate=CaptureFormats.candidates[selected]
            val format=AudioFormat.Builder().setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .setSampleRate(candidate.rate).setEncoding(candidate.encoding).build()
            continueIfCancelled()
            val config=AudioPlaybackCaptureConfiguration.Builder(projection).addMatchingUid(uid)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            // AudioRecord.Builder may register an AudioPolicy before throwing. Only a returned
            // record has a public release handle. Stop this projection before requesting consent
            // again, and keep each new projection to one policy registration attempt.
            var phase="build"
            val audio=try {
                AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(config)
                    .setBufferSizeInBytes(probes[selected]).build().also { opened ->
                        rec=opened
                        phase="format"
                        check(opened.state==AudioRecord.STATE_INITIALIZED && opened.channelCount==2 &&
                            opened.audioFormat==candidate.encoding && opened.sampleRate==candidate.rate)
                        phase="start"
                        opened.startRecording()
                        check(opened.recordingState==AudioRecord.RECORDSTATE_RECORDING)
                    }
            } catch(e: Exception) {
                val detail="${candidate.label} $phase ${e.javaClass.simpleName}"
                Log.e("MusicCapture","Capture initialization $detail",e)
                MusicDiagnostics.event("audio_record_init_error",detail)
                val next=supported.getOrNull(1)
                if(next!=null && e !is SecurityException && on.get())
                    ctx.getSharedPreferences("music",0).edit().putInt("captureRetryFormat",next).apply()
                val instruction=if(next!=null && e !is SecurityException)
                    "Start internal audio again to authorize ${CaptureFormats.candidates[next].label}."
                    else "Start internal audio again to request Android permission."
                error("AudioRecord failed during $phase for ${candidate.label}. $instruction")
            }
            val captureFormat=candidate.label+if(candidate.floating) "" else " → Float32"
            Log.i("MusicCapture","Capture ready: $captureFormat, bufferFrames=${audio.bufferSizeInFrames}")
            MusicDiagnostics.capture("ready $captureFormat")
            message("Capture ready · $captureFormat")
            val frameBytes=candidate.frameBytes
            val pcm=ByteBuffer.allocateDirect(8192).order(ByteOrder.nativeOrder())
            val raw=if(candidate.floating) pcm else ByteBuffer.allocateDirect(1024*frameBytes).order(ByteOrder.nativeOrder())
            var token=0L
            var lastSignal=0L
            var wasWaiting=false
            while(on.get()) {
                if(!routeAvailable) {
                    if(streaming) NativeEngine.getInstance().wavPause()
                    streaming=false
                    releaseEffects()
                    Thread.sleep(40)
                    continue
                }
                raw.clear()
                val bytes=audio.read(raw,raw.capacity(),AudioRecord.READ_NON_BLOCKING)
                if(bytes<0 || bytes%frameBytes!=0) {
                    MusicDiagnostics.event("audio_record_read_error","code=$bytes frameBytes=$frameBytes")
                    error("Capture read failed ($bytes). Start internal audio again to authorize.")
                }
                if(bytes==0) { Thread.sleep(3); continue }
                val frames=bytes/frameBytes
                if(!candidate.floating) CaptureFormats.toFloat32(raw,pcm,frames)
                val now=SystemClock.elapsedRealtime()
                val verified=if(privileged && now-inspected>2500) emptySet() else ids
                // A UID-filtered mix cannot identify which player owns individual samples.
                val current=if(verified.size==1) verified else emptySet()
                var signal=false
                for(i in 0 until frames*2) if(kotlin.math.abs(pcm.getFloat(i*4))>0.000001f) { signal=true; break }
                if(signal) lastSignal=now
                if(current!=effects.keys || effects.values.any { !it.hasControl() || !it.enabled }) {
                    NativeEngine.getInstance().wavPause()
                    streaming=false; releaseEffects()
                    if(current.isNotEmpty() && signal) {
                        for(sid in current) {
                            val fx=DynamicsProcessing(1000,sid,null)
                            effects[sid]=fx
                            check(fx.hasControl()) { "Audio effect control is unavailable" }
                            fx.setInputGainAllChannelsTo(-144f)
                            check(fx.setEnabled(true)==AudioEffect.SUCCESS && fx.enabled) { "Unable to suppress the original session" }
                        }
                    }
                    continueIfCancelled()
                    if(effects.isNotEmpty()) continue // Discard the block captured before attenuation.
                }
                if(effects.isEmpty()) {
                    if(!wasWaiting) {
                        MusicDiagnostics.capture("waiting for permitted audio and one verified session · $captureFormat")
                        message("Waiting for permitted audio and one verified player session · $captureFormat")
                    }
                    wasWaiting=true
                    continue
                }
                if(!signal && now-lastSignal>1800) {
                    fail("No signal after session attenuation. Original audio restored")
                    break
                }
                if(!streaming) {
                    if(!signal) continue
                    continueIfCancelled()
                    if(!routeAvailable) continue
                    val device=MusicRoutes.find(ctx,true) ?: continue
                    EqProfiles.apply(ctx,EqProfiles.load(ctx,device),audio.sampleRate)
                    token=WavPlayer.beginLive(ctx,audio.sampleRate,device.id)
                    MusicRoutes.bind(device)
                    NativeEngine.getInstance().wavPlay()
                    streaming=true; wasWaiting=false
                    MusicDiagnostics.source(if(privileged) "Shizuku playback capture" else "Playback capture",0,captureFormat)
                    MusicDiagnostics.capture("processing $captureFormat")
                    message("Processing · $captureFormat")
                }
                pcm.position(0)
                val deadline=SystemClock.elapsedRealtime()+750
                WavPlayer.offer(token,pcm,frames) {
                    if(!routeAvailable) false else {
                        if(SystemClock.elapsedRealtime()>=deadline) {
                            NativeEngine.getInstance().nativeCaptureOverrun()
                            MusicDiagnostics.event("capture_overrun","producer exceeded wait budget")
                            error("Capture outran the render queue. Original audio restored")
                        }
                        true
                    }
                }
            }
        } catch(e: Exception) {
            if(on.get()) {
                Log.e("MusicCapture","Playback capture failed",e)
                MusicDiagnostics.capture("failed ${e.javaClass.simpleName}")
                fail(e.message ?: "Playback capture ended")
            }
        }
        finally {
            if(streaming && WavPlayer.live) NativeEngine.getInstance().wavPause()
            releaseEffects()
            runCatching { rec?.stop() }
            runCatching { rec?.release() }
            // Also unregisters projection-owned policy on the framework side when build()
            // failed before returning a record. close() may be called independently.
            runCatching { projection.stop() }
        }
    }
    private fun continueIfCancelled() { if(!on.get()) throw InterruptedException() }
    private fun fail(reason: String) {
        if(on.compareAndSet(true,false)) main.post { terminated(reason) }
    }
    fun close() {
        on.set(false)
        if(WavPlayer.live) { NativeEngine.getInstance().wavPause(); WavPlayer.unload() }
        capture.shutdownNow(); sessions.shutdownNow()
        if(receiverRegistered) { ctx.unregisterReceiver(sessionBroadcast); receiverRegistered=false }
        if(privileged) {
            Shizuku.removeBinderDeadListener(dead)
            args?.let { runCatching { Shizuku.unbindUserService(it,connection,true) } }
        }
        projection.unregisterCallback(projectionEvents)
        runCatching { projection.stop() }
        MusicDiagnostics.projection("inactive")
        MusicDiagnostics.capture("inactive")
    }
    companion object {
        fun shizukuReady()=runCatching { Shizuku.pingBinder() && Shizuku.getUid()==2000 &&
            Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
    }
}
