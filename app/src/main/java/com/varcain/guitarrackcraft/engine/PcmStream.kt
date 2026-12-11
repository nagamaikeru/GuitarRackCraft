// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class PcmFormat(val rate: Int, val channels: Int, val bits: Int, val floating: Boolean) {
    init {
        require(rate in 8000..384000 && channels in 1..2) { "Unsupported rate or channel layout" }
        require(bits in listOf(16,24,32) && (!floating || bits==32)) { "Unsupported PCM format" }
    }
    val stride = channels * bits / 8

    fun stereo(input: ByteBuffer, out: ByteBuffer, frames: Int) {
        out.clear()
        input.order(ByteOrder.LITTLE_ENDIAN)
        fun sample(): Float = when {
            floating -> input.float.also { require(it.isFinite()) { "Non-finite PCM sample" } }
            bits==16 -> input.short / 32768f
            bits==24 -> {
                val lo=input.get().toInt() and 255
                val mid=input.get().toInt() and 255
                (lo or (mid shl 8) or (input.get().toInt() shl 16)) / 8388608f
            }
            else -> input.int / 2147483648f
        }
        repeat(frames) {
            val left=sample()
            out.putFloat(left)
            out.putFloat(if(channels==2) sample() else left)
        }
        out.flip()
    }
}

internal fun InputStream.readFully(b: ByteArray, n: Int=b.size) {
    var pos=0
    while(pos<n) {
        val count=read(b,pos,n-pos)
        if(count<=0) throw EOFException("Truncated audio stream")
        pos+=count
    }
}
internal fun InputStream.skipFully(bytes: Long) {
    var remaining=bytes
    while(remaining>0) {
        val step=skip(remaining)
        if(step>0) remaining-=step
        else { if(read()<0) throw EOFException("Truncated audio stream"); remaining-- }
    }
}
internal data class WaveHeader(val format: PcmFormat,val frames: Long) {
    companion object {
        // Returns with the input positioned on the first sample. Never reads the whole data chunk.
        fun read(input: InputStream): WaveHeader {
            fun u32(b: ByteArray,i: Int)=ByteBuffer.wrap(b,i,4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
            fun u16(b: ByteArray,i: Int)=ByteBuffer.wrap(b,i,2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 65535
            val riff=ByteArray(12).also { input.readFully(it) }
            require(String(riff,0,4,Charsets.US_ASCII)=="RIFF" && String(riff,8,4,Charsets.US_ASCII)=="WAVE")
            var remaining=u32(riff,4)-4
            var format: PcmFormat?=null
            while(remaining>=8) {
                val h=ByteArray(8).also { input.readFully(it) }
                val size=u32(h,4)
                val padded=size+(size and 1)
                require(8+padded<=remaining) { "Invalid RIFF chunk size" }
                when(String(h,0,4,Charsets.US_ASCII)) {
                    "fmt " -> {
                        require(size>=16)
                        val f=ByteArray(minOf(size,40).toInt()).also { input.readFully(it) }
                        var tag=u16(f,0)
                        val channels=u16(f,2)
                        val bits=u16(f,14)
                        if(tag==65534) {
                            val guid=byteArrayOf(0,0,16,0,-128,0,0,-86,0,56,-101,113)
                            require(size>=40 && u16(f,16)>=22 && 18L+u16(f,16)<=size &&
                                u16(f,18) in 1..bits && f.copyOfRange(28,40).contentEquals(guid))
                            require(channels!=2 || u32(f,20) in listOf(0L,3L)) { "Unsupported WAVE speaker mask" }
                            tag=u32(f,24).toInt()
                        }
                        require(tag==1 || tag==3) { "Unsupported WAVE encoding" }
                        format=PcmFormat(u32(f,4).toInt(),channels,bits,tag==3)
                        require(u16(f,12)==format.stride)
                        input.skipFully(padded-f.size)
                    }
                    "data" -> {
                        val pcm=requireNotNull(format) { "WAVE format missing before data" }
                        require(size>0 && size%pcm.stride==0L)
                        return WaveHeader(pcm,size/pcm.stride)
                    }
                    else -> input.skipFully(padded)
                }
                remaining-=8+padded
            }
            error("No WAVE data")
        }
    }
}

internal interface PcmSink {
    fun checkActive()
    fun begin(rate: Int, startFrame: Long, duration: Double)
    fun write(pcm: ByteBuffer, frames: Int)
}
