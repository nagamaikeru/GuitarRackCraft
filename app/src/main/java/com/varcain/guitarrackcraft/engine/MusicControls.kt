// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.roundToInt

internal object MusicControls {
    data class Gains(val input: Float=0f,val output: Float=0f)
    val gains=MutableStateFlow(Gains())
    enum class Mode(val label: String) {
        LOW("Low Latency"), BALANCED("Balanced"), HIGH("High Stability"), CUSTOM("Custom"), HEAD_TRACKING("Head Tracking (experimental)")
    }
    data class Buffer(val mode: Mode,val millis: Int,val frames: Int)
    private fun prefs(ctx: Context)=ctx.getSharedPreferences("music",0)
    fun gainValue(value: Float): Float {
        require(value.isFinite() && value in -30f..12f) { "Enter a value from −30 to +12 dB" }
        return (value*2).roundToInt()/2f
    }
    fun restoreGains(ctx: Context) {
        val p=prefs(ctx)
        gains.value=Gains(p.getFloat("musicInputGain",0f),p.getFloat("musicOutputGain",0f))
        applyGains()
    }
    fun setGain(ctx: Context,input: Boolean,value: Float) {
        val db=gainValue(value)
        gains.value=if(input) gains.value.copy(input=db) else gains.value.copy(output=db)
        prefs(ctx).edit().putFloat(if(input) "musicInputGain" else "musicOutputGain",db).apply()
        applyGains()
        MusicDiagnostics.event("host_gain","stage=${if(input) "input" else "output"} dB=$db")
    }
    private fun applyGains() {
        if(EngineInitHelper.initialized)
            NativeEngine.getInstance().nativeMusicGains(gains.value.input,gains.value.output)
    }
    fun key(live: Boolean)=if(live) "captureStability" else "fileStability"
    fun prefetchOptions(live: Boolean)=if(live) listOf(35,75,150,250) else listOf(250,500,1000)
    val sizeOptions=listOf(1024,2048,4096,8192)
    // Internal native profile selector; never saved as a user buffer size.
    const val HEAD_TRACKING_SHARED_RETRY=513
    fun custom(ctx: Context,live: Boolean)=Buffer(Mode.CUSTOM,
        prefs(ctx).getInt(key(live)+"Ms",if(live) 75 else 500),
        prefs(ctx).getInt(key(live)+"Frames",2048))
    fun buffer(ctx: Context,live: Boolean): Buffer {
        val mode=Mode.entries.getOrElse(prefs(ctx).getInt(key(live),1)) { Mode.BALANCED }
        return when(mode) {
            Mode.LOW -> Buffer(mode,35,1024)
            Mode.BALANCED -> Buffer(mode,if(live) 60 else 100,2048)
            Mode.HIGH -> Buffer(mode,if(live) 150 else 500,if(live) 4096 else 8192)
            Mode.CUSTOM -> custom(ctx,live)
            // 512 is reserved for this explicit profile, not a VST block-size change.
            Mode.HEAD_TRACKING -> Buffer(mode,20,512)
        }
    }
    fun save(ctx: Context,live: Boolean,mode: Mode,customMs: Int,customFrames: Int) {
        require(customMs in prefetchOptions(live) && customFrames in sizeOptions)
        val key=key(live)
        prefs(ctx).edit().putInt(key,mode.ordinal).putInt(key+"Ms",customMs)
            .putInt(key+"Frames",customFrames).apply()
    }
}
