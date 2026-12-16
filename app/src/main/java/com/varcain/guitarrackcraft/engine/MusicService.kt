// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.media.*
import android.media.projection.MediaProjectionManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.*
import android.util.Log
import com.varcain.guitarrackcraft.MainActivity
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class MusicService : Service() {
    private val main=Handler(Looper.getMainLooper())
    private val control=Executors.newSingleThreadExecutor()
    private val routeGeneration=AtomicLong()
    private lateinit var audio: AudioManager
    private lateinit var session: MediaSession
    private lateinit var wake: PowerManager.WakeLock
    private lateinit var focus: AudioFocusRequest
    private var haveFocus=false
    private var resumeOnGain=false
    private var waiting=false
    private var recovering=false
    private var capture: MusicCapture?=null
    private var captureUidPackage: String?=null
    private var captureGeneration=0L
    private var isForeground=false
    private var alive=true
    private var lastState=""
    private var lastDiagnostic=0L

    private val changes=object: AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(devices: Array<AudioDeviceInfo>) {
            devices.filter { MusicRoutes.isPrivate(it) }.forEach { MusicDiagnostics.route("device disconnected",it) }
            if(devices.any { it.id==MusicRoutes.selectedId }) lostRoute()
        }
        override fun onAudioDevicesAdded(devices: Array<AudioDeviceInfo>) {
            devices.filter { MusicRoutes.isPrivate(it) }.forEach { MusicDiagnostics.route("device connected",it) }
            if(waiting) tryRoute()
        }
    }
    private val noisy=object: BroadcastReceiver() {
        override fun onReceive(ctx: Context,intent: Intent) { lostRoute() }
    }
    private val focusListener=AudioManager.OnAudioFocusChangeListener { value ->
        when(value) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if(resumeOnGain && !waiting) WavPlayer.playWithFocus()
                resumeOnGain=false
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                resumeOnGain=WavPlayer.wantPlay; WavPlayer.pauseNative()
            }
            AudioManager.AUDIOFOCUS_LOSS -> { WavPlayer.pauseNative(); releaseFocus() }
        }
        update()
    }

    override fun onCreate() {
        super.onCreate(); active=true; instance=this
        WavPlayer.attach(this)
        audio=getSystemService(AudioManager::class.java)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL,"Music Stereo",NotificationManager.IMPORTANCE_LOW))
        wake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"GuitarRackCraft:music").apply { setReferenceCounted(false) }
        focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(focusListener,main).build()
        session=MediaSession(this,"Music Stereo").apply {
            setCallback(object: MediaSession.Callback() {
                override fun onPlay() { startFile() }
                override fun onPause() { pauseFile() }
                override fun onStop() { stopSelf() }
                override fun onSeekTo(pos: Long) { if(capture==null) WavPlayer.seek(pos/1000.0) }
            })
            isActive=true
        }
        audio.registerAudioDeviceCallback(changes,main)
        val filter=IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if(Build.VERSION.SDK_INT>=33) registerReceiver(noisy,filter,Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(noisy,filter)
        main.post(tick)
    }
    override fun onBind(intent: Intent?): IBinder?=null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        val projecting=intent?.action==CAPTURE || (intent?.action!=LOOPBACK && capture is LiveInput)
        try {
            foreground(projecting)
            when(intent?.action) {
                PLAY -> startFile()
                PAUSE -> pauseFile()
                STOP -> stopSelf()
                LOOPBACK -> {
                    check(Build.VERSION.SDK_INT>=31 && LiveInput.shizukuReady())
                    routeGeneration.incrementAndGet(); waiting=false
                    captureGeneration++
                    capture?.close(); capture=null; WavPlayer.unload(); releaseFocus()
                    val d=MusicRoutes.find(this) ?: error("Connect headphones or enable speaker output")
                    MusicRoutes.bind(d)
                    MusicDiagnostics.route("loopback output selected",d)
                    val pkg=requireNotNull(intent.getStringExtra("pkg"))
                    captureUidPackage=pkg
                    val format=CaptureFormats.exclusiveIndex(intent.getIntExtra("exclusiveFormat",CaptureFormats.exclusiveCompatibilityIndex))
                    MusicDiagnostics.target(pkg,true,true)
                    startLoopbackAttempt(pkg,format,d.id,0)
                }
                CAPTURE -> {
                    check(Build.VERSION.SDK_INT>=29)
                    routeGeneration.incrementAndGet(); waiting=false
                    captureGeneration++
                    capture?.close(); capture=null; WavPlayer.unload(); releaseFocus()
                    val d=MusicRoutes.find(this) ?: error("Connect headphones or enable speaker output")
                    MusicRoutes.bind(d)
                    MusicDiagnostics.route("capture output selected",d)
                    val grant=requireNotNull(intent.getParcelableExtra<Intent>("grant"))
                    val mp=requireNotNull(getSystemService(MediaProjectionManager::class.java)
                        .getMediaProjection(Activity.RESULT_OK,grant))
                    val pkg=requireNotNull(intent.getStringExtra("pkg"))
                    captureUidPackage=pkg
                    val version=++captureGeneration
                    val prefs=getSharedPreferences("music",0)
                    val format=prefs.getInt("captureRetryFormat",prefs.getInt("capturePreferredFormat",0))
                    prefs.edit().remove("captureRetryFormat").apply()
                    MusicDiagnostics.projection("authorized")
                    MusicDiagnostics.source(if(intent.getBooleanExtra("shizuku",false)) "Shizuku playback capture" else "Playback capture",0,"negotiating")
                    val live=try {
                        LiveInput(this,mp,pkg,intent.getBooleanExtra("shizuku",false),format,
                            { msg -> main.post { if(version==captureGeneration) { status=msg; update() } } },
                            { reason -> if(version==captureGeneration) { status=reason; stopSelf() } })
                    } catch(e: Exception) { mp.stop(); throw e }
                    capture=live; live.start(); status="Waiting for $pkg"
                }
            }
            update()
        } catch(e: Exception) { status=e.message ?: "Unable to start music"; Log.e("MusicService",status,e); stopSelf() }
        return START_NOT_STICKY
    }
    private fun startLoopbackAttempt(pkg: String,format: Int,deviceId: Int,attempt: Int) {
        val version=++captureGeneration
        MusicDiagnostics.projection("not required (exclusive loopback)")
        MusicDiagnostics.event("capture_attempt","exclusive attempt=${attempt+1}")
        val next=LoopbackInput(this,pkg,format,attempt>0,
            { msg -> main.post { if(version==captureGeneration) { status=msg; update() } } },
            { reason ->
                if(version==captureGeneration) {
                    if(LoopbackProtocol.retryStartup(attempt,reason) &&
                        LiveInput.shizukuReady() && MusicRoutes.find(this,true)?.id==deviceId) {
                        // The source service has explicitly reported policy restoration.
                        // Invalidate callbacks, destroy that owner, then start a fresh attempt.
                        val retryVersion=++captureGeneration
                        val routeVersion=routeGeneration.get()
                        capture?.close()
                        status="Recovering exclusive loopback (2/2)"
                        MusicDiagnostics.event("capture_retry","startup IPC overflow; policy restored; retry scheduled")
                        update()
                        main.postDelayed({
                            if(alive && retryVersion==captureGeneration && routeVersion==routeGeneration.get()) {
                                if(!LiveInput.shizukuReady() || MusicRoutes.find(this,true)?.id!=deviceId) {
                                    status="Exclusive retry cancelled: output or permission changed"
                                    MusicDiagnostics.event("capture_retry","cancelled: output or permission changed")
                                    stopSelf()
                                } else {
                                    try { startLoopbackAttempt(pkg,format,deviceId,attempt+1); update() }
                                    catch(e: Exception) {
                                        status="Exclusive retry failed"
                                        MusicDiagnostics.event("capture_retry","failed: ${e.javaClass.simpleName}")
                                        stopSelf()
                                    }
                                }
                            }
                        },LoopbackProtocol.STARTUP_RETRY_DELAY_MS)
                    } else { status=reason; stopSelf() }
                }
            })
        capture=next
        status=if(attempt==0) "Preparing exclusive loopback" else "Retrying exclusive loopback"
        next.start()
    }
    private fun startFile() {
        if(capture!=null || !WavPlayer.canPlay()) return
        if(!haveFocus) haveFocus=audio.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if(!haveFocus) { status="Audio focus unavailable"; WavPlayer.pauseNative(); return }
        if(!WavPlayer.track.value.ready) { WavPlayer.playWithFocus(); return }
        val device=MusicRoutes.find(this,true)
        if(device==null) { lostRoute(); WavPlayer.wantPlay=true; return }
        if(!AudioEngine.isRunning() || waiting || device.id!=MusicRoutes.selectedId) {
            WavPlayer.wantPlay=true; waiting=true; tryRoute(); return
        }
        status=""; WavPlayer.playWithFocus(); update()
    }
    private fun pauseFile() {
        if(capture!=null) { stopSelf(); return }
        WavPlayer.pauseNative(); releaseFocus(); update()
    }
    private fun releaseFocus() {
        if(haveFocus) audio.abandonAudioFocusRequest(focus)
        haveFocus=false; resumeOnGain=false
    }
    private fun lostRoute() {
        if(!active) return
        routeGeneration.incrementAndGet()
        val exclusive=capture is LoopbackInput
        capture?.routeAvailable=false
        NativeEngine.getInstance().nativeMusicRoute(-1)
        if(exclusive) {
            MusicDiagnostics.route("exclusive loopback stopped: output lost")
            stopSelf()
            return
        }
        waiting=true; status="Waiting for the selected headphones"
        MusicDiagnostics.route("output lost")
        update()
    }
    private fun tryRoute() {
        if(recovering || !waiting) return
        val d=MusicRoutes.find(this,true) ?: return
        val token=routeGeneration.get()
        recovering=true
        control.execute {
            val ok=NativeEngine.getInstance().nativeMusicRoute(d.id)
            main.post {
                recovering=false
                if(!alive) return@post
                if(token!=routeGeneration.get() || MusicRoutes.find(this,true)?.id!=d.id) {
                    NativeEngine.getInstance().nativeMusicRoute(-1); return@post
                }
                if(ok) {
                    MusicRoutes.bind(d); waiting=false; status=""
                    MusicDiagnostics.route("output reopened",d)
                    capture?.routeAvailable=true
                    if(capture==null && WavPlayer.wantPlay) startFile()
                    update()
                }
            }
        }
    }
    private val tick=object: Runnable {
        override fun run() {
            if(!alive) return
            if(isForeground) {
                val stats=NativeEngine.getInstance().nativeMusicStats()
                // During exclusive startup the previous session may still expose its VST error.
                // The new worker reports initialization failure itself; enforce errors once it monitors PCM.
                if(stats[0]==1 && (capture !is LoopbackInput || capture?.monitoring==true)) {
                    status="VST stopped responding. Reopen the plugin and reload the source"
                    WavPlayer.pauseNative()
                    if(capture is LoopbackInput) { stopSelf(); return }
                }
                // Waiting for initial session verification intentionally has no live output yet.
                val shouldOutput=WavPlayer.wantPlay || capture?.monitoring==true
                if(!waiting && shouldOutput) {
                    val reported=NativeEngine.getInstance().nativeMusicReportedDevice()
                    if(!AudioEngine.isRunning()) lostRoute()
                    else if(reported>0 && MusicRoutes.selectedId>0 && reported!=MusicRoutes.selectedId) {
                        MusicDiagnostics.event("route_mismatch","expected=${MusicRoutes.selectedId} reported=$reported")
                        lostRoute()
                    }
                }
                if(waiting) tryRoute()
                if(capture==null && WavPlayer.wantPlay && WavPlayer.finished() && !waiting) {
                    if(WavPlayer.repeat) WavPlayer.seek(0.0)
                    else { WavPlayer.pauseNative(); releaseFocus() }
                }
                if(SystemClock.elapsedRealtime()-lastDiagnostic>=5000) {
                    lastDiagnostic=SystemClock.elapsedRealtime()
                    Log.i("MusicDiagnostics","rate=${AudioEngine.getSampleRate()} route=${MusicRoutes.selectedId} input=${stats[1]} output=${stats[2]} starvedFrames=${stats[3]} xruns=${AudioEngine.getXRunCount()} renderLoad=${AudioEngine.getCpuLoad()} error=${stats[0]}")
                }
                update()
            }
            main.postDelayed(this,500)
        }
    }
    private fun foreground(projecting: Boolean) {
        val info=notification()
        if(Build.VERSION.SDK_INT>=29) {
            var type=ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if(projecting) type=type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            startForeground(ID,info,type)
        } else startForeground(ID,info)
        isForeground=true
    }
    private fun update() {
        if(!isForeground || !alive) return
        val playing=!waiting && (WavPlayer.isPlaying() || capture!=null)
        if(playing && !wake.isHeld) wake.acquire()
        if(!playing && wake.isHeld) wake.release()
        val key="$playing|${WavPlayer.wantPlay}|${status}|${WavPlayer.track.value.name}|${capture!=null}"
        val code=if(waiting) PlaybackState.STATE_BUFFERING else if(playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions=PlaybackState.ACTION_STOP or if(capture==null)
            (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO) else 0L
        session.setPlaybackState(PlaybackState.Builder().setActions(actions).setState(code,
            (WavPlayer.getPositionSec()*1000).toLong(),if(playing) 1f else 0f).build())
        if(key!=lastState) {
            lastState=key
            session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE,title())
                .putLong(MediaMetadata.METADATA_KEY_DURATION,(WavPlayer.getDurationSec()*1000).toLong()).build())
            getSystemService(NotificationManager::class.java).notify(ID,notification())
        }
    }
    private fun title()=captureUidPackage ?: WavPlayer.track.value.name.ifBlank { "Music Stereo" }
    private fun notification(): Notification {
        val flags=PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),flags)
        fun command(action: String)=PendingIntent.getService(this,action.hashCode(),Intent(this,MusicService::class.java).setAction(action),flags)
        val b=Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title()).setContentText(status.ifBlank { "Guitar RackCraft Music Stereo" }).setContentIntent(open)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0))
            .setOnlyAlertOnce(true)
        if(capture==null) {
            val playing=WavPlayer.wantPlay
            b.addAction(if(playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if(playing) "Pause" else "Play",command(if(playing) PAUSE else PLAY))
        }
        b.addAction(android.R.drawable.ic_menu_close_clear_cancel,"Stop",command(STOP))
        return b.build()
    }
    override fun onDestroy() {
        alive=false; isForeground=false; instance=null; active=false
        routeGeneration.incrementAndGet()
        main.removeCallbacksAndMessages(null)
        audio.unregisterAudioDeviceCallback(changes); unregisterReceiver(noisy)
        captureGeneration++
        capture?.close(); capture=null
        MusicDiagnostics.targetStopped()
        WavPlayer.pauseNative(); releaseFocus()
        if(wake.isHeld) wake.release()
        session.release(); control.shutdownNow()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL="music_playback"
        private const val ID=708
        private const val PLAY="music.play"
        private const val PAUSE="music.pause"
        private const val STOP="music.stop"
        private const val CAPTURE="music.capture"
        private const val LOOPBACK="music.loopback"
        @Volatile var active=false; private set
        @Volatile var status=""; internal set
        @Volatile private var instance: MusicService?=null
        fun play(c: Context) { c.startForegroundService(Intent(c,MusicService::class.java).setAction(PLAY)) }
        fun userPaused(c: Context) { instance?.let { s -> s.main.post { if(s.capture==null) s.pauseFile() } } }
        fun stop(c: Context) { c.stopService(Intent(c,MusicService::class.java)) }
        fun confirmOriginalSilent(): Boolean = instance?.capture?.confirmOriginalSilent() ?: false
        fun reportOriginalAudible(): Boolean = instance?.capture?.reportOriginalAudible() ?: false
        fun loopback(c: Context,pkg: String,format: Int=CaptureFormats.exclusiveCompatibilityIndex) {
            c.startForegroundService(Intent(c,MusicService::class.java).setAction(LOOPBACK)
                .putExtra("pkg",pkg).putExtra("exclusiveFormat",CaptureFormats.exclusiveIndex(format)))
        }
        fun capture(c: Context,pkg: String,shizuku: Boolean,grant: Intent) {
            c.startForegroundService(Intent(c,MusicService::class.java).setAction(CAPTURE)
                .putExtra("pkg",pkg).putExtra("shizuku",shizuku).putExtra("grant",grant))
        }
        fun stopCaptureForFile(c: Context) {
            instance?.let { s -> if(s.capture!=null) {
                s.captureGeneration++
                s.capture?.close(); s.capture=null; s.captureUidPackage=null
                s.foreground(false); s.update()
            } }
        }
    }
}
