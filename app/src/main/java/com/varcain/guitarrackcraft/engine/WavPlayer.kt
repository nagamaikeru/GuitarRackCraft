/*
 * Copyright (C) 2026 Kamil Lulko <kamil.lulko@gmail.com>
 *
 * This file is part of Guitar RackCraft.
 *
 * Guitar RackCraft is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Guitar RackCraft is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Guitar RackCraft. If not, see <https://www.gnu.org/licenses/>.
 */

package com.varcain.guitarrackcraft.engine

import java.io.File

/**
 * Facade for WAV real-time playback methods.
 */
object WavPlayer {
    private val native get() = NativeEngine.getInstance()

    fun load(file: File): Boolean = load(file.absolutePath)

    fun load(path: String): Boolean {
        val source = File(path)
        if (!source.isFile) return false
        // Keep ordinary WAV bit depth and samples intact; only decode other containers.
        val isWav = source.inputStream().use { input ->
            val header = ByteArray(12)
            var read = 0
            while (read < header.size) {
                val n = input.read(header, read, header.size - read)
                if (n < 0) break
                read += n
            }
            read == 12 && String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(header, 8, 4, Charsets.US_ASCII) == "WAVE"
        }
        if (isWav) return native.loadWav(path)
        val target = File.createTempFile("decoded_audio_", ".wav", source.absoluteFile.parentFile)
        return try {
            AudioFileDecoder.decode(source, target)
            // Native load copies the samples into memory before returning.
            native.loadWav(target.absolutePath)
        } finally {
            target.delete()
        }
    }
    fun unload() = native.unloadWav()
    fun play() = native.wavPlay()
    fun pause() = native.wavPause()
    fun seek(positionSec: Double) = native.wavSeek(positionSec)
    fun getDurationSec(): Double = native.getWavDurationSec()
    fun getPositionSec(): Double = native.getWavPositionSec()
    fun isPlaying(): Boolean = native.isWavPlaying()
    fun isLoaded(): Boolean = native.isWavLoaded()
}
