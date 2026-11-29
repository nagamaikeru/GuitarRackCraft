// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MusicInputTest {
    @Test fun waveHeaderLeavesPcmUnreadAtItsOwnRate() {
        val b=ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(44).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(1).putShort(2).putInt(88200).putInt(352800).putShort(4).putShort(16)
        b.put("data".toByteArray()).putInt(8).putShort(16384).putShort(0).putShort(0).putShort(-16384)
        val input=ByteArrayInputStream(b.array())
        val wav=WaveHeader.read(input)
        assertEquals(88200,wav.format.rate)
        assertEquals(2L,wav.frames)
        assertEquals(8,input.available())
        val out=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
        wav.format.stereo(ByteBuffer.wrap(input.readBytes()),out,2)
        assertArrayEquals(floatArrayOf(.5f,0f,0f,-.5f),FloatArray(4){out.float},0f)
    }

    @Test fun apoHonorsChannelsAndDisabledBands() {
        val profile=Apo.parse("""
            Preamp: -5.2 dB
            Channel: L
            Filter 1: ON LSC Fc 105 Hz Gain 2.6 dB Q 0.70
            Filter 2: OFF PK Fc 210 Hz Gain -1.0 dB Q 1.03
            Channel: R
            Filter 3: ON HSC Fc 10000 Hz Gain -4.7 dB Q 0.70
        """.trimIndent())
        assertEquals(-5.2,profile.pre,0.0)
        assertEquals(listOf(1,2),profile.bands.map{it.mask})
        assertEquals(listOf(1,2),profile.bands.map{it.kind})
    }

    @Test fun onlyStartedSessionsOfRequestedUidAreReturned() {
        val lines=sequenceOf(
            "AudioPlaybackConfiguration piid:1 u/pid:10123/37 state:started attr:aa sessionId:7",
            "AudioPlaybackConfiguration piid:2 u/pid:10123/37 state:paused attr:aa sessionId:8",
            "AudioPlaybackConfiguration piid:3 u/pid:10124/37 state:started attr:aa sessionId:9",
            "log AudioPlaybackConfiguration piid:4 u/pid:10123/37 state:started sessionId:10")
        assertArrayEquals(intArrayOf(7),SessionInspector.parse(lines,10123))
    }
}
