// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.engine

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MusicInputTest {
    @Test fun confirmedSessionSurvivesPausedPlayersAndObservedTrackGaps() {
        val held=setOf(136041)
        val empty=emptySet<Int>()
        assertTrue(canRetainConfirmedSession(held,empty,empty,true,true,3190))
        assertTrue(canRetainConfirmedSession(held,empty,empty,true,true,8337))
        assertTrue(canRetainConfirmedSession(held,empty,empty,true,true,15000))
        assertFalse(canRetainConfirmedSession(held,empty,empty,true,true,15001))
        assertTrue(canRetainConfirmedSession(held,empty,held,true,true,120000))
        assertTrue(canRetainConfirmedSession(held,held,held,true,true,120001))
        assertFalse(canRetainConfirmedSession(held,setOf(8),held+8,true,true,200))
        assertFalse(canRetainConfirmedSession(held,held+8,held+8,true,true,200))
        assertFalse(canRetainConfirmedSession(held,empty,held,false,true,200))
        assertFalse(canRetainConfirmedSession(held,empty,held,true,false,200))
        assertFalse(canRetainConfirmedSession(empty,empty,empty,true,true,200))
    }

    @Test fun inspectorSeparatesStartedAndInactiveAndRejectsReleasedOrOtherUid() {
        val lines=listOf(
            "AudioPlaybackConfiguration piid:1 u/pid:10123/37 state:paused sessionId:7",
            "AudioPlaybackConfiguration piid:2 u/pid:10123/37 state:started sessionId:7",
            "AudioPlaybackConfiguration piid:3 u/pid:10123/37 state:paused sessionId:8",
            "AudioPlaybackConfiguration piid:4 u/pid:10123/37 state:stopped sessionId:9",
            "AudioPlaybackConfiguration piid:5 u/pid:10123/37 state:released sessionId:10",
            "AudioPlaybackConfiguration piid:6 u/pid:10124/37 state:started sessionId:11",
            "log AudioPlaybackConfiguration piid:7 u/pid:10123/37 state:started sessionId:12")
        assertArrayEquals(intArrayOf(7,-8,-9),SessionInspector.parseSnapshot(lines.asSequence(),10123))
        assertArrayEquals(intArrayOf(7),SessionInspector.parse(lines.asSequence(),10123))
    }

    @Test fun sameSessionDoesNotTransferConfirmationToReplacementPlayerOrDevice() {
        val original=setOf("141273|17|9|48000|3")
        assertTrue(sameConfirmedTopology(true,original,original))
        assertFalse(sameConfirmedTopology(true,original,setOf("141273|18|9|48000|3")))
        assertFalse(sameConfirmedTopology(true,original,setOf("141273|17|12|48000|3")))
        assertFalse(sameConfirmedTopology(true,original,setOf("141273|17|9|44100|3")))
        assertFalse(sameConfirmedTopology(true,original,emptySet()))
        assertFalse(sameConfirmedTopology(true,emptySet(),emptySet()))
        assertTrue(sameConfirmedTopology(false,emptySet(),emptySet()))
    }

    @Test fun playerSnapshotIncludesDeviceAndFormatAndOnlyTargetUid() {
        val rows=sequenceOf(
            "AudioPlaybackConfiguration piid:17 deviceIds:[9, 4] type:android.media.AudioTrack u/pid:10123/37 state:started sessionId:141273 FormatInfo{channelMask=0x3, sampleRate=48000}",
            "AudioPlaybackConfiguration piid:18 deviceId:9 type:android.media.AudioTrack u/pid:10123/37 state:paused sessionId:141273 FormatInfo{channelMask=0x3, sampleRate=48000}",
            "AudioPlaybackConfiguration piid:19 deviceId:9 u/pid:10124/38 state:started sessionId:141273",
            "log AudioPlaybackConfiguration piid:20 u/pid:10123/37 state:started sessionId:141273")
        assertEquals(listOf("-141273|18|9|48000|3","141273|17|4,9|48000|3"),SessionInspector.parsePlayers(rows,10123))
    }

    @Test fun shellContextMustMatchActualProcessIdentity() {
        assertTrue(LoopbackProtocol.shellIdentity(2000,2000,2000,"com.android.shell"))
        assertFalse(LoopbackProtocol.shellIdentity(2000,2000,2000,"com.varcain.guitarrackcraft"))
        assertFalse(LoopbackProtocol.shellIdentity(2000,10123,2000,"com.android.shell"))
        assertFalse(LoopbackProtocol.shellIdentity(10123,2000,2000,"com.android.shell"))
        assertFalse(LoopbackProtocol.shellIdentity(2000,2000,10123,"com.android.shell"))
        assertFalse(LoopbackProtocol.shellIdentity(2000,2000,2000,null))
    }
    @Test fun exclusiveRouteRejectsSelfSharedAndCrossProfileUid() {
        assertTrue(LoopbackProtocol.isolatedUid(10123,10124,1))
        assertFalse(LoopbackProtocol.isolatedUid(10123,10123,1))
        assertFalse(LoopbackProtocol.isolatedUid(10123,10124,2))
        assertFalse(LoopbackProtocol.isolatedUid(10123,110124,1))
        assertFalse(LoopbackProtocol.isolatedUid(10123,2000,1))
        assertFalse(LoopbackProtocol.isolatedUid(10123,10124,0))
        assertTrue(LoopbackProtocol.blockValid(8192,8))
        assertTrue(LoopbackProtocol.blockValid(4096,4))
        assertFalse(LoopbackProtocol.blockValid(8193,8))
        assertFalse(LoopbackProtocol.blockValid(2,4))
        assertFalse(LoopbackProtocol.blockValid(15,8))
    }
    @Test fun exclusiveOutputHandshakeRequiresFreshCallbacksNotJustStartedState() {
        val stats=LongArray(69)
        stats[46]=4
        stats[55]=100
        stats[56]=0
        stats[57]=1
        stats[58]=1
        stats[59]=1
        assertFalse(LoopbackProtocol.outputReady(stats,100L))
        stats[55]=101
        assertFalse(LoopbackProtocol.outputReady(stats,100L))
        stats[55]=102
        assertTrue(LoopbackProtocol.outputReady(stats,100L))
        stats[56]=498
        assertFalse(LoopbackProtocol.outputReady(stats,100L))
        stats[56]=0
        stats[27]=1
        assertFalse(LoopbackProtocol.outputReady(stats,100L))
        stats[27]=0
        stats[57]=0
        assertFalse(LoopbackProtocol.outputReady(stats,100L))
        stats[57]=1
        stats[46]=10
        assertFalse(LoopbackProtocol.outputReady(stats,100L))
        assertFalse(LoopbackProtocol.outputReady(LongArray(0),100L))
        assertFalse(LoopbackProtocol.outputReady(stats,-1L))
    }
    @Test fun exclusiveHandshakeCanDrainWhileOutputIsPendingAndTimesOut() {
        val gate=LoopbackProtocol.SourceHandshake(100L)
        assertEquals(LoopbackProtocol.HandshakeState.PENDING,gate.state(100L))
        assertEquals(LoopbackProtocol.HandshakeState.PENDING,gate.state(500L))
        gate.complete(true)
        assertEquals(LoopbackProtocol.HandshakeState.ACCEPTED,gate.state(501L))
        gate.complete(false)
        assertEquals(LoopbackProtocol.HandshakeState.ACCEPTED,gate.state(502L))

        val stalled=LoopbackProtocol.SourceHandshake(100L)
        val expired=100L+LoopbackProtocol.SOURCE_HANDSHAKE_TIMEOUT_MS
        assertEquals(LoopbackProtocol.HandshakeState.PENDING,stalled.state(expired-1))
        assertEquals(LoopbackProtocol.HandshakeState.TIMED_OUT,stalled.state(expired))
        stalled.complete(true)
        assertEquals(LoopbackProtocol.HandshakeState.TIMED_OUT,stalled.state(expired+1))
        val rejected=LoopbackProtocol.SourceHandshake(100L)
        rejected.complete(false)
        assertEquals(LoopbackProtocol.HandshakeState.REJECTED,rejected.state(200L))
    }

    @Test fun exclusiveCallbackProofRequiresProgressOnSameGeneration() {
        val stats=LongArray(69)
        stats[46]=4; stats[51]=2; stats[55]=100
        stats[57]=1; stats[58]=1; stats[59]=1
        val proof=LoopbackProtocol.OutputCallbackProof(stats)
        stats[55]=102
        assertFalse(proof.observe(stats))
        assertFalse(proof.observe(stats))
        stats[55]=103
        assertTrue(proof.observe(stats))

        val stale=LoopbackProtocol.OutputCallbackProof(stats)
        stats[55]=105
        assertFalse(stale.observe(stats))
        stats[56]=61
        assertFalse(stale.observe(stats))
        stats[56]=0; stats[55]=106
        assertFalse(stale.observe(stats))
        stats[55]=107
        assertTrue(stale.observe(stats))

        val recycled=LoopbackProtocol.OutputCallbackProof(stats)
        stats[55]=109; stats[51]=3
        assertFalse(recycled.observe(stats))
        stats[55]=110
        assertFalse(recycled.observe(stats))
    }

    @Test fun exclusiveStartupRetryRequiresLocalEarlyOverflowAndRestoredPolicy() {
        assertFalse(LoopbackProtocol.startupOverrun(-1L,100L))
        assertFalse(LoopbackProtocol.startupOverrun(100L,99L))
        assertTrue(LoopbackProtocol.startupOverrun(100L,100L))
        assertTrue(LoopbackProtocol.startupOverrun(100L,2099L))
        assertFalse(LoopbackProtocol.startupOverrun(100L,2100L))
        val restored=LoopbackProtocol.STARTUP_OVERRUN_RESTORED
        assertTrue(LoopbackProtocol.retryStartup(0,restored))
        assertFalse(LoopbackProtocol.retryStartup(1,restored))
        assertFalse(LoopbackProtocol.retryStartup(0,"Exclusive route ended: capture: IllegalStateException; unregister=ok"))
        assertFalse(LoopbackProtocol.retryStartup(0,"Exclusive startup IPC queue full; unregister=failed, terminating service"))
        assertFalse(LoopbackProtocol.retryStartup(0,"Original audio audible on exclusive route; restoring original audio"))
        assertFalse(LoopbackProtocol.retryStartup(0,"Shizuku disconnected"))
    }
    @Test fun exclusiveCompatibilityUses48kStereoPcm16() {
        val f=CaptureFormats.candidates[CaptureFormats.exclusiveCompatibilityIndex]
        assertEquals(48000,f.rate)
        assertFalse(f.floating)
        assertEquals(4,f.frameBytes)
    }
    @Test fun exclusiveHighResolutionDoesNotChangeLegacyOrder() {
        assertEquals(4,CaptureFormats.candidates.size)
        assertEquals(2,CaptureFormats.exclusiveIndex(-1))
        assertEquals(2,CaptureFormats.exclusiveIndex(100))
        assertEquals(listOf(88200,96000,176400,192000),CaptureFormats.exclusiveCandidates.drop(4).map { it.rate })
        assertTrue(CaptureFormats.exclusiveCandidates.drop(4).all { it.floating && it.frameBytes==8 })
    }
    @Test fun pcm16GridIsOnlyASampleStatistic() {
        assertTrue(CaptureFormats.onPcm16Grid(1f/32768f))
        assertTrue(CaptureFormats.onPcm16Grid(-32767f/32768f))
        assertFalse(CaptureFormats.onPcm16Grid(1f/8388608f))
        assertFalse(CaptureFormats.onPcm16Grid(Float.NaN))
    }
    @Test fun captureRotationAlignmentAndPcm16Channels() {
        assertEquals(listOf(2,3,0,1),CaptureFormats.order(2))
        assertFalse(CaptureFormats.aligned(-2,8))
        assertFalse(CaptureFormats.aligned(510,4))
        assertTrue(CaptureFormats.aligned(512,4))
        val raw=ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
        raw.putShort(32767).putShort(-32768).putShort(8192).putShort(-16384)
        val floats=ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
        CaptureFormats.toFloat32(raw,floats,2)
        assertArrayEquals(floatArrayOf(32767f/32768,-1f,0.25f,-0.5f),
            FloatArray(4){ floats.getFloat(it*4) },0f)
        assertEquals(-13.0f,MusicControls.gainValue(-13.2f),0f)
    }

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
