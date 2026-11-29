// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decode a local mono/stereo audio track to an ordinary little-endian PCM WAV.
 * The native host still owns playback and resampling. No lossy re-encoding.
 * The decoder's actual PCM encoding is preserved, not assumed to be float.
 * Deliberately reject surround, encrypted tracks and mid-stream format changes.
 */
internal object AudioFileDecoder {
    private const val MAX_SAMPLES = 100_000_000L
    private const val TIMEOUT_US = 10_000L
    private data class Pcm(val rate: Int, val channels: Int, val bits: Int, val format: Int) {
        val frameBytes get() = channels * (bits / 8)
    }

    private fun pcm(format: MediaFormat): Pcm {
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        require(channels in 1..2 && rate in 1..768000) { "Only mono/stereo PCM is supported" }
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
            format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        return when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> Pcm(rate, channels, 16, 1)
            AudioFormat.ENCODING_PCM_FLOAT -> Pcm(rate, channels, 32, 3)
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> Pcm(rate, channels, 24, 1)
            AudioFormat.ENCODING_PCM_32BIT -> Pcm(rate, channels, 32, 1)
            else -> error("Unsupported decoded PCM encoding: $encoding")
        }
    }

    private fun header(p: Pcm, bytes: Long): ByteArray =
        ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt((36 + bytes + (bytes and 1L)).toInt())
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
            putShort(p.format.toShort()); putShort(p.channels.toShort())
            putInt(p.rate); putInt(p.rate * p.frameBytes)
            putShort(p.frameBytes.toShort()); putShort(p.bits.toShort())
            put("data".toByteArray(Charsets.US_ASCII)); putInt(bytes.toInt())
        }.array()

    fun decode(source: File, target: File) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No audio track found")
            val input = extractor.getTrackFormat(track)
            require(input.getInteger(MediaFormat.KEY_CHANNEL_COUNT) in 1..2) { "Only mono/stereo files are supported" }
            val mime = input.getString(MediaFormat.KEY_MIME) ?: error("Missing audio MIME type")
            extractor.selectTrack(track)

            // Some decoders accept a float output request; others only support PCM16.
            // Retry configuration without the request if necessary.
            fun startDecoder(wantFloat: Boolean): MediaCodec {
                val f = extractor.getTrackFormat(track)
                if (wantFloat) f.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                val c = MediaCodec.createDecoderByType(mime)
                try {
                    c.configure(f, null, null, 0)
                    c.start()
                    return c
                } catch (e: Exception) {
                    c.release()
                    throw e
                }
            }
            val decoder = try { startDecoder(true) } catch (_: Exception) { startDecoder(false) }
            codec = decoder
            RandomAccessFile(target, "rw").use { output ->
                output.setLength(0)
                output.write(ByteArray(44))
                var inputDone = false
                var outputDone = false
                var actual: Pcm? = null
                var bytes = 0L
                var lastProgress = SystemClock.elapsedRealtime()
                val info = MediaCodec.BufferInfo()
                val chunk = ByteArray(65536)
                while (!outputDone) {
                    if (Thread.currentThread().isInterrupted) error("Decoding interrupted")
                    if (!inputDone) {
                        val index = decoder.dequeueInputBuffer(TIMEOUT_US)
                        if (index >= 0) {
                            val buf = decoder.getInputBuffer(index) ?: error("No decoder input buffer")
                            buf.clear()
                            val n = extractor.readSampleData(buf, 0)
                            if (n < 0) {
                                decoder.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                require(extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0) {
                                    "Encrypted audio is not supported"
                                }
                                decoder.queueInputBuffer(index, 0, n, extractor.sampleTime.coerceAtLeast(0L), 0)
                                extractor.advance()
                            }
                            lastProgress = SystemClock.elapsedRealtime()
                        }
                    }
                    val index = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val next = pcm(decoder.outputFormat)
                            require(actual == null || actual == next || bytes == 0L) { "PCM format changed during playback" }
                            actual = next
                            lastProgress = SystemClock.elapsedRealtime()
                        }
                        index >= 0 -> {
                            try {
                                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                    val p = actual ?: pcm(decoder.outputFormat).also { actual = it }
                                    require(info.size % p.frameBytes == 0) { "Invalid PCM frame size" }
                                    require((bytes + info.size) / (p.bits / 8) <= MAX_SAMPLES) { "Audio file exceeds playback memory limit" }
                                    val buffer = decoder.getOutputBuffer(index) ?: error("No decoder output buffer")
                                    buffer.position(info.offset)
                                    buffer.limit(info.offset + info.size)
                                    while (buffer.hasRemaining()) {
                                        val n = minOf(chunk.size, buffer.remaining())
                                        buffer.get(chunk, 0, n)
                                        output.write(chunk, 0, n)
                                    }
                                    bytes += info.size
                                }
                                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                lastProgress = SystemClock.elapsedRealtime()
                            } finally {
                                decoder.releaseOutputBuffer(index, false)
                            }
                        }
                    }
                    check(SystemClock.elapsedRealtime() - lastProgress < 15_000) { "Audio decoder stalled" }
                }
                val p = actual ?: error("Decoder did not return PCM")
                require(bytes > 0 && bytes % p.frameBytes == 0L) { "No complete audio frames" }
                if (bytes and 1L != 0L) output.write(0)
                output.seek(0)
                output.write(header(p, bytes))
            }
        } catch (e: Exception) {
            target.delete()
            throw e
        } finally {
            codec?.let { c ->
                runCatching { c.stop() }
                runCatching { c.release() }
            }
            extractor.release()
        }
    }
}
