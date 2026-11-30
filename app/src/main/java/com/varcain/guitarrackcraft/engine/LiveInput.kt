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
                         private val pkg: String, private val privileged: Boolean,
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
    private val dead=Shizuku.OnBinderDeadListener { fail("Shizuku disconnected") }
    private val connection=object: ServiceConnection {
        override fun onServiceConnected(name: ComponentName,binder: IBinder) { api=IMusicSessions.Stub.asInterface(binder) }
        override fun onServiceDisconnected(name: ComponentName) { fail("Session inspector disconnected") }
    }
    private val projectionEvents=object: MediaProjection.Callback() {
        override fun onStop() { fail("Android ended playback capture") }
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
                    if(!shizukuReady()) { fail("Shizuku permission lost"); return@scheduleWithFixedDelay }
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
            // AudioPolicy.createAudioRecordSink uses getMinBufferSize internally.
            // An unspecified sample rate is not valid for that query.
            // Probe supported PCM parameters before registering a capture policy;
            // do not register multiple policies against one consent token.
            val candidates=listOf(
                48000 to AudioFormat.ENCODING_PCM_FLOAT,
                44100 to AudioFormat.ENCODING_PCM_FLOAT,
                48000 to AudioFormat.ENCODING_PCM_16BIT,
                44100 to AudioFormat.ENCODING_PCM_16BIT
            )
            val probes=candidates.map { (rate,encoding) ->
                val frameBytes=if(encoding==AudioFormat.ENCODING_PCM_FLOAT) 8 else 4
                val min=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_STEREO,encoding)
                Log.i("MusicCapture","Probe rate=$rate encoding=$encoding minBytes=$min frameBytes=$frameBytes")
                Triple(rate,encoding,min)
            }
            val (requestedRate,encoding,minBytes)=probes.firstOrNull { (_,enc,min) ->
                val frameBytes=if(enc==AudioFormat.ENCODING_PCM_FLOAT) 8 else 4
                min>0 && min%frameBytes==0
            } ?: error("No supported stereo capture format: ${probes.joinToString()}")
            val floating=encoding==AudioFormat.ENCODING_PCM_FLOAT
            val frameBytes=if(floating) 8 else 4
            val format=AudioFormat.Builder().setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .setSampleRate(requestedRate).setEncoding(encoding).build()
            continueIfCancelled()
            val config=AudioPlaybackCaptureConfiguration.Builder(projection).addMatchingUid(uid)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
            val audio=AudioRecord.Builder().setAudioFormat(format).setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(minBytes).build()
            rec=audio
            check(audio.state==AudioRecord.STATE_INITIALIZED && audio.channelCount==2 &&
                audio.audioFormat==encoding && audio.sampleRate==requestedRate) {
                "Unexpected capture format: state=${audio.state} channels=${audio.channelCount} rate=${audio.sampleRate} encoding=${audio.audioFormat}"
            }
            audio.startRecording()
            check(audio.recordingState==AudioRecord.RECORDSTATE_RECORDING) { "AudioRecord failed to start" }
            val captureFormat="${audio.sampleRate} Hz · ${if(floating) "Float32" else "PCM16 → Float32"}"
            Log.i("MusicCapture","Capture started: $captureFormat, bufferFrames=${audio.bufferSizeInFrames}, package=$pkg")
            message("Capture ready · $captureFormat")
            val pcm=ByteBuffer.allocateDirect(8192).order(ByteOrder.nativeOrder())
            val raw=if(floating) pcm else ByteBuffer.allocateDirect(1024*frameBytes).order(ByteOrder.nativeOrder())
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
                check(bytes>=0 && bytes%frameBytes==0) { "Capture read failed ($bytes, frame size $frameBytes)" }
                if(bytes==0) { Thread.sleep(3); continue }
                val frames=bytes/frameBytes
                if(!floating) {
                    pcm.clear()
                    // Preserve interleaved L/R order and the original PCM16 values exactly.
                    for(i in 0 until frames*2) pcm.putFloat(i*4,raw.getShort(i*2).toFloat()/32768.0f)
                }
                val now=SystemClock.elapsedRealtime()
                val current=if(privileged && now-inspected>2500) emptySet() else ids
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
                    if(!wasWaiting) message("Waiting for permitted audio and a verified player session · $captureFormat")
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
                    message("Processing $pkg · $captureFormat")
                }
                pcm.position(0)
                val deadline=SystemClock.elapsedRealtime()+750
                WavPlayer.offer(token,pcm,frames) {
                    if(!routeAvailable) false else {
                        check(SystemClock.elapsedRealtime()<deadline) { "Capture outran the render queue. Original audio restored" }
                        true
                    }
                }
            }
        } catch(e: Exception) {
            if(on.get()) {
                Log.e("MusicCapture","Playback capture failed for $pkg",e)
                fail(e.message ?: "Playback capture ended")
            }
        }
        finally {
            if(streaming && WavPlayer.live) NativeEngine.getInstance().wavPause()
            releaseEffects()
            runCatching { rec?.stop() }; rec?.release()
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
        projection.unregisterCallback(projectionEvents); projection.stop()
    }
    companion object {
        fun shizukuReady()=runCatching { Shizuku.pingBinder() && Shizuku.getUid()==2000 &&
            Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
    }
}
