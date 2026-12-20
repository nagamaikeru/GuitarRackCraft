// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import android.media.AudioDeviceInfo
import android.os.SystemClock
import android.util.AtomicFile
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import com.varcain.guitarrackcraft.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal object MusicDiagnostics {
    private val executor=Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"Music diagnostics") }
    private val lock=Any()
    private val history=ArrayDeque<JSONObject>()
    // Keep state changes and errors independently of the high-volume PCM/snapshot ring.
    private val criticalHistory=ArrayDeque<JSONObject>()
    private var criticalDropped=0L
    private val periodicKinds=setOf("sample","capture_pcm","capture_sessions","head_tracking_timing","external_head_bridge_timing")
    private var sampler: ScheduledFuture<*>?=null
    private var autoStarted=false
    @Volatile private var journal: AtomicFile?=null
    @Volatile private var previousSession: JSONObject?=null
    private val journalPending=AtomicBoolean(false)
    private var lastJournalMs=0L
    // Only an abridged journal is retained on disk. Full diagnostics stay in
    // the existing bounded memory rings; no raw PCM or native log text.
    fun startAutomatically(context: Context) {
        synchronized(lock) {
            if(autoStarted) return
            autoStarted=true
            runCatching {
                val file=AtomicFile(File(context.noBackupFilesDir,"music-diagnostics-last.json"))
                journal=file
                executor.execute {
                    previousSession=runCatching {
                        file.openRead().use { JSONObject(it.bufferedReader().readText()) }
                    }.getOrNull()
                }
            }
            start()
            event("app_start","automatic recording")
        }
    }
    private fun requestJournal() {
        if(journal==null || !journalPending.compareAndSet(false,true)) return
        executor.execute {
            journalPending.set(false)
            runCatching { writeJournal() }
        }
    }
    private fun writeJournal() {
        val file=journal ?: return
        val snapshot=synchronized(lock) {
            JSONObject().put("version",5).put("appVersion",BuildConfig.VERSION_NAME)
                .put("appVersionCode",BuildConfig.VERSION_CODE).put("startedUnixMs",wallStart)
                .put("savedUnixMs",System.currentTimeMillis())
                .put("expiredCriticalRecords",criticalDropped+maxOf(0,criticalHistory.size-256))
                .put("criticalEvents",JSONArray(criticalHistory.toList().takeLast(256)))
                .put("lastSample",history.lastOrNull { it.optString("kind")=="sample" } ?: JSONObject.NULL)
        }
        lastJournalMs=SystemClock.elapsedRealtime()
        val out=file.startWrite()
        try {
            out.write(snapshot.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch(e: Exception) {
            file.failWrite(out)
            throw e
        }
    }
    private var wallStart=0L
    private var monoStart=0L
    private var dropped=0L
    @Volatile var recording=false
        private set
    @Volatile var source="idle"
        private set
    @Volatile var decoded="unknown"
        private set
    @Volatile var sourceRate=0
        private set
    @Volatile var projection="inactive"
        private set
    @Volatile var capture="inactive"
        private set

    @Volatile private var targetApp="none"
    @Volatile private var targetMode="none"
    private fun appLabel(pkg: String)=when(pkg) {
        "com.apple.android.music" -> "Apple Music"
        "com.google.android.youtube" -> "YouTube"
        "com.google.android.apps.youtube.music" -> "YouTube Music"
        else -> "other"
    }
    fun target(pkg: String, privileged: Boolean, exclusive: Boolean=false) {
        targetApp=appLabel(pkg)
        targetMode=if(exclusive) "shizuku-exclusive" else if(privileged) "shizuku" else "standard"
        event("capture_target","app=$targetApp mode=$targetMode")
    }
    fun targetStopped() {
        event("capture_target","stopped app=$targetApp mode=$targetMode")
        targetApp="none"; targetMode="none"
    }

    private val keys=listOf(
        "processingHz","vstConfiguredHz","androidStreamHz","androidHardwareHz","vstBlockFrames",
        "androidCapacityFrames","androidBufferFrames","inputQueueFrames","outputQueueFrames",
        "inputMinimumFrames","outputMinimumFrames","averageRenderUs","maxRenderUs","averageVstChainUs",
        "maxVstChainUs","deadlineMisses","routeXRuns","underrunEvents","captureOverruns","starvedFrames",
        "inputClippedSamples","outputClippedSamples","vstErrors","nonFiniteOutputSamples","producerBackpressure",
        "lateAndroidCallbacks","prefetchFrames","engineError","renderNice","ringCapacityFrames",
        "clippedInputBlocks","clippedOutputCallbacks",
        "chainBypass","wavBypassChain","nativePlaying","nativeRouteMuted","nativeLoaded",
        "renderedFrames","processedBlocks","bypassBlocks","deliveredFrames",
        "prePluginPeakMicro","postPluginPeakMicro","deliveredPeakMicro","pluginDifferencePeakMicro","outputCallbacks",
        "outputStreamState","outputReused","outputStateAtReuse","outputOpenResult","outputStartResult",
        "outputStreamGeneration","outputErrorBeforeClose","outputErrorAfterClose","outputErrorCount",
        "outputLifetimeCallbacks","outputLastCallbackAgeMs","outputEngineRunning","outputServing","outputWorkerOn",
        "inputQueueLimitFrames","outputRenderTargetFrames","offerRejectCode","outputStateBeforeClose","outputCallbacksAtOpen",
        "headTrackingAudioProfile","aaudioLowLatencyGranted","androidBurstFrames","androidCallbackRequestFrames"
    )

    fun source(format: String, rate: Int, pcm: String) {
        source=format; sourceRate=rate; decoded=pcm
        event("source","format=$format inputHz=$rate pcm=$pcm")
    }
    fun capture(state: String) { capture=state; event("capture",state) }
    fun projection(state: String) { projection=state; event("projection",state) }
    fun route(event: String, device: AudioDeviceInfo?=null) {
        val type=when(device?.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID -> "Bluetooth"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
            else -> "unknown"
        }
        event("route","$event $type")
    }
    fun now(): JSONObject {
        val nums=if(EngineInitHelper.initialized) NativeEngine.getInstance().nativeMusicDiagnostics() else LongArray(keys.size)
        val snapshot=JSONObject()
        for(i in keys.indices) snapshot.put(keys[i],nums.getOrElse(i){-1})
        snapshot.put("nativeTelemetryFields",nums.size)
        if(nums.getOrElse(0){0}>0) {
            val hz=nums[0].toDouble()
            snapshot.put("postDspQueueMs",nums[8]*1000/hz)
                .put("androidBufferCapacityEstimateMs",nums[6]*1000/hz)
        }
        snapshot.put("appVersion",BuildConfig.VERSION_NAME).put("appVersionCode",BuildConfig.VERSION_CODE)
        snapshot.put("targetApp",targetApp).put("targetMode",targetMode)
        snapshot.put("deviceManufacturer",android.os.Build.MANUFACTURER)
            .put("deviceModel",android.os.Build.MODEL).put("androidSdk",android.os.Build.VERSION.SDK_INT)
        snapshot.put("engineInitialized",EngineInitHelper.initialized)
        if(EngineInitHelper.initialized) {
            val native=NativeEngine.getInstance()
            snapshot.put("rackPluginCount",runCatching { native.nativeGetRackSize() }.getOrDefault(-1))
            snapshot.put("requestedOutputDeviceId",MusicRoutes.selectedId)
            snapshot.put("reportedOutputDeviceId",runCatching { native.nativeMusicReportedDevice() }.getOrDefault(-1))
        }
        val budget=if(nums[0]>0) nums[4]*1_000_000.0/nums[0] else 0.0
        snapshot.put("averageRenderLoadPct",if(budget>0) nums[11]*100/budget else 0)
        snapshot.put("maxRenderLoadPct",if(budget>0) nums[12]*100/budget else 0)
        snapshot.put("sourceFormat",source).put("sourceHz",sourceRate).put("decodedPcm",decoded)
        snapshot.put("inputGainDb",MusicControls.gains.value.input).put("outputGainDb",MusicControls.gains.value.output)
        snapshot.put("capture",capture).put("projection",projection).put("shizukuAdbAuthorized",LiveInput.shizukuReady())
        return snapshot
    }
    private fun add(kind: String,payload: JSONObject) {
        synchronized(lock) {
            if(!recording) return
            if(history.size>=6000) { history.removeFirst(); dropped++ }
            val record=JSONObject().put("ms",SystemClock.elapsedRealtime()-monoStart).put("kind",kind).put("data",payload)
            history.add(record)
            if(kind !in periodicKinds || (kind=="capture_sessions" &&
                    !payload.optString("value").startsWith("verifiedCount="))) {
                if(criticalHistory.size>=3000) { criticalHistory.removeFirst(); criticalDropped++ }
                criticalHistory.add(record)
            }
        }
    }
    // Events accept technical labels only. Target app is an allowlisted label; no filenames, addresses, stack traces or PCM.
    fun event(kind: String,value: String) {
        if(recording) {
            add(kind,JSONObject().put("value",value))
            if(kind=="app_start" || kind=="wine_staging" || kind=="vst_installer" || kind=="recording") requestJournal()
        }
    }
    // Immediate numeric snapshot, independent of 1-second samples. Do not export PCM,
    // arbitrary exception messages, file names or stack traces from another app.
    fun checkpoint(stage: String,queueBlocks: Int,detail: String="") {
        if(!recording) return
        val payload=JSONObject().put("stage",stage).put("queueBlocks",queueBlocks).put("detail",detail)
            .put("appVersion",BuildConfig.VERSION_NAME).put("appVersionCode",BuildConfig.VERSION_CODE)
        runCatching {
            val nums=NativeEngine.getInstance().nativeMusicDiagnostics()
            for(i in keys.indices) payload.put(keys[i],nums.getOrElse(i){-1})
            payload.put("nativeTelemetryFields",nums.size)
        }.onFailure { payload.put("snapshotError",it.javaClass.simpleName) }
        add("output_checkpoint",payload)
    }
    fun start() {
        synchronized(lock) {
            if(recording) return
            history.clear(); dropped=0; criticalHistory.clear(); criticalDropped=0
            wallStart=System.currentTimeMillis(); monoStart=SystemClock.elapsedRealtime()
            recording=true
            sampler=executor.scheduleWithFixedDelay({
                runCatching { add("sample",now()) }
                if(journal!=null && SystemClock.elapsedRealtime()-lastJournalMs>=15_000L) {
                    runCatching { writeJournal() }
                }
            },0,1000,TimeUnit.MILLISECONDS)
        }
        event("recording","started")
    }
    fun stop() {
        synchronized(lock) {
            if(!recording) return
            event("recording","stopped")
            recording=false
            sampler?.cancel(false); sampler=null
        }
    }
    fun reset() {
        if(EngineInitHelper.initialized) NativeEngine.getInstance().nativeResetMusicDiagnostics()
        event("statistics","reset")
    }
    fun export(cacheDir: java.io.File?=null): String {
        val exported=synchronized(lock) {
            JSONObject().put("version",5).put("appVersion",BuildConfig.VERSION_NAME)
                .put("appVersionCode",BuildConfig.VERSION_CODE).put("startedUnixMs",wallStart)
                .put("expiredRecords",dropped).put("events",JSONArray(history.toList()))
                .put("expiredCriticalRecords",criticalDropped).put("criticalEvents",JSONArray(criticalHistory.toList()))
        }
        if(cacheDir!=null) {
            val hosts=runCatching { HostDiagnosticSummary.collect(cacheDir,exported.optLong("startedUnixMs")) }
                .getOrElse { JSONObject().put("readError",it.javaClass.simpleName) }
            exported.put("wineHostDiagnostics",hosts)
        }
        previousSession?.let { exported.put("previousSession",it) }
        return exported.put("current",now()).toString(2)
    }
}
