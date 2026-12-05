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
    // AOSP Remote Submix compatibility baseline. Do not silently change source policy.
    val exclusiveCompatibilityIndex: Int get() = candidates.indexOfFirst { it.rate==48000 && !it.floating }
    fun order(preferred: Int): List<Int> = (0 until candidates.size).map { (it+preferred).mod(candidates.size) }
    fun aligned(size: Int,frameBytes: Int)=size>0 && size%frameBytes==0
    fun toFloat32(raw: ByteBuffer,pcm: ByteBuffer,frames: Int) {
        for(index in 0 until frames*2) pcm.putFloat(index*4,raw.getShort(index*2)/32768f)
    }
}
