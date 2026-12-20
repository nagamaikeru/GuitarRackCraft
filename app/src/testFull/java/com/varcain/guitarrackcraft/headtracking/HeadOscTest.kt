package com.varcain.guitarrackcraft.headtracking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
class HeadOscTest {
    @Test fun packetMatchesSparta() {
        val p = HeadOsc.packet(HeadAngles(45f,-12f,3f))
        assertEquals(28,p.size)
        assertArrayEquals(byteArrayOf(47,121,112,114,0,0,0,0,44,102,102,102,0,0,0,0),p.copyOfRange(0,16))
        val b = ByteBuffer.wrap(p).order(ByteOrder.BIG_ENDIAN)
        assertEquals(45f,b.getFloat(16),0f)
        assertEquals(-12f,b.getFloat(20),0f)
        assertEquals(3f,b.getFloat(24),0f)
    }
    @Test fun wrapAndRecenter() {
        assertEquals(2f,HeadOsc.difference(-179f,179f),0f)
        assertEquals(-2f,HeadOsc.difference(179f,-179f),0f)
        assertEquals(HeadAngles.ZERO,HeadOsc.relative(HeadAngles(11f,22f,33f),HeadAngles(11f,22f,33f)))
        assertEquals(HeadAngles(-30f,10f,-5f),HeadOsc.invert(HeadAngles(30f,10f,5f),true,false,true))
    }
    @Test fun smoothAcrossWrap() {
        assertEquals(180f,kotlin.math.abs(HeadOsc.smooth(HeadAngles(179f,0f,0f),HeadAngles(-179f,0f,0f),0.5f).yaw),0f)
    }
    @Test fun ipv4() { assertArrayEquals(byteArrayOf(127,0,0,1),HeadOsc.ipv4("127.0.0.1")) }
    @Test(expected=IllegalArgumentException::class) fun rejectInvalidIp() { HeadOsc.ipv4("127.0.0.256") }
}
