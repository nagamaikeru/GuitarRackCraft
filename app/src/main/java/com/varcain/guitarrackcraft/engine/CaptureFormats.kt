// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.media.AudioFormat
import java.nio.ByteBuffer

internal object CaptureFormats {
    data class Format(val rate: Int,val encoding: Int) {
        val floating get()=encoding==AudioFormat.ENCODING_PCM_FLOAT
        val frameBytes get()=if(floating) 8 else 4
        val label get()="$rate Hz · ${if(floating) "Float32" else "PCM16"}"
    }
    val candidates=listOf(
        Format(48000,AudioFormat.ENCODING_PCM_FLOAT), Format(44100,AudioFormat.ENCODING_PCM_FLOAT),
        Format(48000,AudioFormat.ENCODING_PCM_16BIT), Format(44100,AudioFormat.ENCODING_PCM_16BIT)
    )
    // Keep the existing legacy capture order and preference indices intact.
    val exclusiveCandidates=candidates+listOf(88200,96000,176400,192000).map {
        Format(it,AudioFormat.ENCODING_PCM_FLOAT)
    }
    // AOSP Remote Submix compatibility baseline. Do not silently change source policy.
    val exclusiveCompatibilityIndex: Int get() = candidates.indexOfFirst { it.rate==48000 && !it.floating }
    fun exclusiveIndex(index: Int)=if(index in exclusiveCandidates.indices) index else exclusiveCompatibilityIndex
    // Diagnostic only: gain, dither or resampling can move samples off the grid
    // even if an upstream stage was PCM16. Never infer effective bit depth from it.
    fun onPcm16Grid(sample: Float): Boolean {
        if(!sample.isFinite()) return false
        val scaled=sample.toDouble()*32768.0
        return scaled==kotlin.math.round(scaled)
    }
    fun order(preferred: Int): List<Int> = (0 until candidates.size).map { (it+preferred).mod(candidates.size) }
    fun aligned(size: Int,frameBytes: Int)=size>0 && size%frameBytes==0
    fun toFloat32(raw: ByteBuffer,pcm: ByteBuffer,frames: Int) {
        for(index in 0 until frames*2) pcm.putFloat(index*4,raw.getShort(index*2)/32768f)
    }
}
