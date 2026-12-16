// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

object WavPlayer {
    data class Track(val name: String="",val ready: Boolean=false,val error: String?=null)
    val track=MutableStateFlow(Track())
    private val executor=Executors.newSingleThreadExecutor { r -> Thread(r,"Music decode") }
    private val generation=AtomicLong()
    private var task: Future<*>?=null
    private val native get()=NativeEngine.getInstance()
    @Volatile private var source: Uri?=null
    @Volatile private var app: Context?=null
    @Volatile internal var wantPlay=false
    @Volatile internal var repeat=false
    @Volatile internal var live=false
    @Volatile private var readyToken=-1L
    @Volatile private var eofToken=-1L

    internal fun attach(ctx: Context) {
        app=ctx.applicationContext
        MusicControls.restoreGains(ctx)
    }
    @Synchronized fun load(ctx: Context,path: String,name: String) {
        attach(ctx)
        MusicService.stopCaptureForFile(ctx)
        val parsed=Uri.parse(path)
        val uri=if(parsed.scheme=="content" || parsed.scheme=="file") parsed else Uri.fromFile(File(path))
        source=uri; live=false; wantPlay=false
        submit(uri,name,0.0,false)
    }
    @Synchronized private fun submit(uri: Uri,name: String,seconds: Double,resume: Boolean) {
        val ctx=requireNotNull(app)
        val token=generation.incrementAndGet()
        task?.cancel(true)
        native.wavPause()
        track.value=Track(name)
        wantPlay=resume
        task=executor.submit {
            try {
                val sink=object: PcmSink {
                    override fun checkActive() {
                        if(generation.get()!=token || Thread.currentThread().isInterrupted) throw CancellationException()
                    }
                    override fun begin(rate: Int,startFrame: Long,duration: Double) {
                        checkActive()
                        val device=MusicRoutes.find(ctx) ?: error("Connect headphones or enable the speaker in Music settings")
                        EqProfiles.apply(ctx,EqProfiles.load(ctx,device),rate)
                        val buffering=MusicControls.buffer(ctx,false)
                        check(native.nativeBeginMusic(token,rate,startFrame,duration,device.id,
                            buffering.millis,buffering.frames,false)) {
                            if(native.nativeMusicStats()[0]==4) "EQ filter does not match $rate Hz"
                            else "Unable to open $rate Hz stereo on ${device.productName} or configure the VST" }
                        checkActive()
                        MusicRoutes.bind(device)
                        MusicDiagnostics.route("file output selected",device)
                        readyToken=token; track.value=Track(name,true)
                        if(wantPlay) native.wavPlay()
                    }
                    override fun write(pcm: ByteBuffer,frames: Int)=offer(token,pcm,frames)
                }
                AudioFileDecoder.stream(ctx,uri,seconds,sink)
                sink.checkActive()
                native.nativeEndMusic(token)
                eofToken=token
            } catch(_: CancellationException) {
            } catch(_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch(e: Exception) {
                if(generation.get()==token) { MusicDiagnostics.event("decode_error",e.javaClass.simpleName); wantPlay=false; native.wavPause(); track.value=Track(name,error=e.message ?: "Audio decode failed"); Log.e("MusicDecode",name,e) }
            }
        }
    }
    internal fun offer(token: Long,pcm: ByteBuffer,frames: Int, keepWaiting: ()->Boolean = { true }) {
        var off=0
        while(off<frames) {
            if(generation.get()!=token || Thread.currentThread().isInterrupted) throw CancellationException()
            val n=native.nativeOfferMusic(token,pcm,off,frames-off)
            if(n<0) error("Music render worker stopped")
            if(n==0) {
                if(!keepWaiting()) return
                Thread.sleep(3)
            } else off+=n
        }
    }
    @Synchronized internal fun beginLive(ctx: Context,rate: Int,device: Int,stableBluetoothRetry: Boolean=false): Long {
        attach(ctx); val id=generation.incrementAndGet(); task?.cancel(true); source=null
        wantPlay=false; readyToken=-1; track.value=Track()
        val buffering=MusicControls.buffer(ctx,true)
        val outputFrames=if(stableBluetoothRetry && buffering.mode==MusicControls.Mode.HEAD_TRACKING)
            MusicControls.HEAD_TRACKING_SHARED_RETRY else buffering.frames
        if(outputFrames==MusicControls.HEAD_TRACKING_SHARED_RETRY)
            MusicDiagnostics.event("capture_retry","Bluetooth retry: standard shared AAudio; head tracking retained")
        check(native.nativeBeginMusic(id,rate,0,0.0,device,buffering.millis,outputFrames,true)) { "Capture or EQ format unavailable at $rate Hz" }
        live=true
        return id
    }
    @Synchronized fun seek(positionSec: Double) {
        val uri=source ?: return
        if(!positionSec.isFinite()) return
        submit(uri,track.value.name,positionSec.coerceAtLeast(0.0),wantPlay)
    }
    @Synchronized fun restart() {
        val uri=source ?: return
        submit(uri,track.value.name,0.0,false)
        play()
    }
    fun play() {
        if(source==null) return
        app?.let { MusicService.play(it) }
    }
    internal fun canPlay()=source!=null && track.value.error==null
    internal fun playWithFocus() {
        if(!canPlay() || live) return
        if(finished()) { wantPlay=true; seek(0.0); return }
        wantPlay=true
        if(track.value.ready) native.wavPlay()
    }
    fun pause() {
        wantPlay=false; native.wavPause()
        app?.let { MusicService.userPaused(it) }
    }
    internal fun pauseNative() { wantPlay=false; native.wavPause() }
    internal fun finished()=readyToken==generation.get() && eofToken==readyToken &&
        !native.isWavPlaying() && native.nativeMusicStats()[2]==0 && native.nativeMusicStats()[1]==0
    @Synchronized internal fun releaseLive(token: Long) {
        if(live && generation.get()==token) unload()
    }
    @Synchronized fun unload() {
        val token=generation.incrementAndGet()
        task?.cancel(true); source=null; wantPlay=false; live=false
        readyToken=-1; eofToken=-1; track.value=Track()
        native.wavPause()
        executor.execute { if(generation.get()==token) native.unloadWav() }
    }
    fun getDurationSec()=native.getWavDurationSec()
    fun getPositionSec()=native.getWavPositionSec()
    fun isPlaying()=native.isWavPlaying()
    fun isLoaded()=track.value.ready
}
