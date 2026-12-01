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
import java.util.concurrent.atomic.AtomicLong

// Keep a verified effect through a short inspector gap, not a new/ambiguous session.
internal fun canRetainConfirmedSession(held: Set<Int>, verified: Set<Int>, confirmed: Boolean,
                                       fresh: Boolean, elapsedMs: Long): Boolean =
    confirmed && fresh && held.size==1 && elapsedMs in 0L..2500L &&
        (verified.isEmpty() || verified==held)

internal class LiveInput(private val ctx: Context, private val projection: MediaProjection,
                         private val pkg: String, private val privileged: Boolean, private val preferredFormat: Int,
                         private val message: (String)->Unit, private val terminated: (String)->Unit) {
    private val uid=ctx.packageManager.getApplicationInfo(pkg,0).uid
    private val on=AtomicBoolean(true)
    private val capture=Executors.newSingleThreadExecutor { r -> Thread(r,"Playback capture") }
    private val sessions=Executors.newSingleThreadScheduledExecutor()
    private val main=Handler(Looper.getMainLooper())
    private data class Sessions(val ids: Set<Int>, val inspected: Long)
    private data class HeldEffect(val fx: DynamicsProcessing, val gains: FloatArray, val enabled: Boolean)
    @Volatile private var observed=Sessions(emptySet(),0L)
    private val routeEpoch=AtomicLong()
    @Volatile var routeAvailable=true
        set(value) {
            if(field!=value) { field=value; routeEpoch.incrementAndGet() }
        }
    @Volatile var monitoring=false
        private set
    @Volatile private var muteTicket=0L
    @Volatile private var confirmedTicket=0L
    @Volatile private var rejectedBroadcasts=0
    @Volatile private var acceptedBroadcasts=0

    // Parameter readback is not acoustic proof. The listener confirms silence
    // while the processed output is still paused, for each new session.
    fun confirmOriginalSilent(): Boolean {
        val ticket=muteTicket
        if(ticket==0L || !on.get() || !routeAvailable) return false
        confirmedTicket=ticket
        MusicDiagnostics.event("capture_mute","listener confirmation requested ticket=$ticket")
        return true
    }
    fun reportOriginalAudible(): Boolean {
        if(muteTicket==0L || !on.get()) return false
        MusicDiagnostics.event("capture_mute","listener reported original audible")
        fail("Original audio is still audible. Capture stopped and original restored.")
        return true
    }
    private fun verifiedSessions(now: Long): Set<Int> {
        val snapshot=observed
        return if(privileged && now-snapshot.inspected>2500) emptySet() else snapshot.ids
    }
    @Volatile private var api: IMusicSessions?=null
    private var args: Shizuku.UserServiceArgs?=null
    private var receiverRegistered=false
    private val dead=Shizuku.OnBinderDeadListener {
        MusicDiagnostics.event("shizuku","binder disconnected")
        fail("Shizuku disconnected")
    }
    private val connection=object: ServiceConnection {
        override fun onServiceConnected(name: ComponentName,binder: IBinder) {
            if(on.get()) {
                api=IMusicSessions.Stub.asInterface(binder)
                MusicDiagnostics.event("capture_sessions","Shizuku inspector connected")
            }
        }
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
            if(!on.get()) return
            if(Build.VERSION.SDK_INT<34 || sentFromUid!=uid ||
                intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME)!=pkg) {
                rejectedBroadcasts++
                return
            }
            val sid=intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION,0)
            if(sid<=0) { rejectedBroadcasts++; return }
            val ids=observed.ids
            observed=Sessions(if(intent.action==AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION) ids+sid else ids-sid,
                SystemClock.elapsedRealtime())
            acceptedBroadcasts++
        }
    }

    fun start() {
        require(Build.VERSION.SDK_INT>=29 && uid!=android.os.Process.myUid())
        require(ctx.packageManager.getPackagesForUid(uid)?.size==1) { "A shared UID cannot isolate this app" }
        MusicDiagnostics.target(pkg,privileged)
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
                    val next=service.startedSessions(uid).toSet()
                    if(on.get()) {
                        val previous=observed.ids
                        observed=Sessions(next,SystemClock.elapsedRealtime())
                        if(previous!=next) MusicDiagnostics.event("capture_session_change","old=${previous.sorted()} new=${next.sorted()}")
                    }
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
        val effects=mutableMapOf<Int,HeldEffect>()
        var gapStarted=-1L
        var activeRouteEpoch=routeEpoch.get()
        monitoring=false
        var muteSequence=0L
        var muteAttachedAt=0L
        var lastMuteCheck=0L
        var confirmationStarted=0L
        var lastWaitReason=""
        fun releaseEffects() {
            muteTicket=0L; confirmedTicket=0L; confirmationStarted=0L; gapStarted=-1L
            for(e in effects.values) {
                runCatching {
                    if(e.fx.hasControl()) {
                        if(!e.enabled) e.fx.setEnabled(false)
                        for(i in e.gains.indices) e.fx.setInputGainbyChannel(i,e.gains[i])
                        e.fx.setEnabled(e.enabled)
                    }
                }.onFailure { if(on.get()) MusicDiagnostics.event("capture_mute","effect restore failed") }
                runCatching { e.fx.release() }
            }
            if(effects.isNotEmpty() && on.get()) MusicDiagnostics.event("capture_mute","effect released")
            effects.clear()
        }
        fun verifyEffect(e: HeldEffect): Boolean =
            e.fx.hasControl() && e.fx.enabled && e.fx.channelCount==e.gains.size &&
                e.gains.indices.all { i ->
                    val gain=e.fx.getInputGainByChannelIndex(i)
                    gain.isFinite() && gain<=-100f
                }
        fun waitFor(reason: String,format: String) {
            if(reason==lastWaitReason) return
            lastWaitReason=reason
            if(on.get()) {
                MusicDiagnostics.capture("waiting: $reason · $format")
                message("$reason · $format")
            }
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
            var lastPcmRead=SystemClock.elapsedRealtime()
            var reportAt=SystemClock.elapsedRealtime()
            var windowFrames=0L
            var windowZeroReads=0L
            var windowSamples=0L
            var windowSilent=0L
            var windowNonFinite=0L
            var windowPeak=0f
            var windowSquares=0.0
            fun reportWindow(now: Long) {
                if(now-reportAt<1000) return
                val snapshot=observed
                val fresh=!privileged || now-snapshot.inspected<=2500
                val rms=if(windowSamples>0) kotlin.math.sqrt(windowSquares/windowSamples) else 0.0
                val silence=if(windowSamples>0) 100.0*windowSilent/windowSamples else 0.0
                MusicDiagnostics.event("capture_pcm",
                    "mode=${if(privileged) "shizuku" else "standard"} frames=$windowFrames zeroReads=$windowZeroReads peak=$windowPeak rms=$rms silentSamplesPct=$silence nonFinite=$windowNonFinite format=$captureFormat")
                MusicDiagnostics.event("capture_sessions",
                    "verifiedCount=${verifiedSessions(now).size} observedCount=${snapshot.ids.size} fresh=$fresh inspectorConnected=${api!=null} acceptedBroadcasts=$acceptedBroadcasts rejectedBroadcasts=$rejectedBroadcasts routeAvailable=$routeAvailable")
                reportAt=now; windowFrames=0; windowZeroReads=0; windowSamples=0
                windowSilent=0; windowNonFinite=0; windowPeak=0f; windowSquares=0.0
            }
            while(on.get()) {
                val observedRouteEpoch=routeEpoch.get()
                if(observedRouteEpoch!=activeRouteEpoch) {
                    if(monitoring) NativeEngine.getInstance().wavPause()
                    monitoring=false; releaseEffects()
                    activeRouteEpoch=observedRouteEpoch
                    MusicDiagnostics.event("capture_route_epoch","route generation changed; verification invalidated")
                }
                if(!routeAvailable) {
                    if(monitoring) NativeEngine.getInstance().wavPause()
                    monitoring=false
                    releaseEffects()
                    reportWindow(SystemClock.elapsedRealtime())
                    waitFor("Waiting for selected audio output",captureFormat)
                    Thread.sleep(40)
                    continue
                }
                raw.clear()
                val bytes=audio.read(raw,raw.capacity(),AudioRecord.READ_NON_BLOCKING)
                if(bytes<0 || bytes%frameBytes!=0) {
                    MusicDiagnostics.event("audio_record_read_error","code=$bytes frameBytes=$frameBytes")
                    error("Capture read failed ($bytes). Start internal audio again to authorize.")
                }
                val now=SystemClock.elapsedRealtime()
                if(bytes==0) {
                    windowZeroReads++
                    reportWindow(now)
                    if(effects.isNotEmpty() && now-lastPcmRead>5000)
                        error("No capture data for 5 seconds after session attenuation. Original audio restored.")
                    Thread.sleep(3); continue
                }
                lastPcmRead=now
                val frames=bytes/frameBytes
                if(!candidate.floating) CaptureFormats.toFloat32(raw,pcm,frames)
                val verified=verifiedSessions(now)
                // A UID-filtered mix cannot identify which player owns individual samples.
                val current=if(verified.size==1) verified else emptySet()
                var signal=false
                windowFrames+=frames.toLong()
                for(i in 0 until frames*2) {
                    val v=pcm.getFloat(i*4)
                    if(!v.isFinite()) {
                        windowNonFinite++
                        // Do not propagate invalid values into plugins.
                        pcm.putFloat(i*4,0f)
                        continue
                    }
                    val a=kotlin.math.abs(v)
                    windowSamples++
                    windowPeak=maxOf(windowPeak,a)
                    windowSquares+=v.toDouble()*v.toDouble()
                    if(a>0.000001f) signal=true else windowSilent++
                }
                reportWindow(now)
                if(signal) lastSignal=now
                // Session inspection can briefly return zero started players during a track change.
                // Pause processed output while ownership is unknown, but retain the already-confirmed
                // effect for a bounded gap. Never transfer confirmation to a different session.
                if(verified.isEmpty() && effects.isNotEmpty() && gapStarted<0L) gapStarted=now
                if(gapStarted>=0L) {
                    val elapsed=now-gapStarted
                    val fresh=!privileged || now-observed.inspected<=2500
                    val retain=canRetainConfirmedSession(effects.keys,verified,
                        muteTicket!=0L && confirmedTicket==muteTicket,fresh,elapsed) &&
                        effects.values.all { runCatching { verifyEffect(it) }.getOrDefault(false) }
                    if(retain && verified.isEmpty()) {
                        if(monitoring) {
                            NativeEngine.getInstance().wavPause()
                            MusicDiagnostics.event("capture_recovery","holding confirmed session=${effects.keys.sorted()} during inspector gap")
                        }
                        monitoring=false
                        waitFor("Recovering temporarily missing audio session",captureFormat)
                        continue
                    }
                    if(retain && verified==effects.keys) {
                        MusicDiagnostics.event("capture_recovery","same confirmed session returned gapMs=$elapsed; resuming without new confirmation")
                        gapStarted=-1L
                    } else {
                        if(monitoring) NativeEngine.getInstance().wavPause()
                        monitoring=false
                        MusicDiagnostics.event("capture_recovery","session changed or verification expired gapMs=$elapsed; fresh confirmation required")
                        releaseEffects()
                    }
                }
                if(effects.values.any { !it.fx.hasControl() || !it.fx.enabled }) {
                    MusicDiagnostics.event("capture_mute","effect control or enabled state lost")
                    error("Original audio suppression lost. Capture stopped.")
                }
                if(current!=effects.keys) {
                    MusicDiagnostics.event("capture_session_change","held=${effects.keys.sorted()} verified=${verified.sorted()}; resetting confirmation")
                    if(monitoring) NativeEngine.getInstance().wavPause()
                    monitoring=false; releaseEffects()
                    if(current.isNotEmpty() && signal && routeAvailable) {
                        for(sid in current) {
                            val fx=DynamicsProcessing(1000,sid,null)
                            try {
                                check(fx.hasControl()) { "Audio effect control is unavailable" }
                                val channels=fx.channelCount
                                check(channels in 1..32) { "Invalid mute effect channel count" }
                                val held=HeldEffect(fx,FloatArray(channels) { fx.getInputGainByChannelIndex(it) },fx.enabled)
                                effects[sid]=held
                                fx.setInputGainAllChannelsTo(-200f)
                                check(fx.setEnabled(true)==AudioEffect.SUCCESS && verifyEffect(held)) {
                                    "Original audio suppression parameters were not accepted"
                                }
                                MusicDiagnostics.event("capture_mute","effect enabled; gain readback verified; channels=$channels; acoustic mute unverified")
                            } catch(e: Exception) {
                                if(sid !in effects) runCatching { fx.release() }
                                throw e
                            }
                        }
                        muteAttachedAt=now; lastMuteCheck=now
                    }
                    continueIfCancelled()
                    if(effects.isNotEmpty()) continue // Discard the block captured before attenuation.
                }
                if(effects.isEmpty()) {
                    val reason=when {
                        privileged && api==null -> "Waiting for Shizuku session inspector"
                        !signal && verified.isEmpty() -> "No permitted PCM signal and no verified player session"
                        !signal -> "No permitted PCM signal from the selected app"
                        verified.isEmpty() -> if(privileged) "PCM received; no verified player session" else
                            "PCM received; no verified session notification. Restart source playback or use Shizuku."
                        verified.size>1 -> "PCM received; multiple player sessions (${verified.size}); monitoring paused"
                        else -> "Waiting for a controllable source session"
                    }
                    waitFor(reason,captureFormat)
                    continue
                }
                if(now-lastMuteCheck>=500) {
                    lastMuteCheck=now
                    if(!effects.values.all(::verifyEffect)) {
                        MusicDiagnostics.event("capture_mute","effect gain readback failed")
                        error("Original audio suppression parameters changed. Capture stopped.")
                    }
                }
                // Valid silent PCM (pause or a quiet passage) is not a capture failure.
                // Still reject an attenuation setup that never yields a usable signal.
                if(!monitoring && muteTicket==0L && !signal && now-lastSignal>5000) {
                    fail("No signal after session attenuation. Original audio restored")
                    break
                }
                if(!monitoring && muteTicket!=0L && confirmedTicket!=muteTicket && now-confirmationStarted>60000)
                    error("Original audio verification timed out. Original audio restored.")
                if(!monitoring) {
                    if(!signal) continue
                    continueIfCancelled()
                    if(!routeAvailable) continue
                    if(now-muteAttachedAt<300) continue
                    if(muteTicket==0L) {
                        muteTicket=++muteSequence
                        confirmationStarted=now
                        MusicDiagnostics.event("capture_mute","awaiting listener verification; processed output paused")
                        waitFor("Check original audio: if silent, tap Confirm original is silent. Otherwise tap Original still audible.",captureFormat)
                    }
                    if(confirmedTicket!=muteTicket) {
                        continue
                    }
                    if(!effects.values.all(::verifyEffect))
                        error("Original audio suppression parameters changed. Capture stopped.")
                    if(verifiedSessions(now)!=effects.keys) continue
                    val device=MusicRoutes.find(ctx,true) ?: continue
                    EqProfiles.apply(ctx,EqProfiles.load(ctx,device),audio.sampleRate)
                    token=WavPlayer.beginLive(ctx,audio.sampleRate,device.id)
                    continueIfCancelled()
                    if(!routeAvailable || routeEpoch.get()!=activeRouteEpoch || verifiedSessions(SystemClock.elapsedRealtime())!=effects.keys) {
                        NativeEngine.getInstance().wavPause()
                        releaseEffects()
                        continue
                    }
                    MusicRoutes.bind(device)
                    NativeEngine.getInstance().wavPlay()
                    monitoring=true; lastWaitReason=""
                    MusicDiagnostics.event("capture_mute","verified session monitoring started ticket=$muteTicket session=${effects.keys.sorted()}")
                    MusicDiagnostics.source(if(privileged) "Shizuku playback capture" else "Playback capture",audio.sampleRate,captureFormat)
                    MusicDiagnostics.capture("processing $captureFormat")
                    message("Processing · $captureFormat")
                }
                continueIfCancelled()
                if(!routeAvailable || routeEpoch.get()!=activeRouteEpoch || verifiedSessions(SystemClock.elapsedRealtime())!=effects.keys) {
                    NativeEngine.getInstance().wavPause()
                    monitoring=false
                    // The next iteration distinguishes a short gap from a changed session.
                    continue
                }
                pcm.position(0)
                val deadline=SystemClock.elapsedRealtime()+750
                WavPlayer.offer(token,pcm,frames) {
                    if(!on.get() || !routeAvailable || routeEpoch.get()!=activeRouteEpoch || verifiedSessions(SystemClock.elapsedRealtime())!=effects.keys) false else {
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
            if(monitoring && WavPlayer.live) NativeEngine.getInstance().wavPause()
            monitoring=false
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
        if(on.compareAndSet(true,false)) {
            MusicDiagnostics.event("capture_failure",reason)
            main.post { terminated(reason) }
        }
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
