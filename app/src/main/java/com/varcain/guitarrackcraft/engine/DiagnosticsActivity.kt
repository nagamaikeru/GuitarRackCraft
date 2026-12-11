// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

class DiagnosticsActivity : Activity() {
    private val io=Executors.newSingleThreadExecutor()
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var metrics: TextView
    private lateinit var state: TextView
    private lateinit var status: TextView
    private lateinit var mark: Button
    private val tick=object : Runnable {
        override fun run() {
            val o=MusicDiagnostics.now()
            state.text=if(MusicDiagnostics.recording) "Recording · 500 ms samples" else "Recording stopped"
            mark.isEnabled=MusicDiagnostics.recording
            fun rate(key: String)=o.optLong(key).takeIf { it>0 }?.let { "$it Hz" } ?: "unknown"
            fun n(key: String)=o.optLong(key).toString()
            fun load(key: String)=String.format(Locale.ROOT,"%.1f%%",o.optDouble(key))
            metrics.text=buildString {
                appendLine("${o.optString("sourceFormat")}   ${rate("sourceHz")}   ${o.optString("decodedPcm")}")
                appendLine("Processing ${rate("processingHz")}  ·  VST ${rate("vstConfiguredHz")}")
                appendLine("Android stream ${rate("androidStreamHz")}  ·  HAL ${rate("androidHardwareHz")}")
                appendLine("VST block ${n("vstBlockFrames")}  ·  Android buffer ${n("androidBufferFrames")}/${n("androidCapacityFrames")} frames")
                appendLine("Input FIFO ${n("inputQueueFrames")}  ·  min ${n("inputMinimumFrames")}")
                appendLine("Output FIFO ${n("outputQueueFrames")}  ·  min ${n("outputMinimumFrames")}  ·  target ${n("prefetchFrames")}")
                appendLine("Render load avg ${load("averageRenderLoadPct")}  ·  max ${load("maxRenderLoadPct")}")
                appendLine("VST chain avg ${n("averageVstChainUs")} μs  ·  max ${n("maxVstChainUs")} μs")
                appendLine("Deadlines ${n("deadlineMisses")}  ·  late callbacks ${n("lateAndroidCallbacks")}")
                appendLine("XRuns ${n("routeXRuns")}  ·  underruns ${n("underrunEvents")}  ·  capture overruns ${n("captureOverruns")}")
                appendLine("Starved frames ${n("starvedFrames")}  ·  VST errors ${n("vstErrors")}")
                appendLine("Input ${o.optDouble("inputGainDb")} dB · clips ${n("inputClippedSamples")}")
                appendLine("Output ${o.optDouble("outputGainDb")} dB · clips ${n("outputClippedSamples")}")
                appendLine("Target ${o.optString("targetApp")} · ${o.optString("targetMode")}")
                appendLine("Chain bypass ${n("chainBypass")} · WAV bypass ${n("wavBypassChain")} · plugins ${n("rackPluginCount")}")
                appendLine("Processed blocks ${n("processedBlocks")} · bypass blocks ${n("bypassBlocks")}")
                appendLine("Rendered frames ${n("renderedFrames")} · delivered frames ${n("deliveredFrames")}")
                appendLine("Native playing ${n("nativePlaying")} · route muted ${n("nativeRouteMuted")}")
                fun peak(key: String)=o.optLong(key,-1).let { v -> if(v<0) "unknown" else String.format(Locale.ROOT,"%.6f",v/1000000.0) }
                appendLine("Peak pre-plugin ${peak("prePluginPeakMicro")} · post-plugin ${peak("postPluginPeakMicro")}")
                appendLine("Peak delivered ${peak("deliveredPeakMicro")} · plugin difference ${peak("pluginDifferencePeakMicro")}")
                appendLine("Capture ${o.optString("capture")}")
                appendLine("MediaProjection ${o.optString("projection")}  ·  Shizuku ADB ${o.optBoolean("shizukuAdbAuthorized")}")
            }
            handler.postDelayed(this,500)
        }
    }
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        title="Diagnostics"
        val content=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            val p=(16*resources.displayMetrics.density).toInt()
            setPadding(p,p,p,p)
        }
        fun action(label: String,block: ()->Unit)=Button(this).apply {
            text=label; setOnClickListener { block() }; content.addView(this)
        }
        fun line()=TextView(this).also { content.addView(it) }
        state=line(); status=line()
        action("Start Diagnostic Recording") { MusicDiagnostics.start(); status.text="Recording started" }
        action("Stop Diagnostic Recording") { MusicDiagnostics.stop(); status.text="Recording stopped" }
        mark=action("Mark Noise Event") { MusicDiagnostics.event("marker","noise"); status.text="Noise event marked" }
        action("Mark Original / Double Audio") { MusicDiagnostics.event("marker","original_or_double_audio"); status.text="Original/double audio marked" }
        action("Mark Gain Has No Audible Effect") { MusicDiagnostics.event("marker","gain_no_audible_effect"); status.text="Gain issue marked" }
        action("Export Diagnostic Log") {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json").putExtra(Intent.EXTRA_TITLE,"GRC-diagnostics.json"),99)
        }
        action("Share Diagnostic Log") { share() }
        action("Reset Statistics") { MusicDiagnostics.reset(); status.text="Statistics reset" }
        metrics=line()
        setContentView(ScrollView(this).apply { addView(content) })
    }
    override fun onStart() { super.onStart(); handler.post(tick) }
    override fun onStop() { handler.removeCallbacks(tick); super.onStop() }
    override fun onDestroy() { io.shutdown(); super.onDestroy() }
    private fun background(action: ()->Unit) {
        io.execute {
            try { action() } catch(_: Exception) { runOnUiThread { if(!isDestroyed) status.text="Could not write diagnostic log" } }
        }
    }
    private fun share()=background {
        val dir=File(cacheDir,"diagnostics").apply { mkdirs() }
        val file=File(dir,"GRC-diagnostics.json")
        file.writeText(MusicDiagnostics.export(cacheDir))
        val uri=FileProvider.getUriForFile(this,"${applicationContext.packageName}.fileprovider",file)
        runOnUiThread {
            if(!isDestroyed) startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type="application/json"; putExtra(Intent.EXTRA_STREAM,uri)
                clipData=ClipData.newRawUri("Diagnostics",uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },"Share diagnostic log"))
        }
    }
    override fun onActivityResult(request: Int,result: Int,data: Intent?) {
        super.onActivityResult(request,result,data)
        if(request!=99 || result!=RESULT_OK) return
        val uri=data?.data ?: return
        background {
            requireNotNull(contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(MusicDiagnostics.export(cacheDir)) }
            runOnUiThread { if(!isDestroyed) status.text="Diagnostic log saved" }
        }
    }
}
