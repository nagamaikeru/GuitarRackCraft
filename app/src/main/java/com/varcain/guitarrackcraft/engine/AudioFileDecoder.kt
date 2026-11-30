// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import java.io.BufferedInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

internal object AudioFileDecoder {
    private const val CHUNK=2048
    private fun buffer()=ByteBuffer.allocateDirect(CHUNK*8).order(ByteOrder.nativeOrder())

    fun stream(context: Context, uri: Uri, seconds: Double, sink: PcmSink) {
        BufferedInputStream(requireNotNull(context.contentResolver.openInputStream(uri)),32768).use { input ->
            input.mark(12)
            val probe=ByteArray(12)
            input.readFully(probe)
            input.reset()
            if(String(probe,0,4,Charsets.US_ASCII)=="RIFF" && String(probe,8,4,Charsets.US_ASCII)=="WAVE") {
                val wav=WaveHeader.read(input)
                val pcm=wav.format
                val start=(seconds*pcm.rate).roundToLong().coerceIn(0,wav.frames)
                input.skipFully(start*pcm.stride)
                sink.checkActive()
                MusicDiagnostics.source("WAV",pcm.rate,if(pcm.floating) "Float32" else "PCM${pcm.bits} → Float32")
                sink.begin(pcm.rate,start,wav.frames.toDouble()/pcm.rate)
                val raw=ByteArray(CHUNK*pcm.stride)
                val view=ByteBuffer.wrap(raw)
                val out=buffer()
                var remaining=wav.frames-start
                while(remaining>0) {
                    sink.checkActive()
                    val n=minOf(CHUNK.toLong(),remaining).toInt()
                    input.readFully(raw,n*pcm.stride)
                    view.clear(); pcm.stereo(view,out,n); sink.write(out,n)
                    remaining-=n
                }
                return
            }
        }
        val ex=MediaExtractor()
        var codec: MediaCodec?=null
        try {
            ex.setDataSource(context,uri,null)
            val track=(0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it)
                .getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true } ?: error("No audio track")
            val input=ex.getTrackFormat(track)
            val mime=requireNotNull(input.getString(MediaFormat.KEY_MIME))
            val sourceFormat=when(mime) {
                "audio/mpeg" -> "MP3"
                "audio/flac" -> "FLAC"
                "audio/mp4a-latm", "audio/aac" -> "AAC"
                "audio/opus" -> "Opus"
                "audio/vorbis" -> "Vorbis"
                else -> "other audio"
            }
            val sourceRate=if(input.containsKey(MediaFormat.KEY_SAMPLE_RATE)) input.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
            val duration=if(input.containsKey(MediaFormat.KEY_DURATION)) input.getLong(MediaFormat.KEY_DURATION)/1e6 else 0.0
            val requestedUs=(seconds.coerceAtLeast(0.0)*1e6).roundToLong()
            ex.selectTrack(track)
            if(requestedUs>0) ex.seekTo(requestedUs,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            fun start(wantFloat: Boolean): MediaCodec {
                val c=MediaCodec.createDecoderByType(mime)
                try {
                    val format=ex.getTrackFormat(track)
                    if(wantFloat) format.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_FLOAT)
                    c.configure(format,null,null,0); c.start()
                    return c
                } catch(e: Exception) { c.release(); throw e }
            }
            val c=try { start(true) } catch(_: Exception) { start(false) }
            codec=c
            var fedEnd=false
            var actual: PcmFormat?=null
            var begun=false
            val info=MediaCodec.BufferInfo()
            val out=buffer()
            var last=SystemClock.elapsedRealtime()
            while(true) {
                sink.checkActive()
                if(!fedEnd) {
                    val slot=c.dequeueInputBuffer(0)
                    if(slot>=0) {
                        val b=requireNotNull(c.getInputBuffer(slot)); b.clear()
                        val n=ex.readSampleData(b,0)
                        require(ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED==0 || n<0) { "Encrypted track" }
                        if(n<0) {
                            c.queueInputBuffer(slot,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM); fedEnd=true
                        } else {
                            c.queueInputBuffer(slot,0,n,ex.sampleTime.coerceAtLeast(0),0); ex.advance()
                        }
                        last=SystemClock.elapsedRealtime()
                    }
                }
                val slot=c.dequeueOutputBuffer(info,2000)
                if(slot==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || (slot>=0 && actual==null)) {
                    val next=outputFormat(c.outputFormat)
                    require(!begun || actual==next) { "Decoder changed PCM format during playback" }
                    actual=next
                }
                if(slot>=0) {
                    try {
                        val p=requireNotNull(actual)
                        if(!begun) {
                            MusicDiagnostics.source(sourceFormat,sourceRate,if(p.floating) "Float32" else "PCM${p.bits} → Float32")
                            sink.begin(p.rate,(requestedUs*p.rate/1e6).roundToLong(),duration); begun=true
                        }
                        if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
                            val b=requireNotNull(c.getOutputBuffer(slot))
                            require(info.size%p.stride==0)
                            val frames=info.size/p.stride
                            val skip=if(requestedUs==0L) 0 else
                                ((requestedUs-info.presentationTimeUs).coerceAtLeast(0)*p.rate/1e6).roundToLong().coerceAtMost(frames.toLong()).toInt()
                            b.limit(info.offset+info.size); b.position(info.offset+skip*p.stride)
                            while(b.hasRemaining()) {
                                val n=minOf(CHUNK,b.remaining()/p.stride)
                                p.stereo(b,out,n); sink.write(out,n)
                            }
                        }
                        if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0) return
                    } finally { c.releaseOutputBuffer(slot,false) }
                    last=SystemClock.elapsedRealtime()
                }
                check(SystemClock.elapsedRealtime()-last<15000) { "Decoder stalled" }
            }
        } finally { try { codec?.release() } finally { ex.release() } }
    }
    private fun outputFormat(f: MediaFormat): PcmFormat {
        val enc=if(f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                else AudioFormat.ENCODING_PCM_16BIT
        val bits=when(enc) {
            AudioFormat.ENCODING_PCM_16BIT -> 16
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 24
            AudioFormat.ENCODING_PCM_32BIT,AudioFormat.ENCODING_PCM_FLOAT -> 32
            else -> error("Unsupported decoder PCM encoding $enc")
        }
        return PcmFormat(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                         bits,enc==AudioFormat.ENCODING_PCM_FLOAT)
    }
}
