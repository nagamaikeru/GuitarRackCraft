// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class ExternalPoseTest {
    private fun udp(y:Double,p:Double,r:Double)=ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
        .putDouble(100.0).putDouble(-5.0).putDouble(2.0).putDouble(y).putDouble(p).putDouble(r).array()
    private fun quat(w:Float,x:Float,y:Float,z:Float):ByteArray {
        val b=ByteBuffer.allocate(40).order(ByteOrder.BIG_ENDIAN)
        b.put("/bridge/quat".toByteArray(Charsets.US_ASCII));b.position(16)
        b.put(",ffff".toByteArray(Charsets.US_ASCII));b.position(24)
        b.putFloat(w).putFloat(x).putFloat(y).putFloat(z)
        return b.array()
    }
    @Test fun opentrackAndOscWire() {
        val bytes=udp(45.0,-20.0,5.0)
        val a=ExternalPose.decode(bytes,48,ExternalPose.Format.OPENTRACK)!!
        assertEquals(HeadAngles(45f,-20f,5f),a.angles)
        val osc=ByteBuffer.wrap(HeadOsc.packet(a.angles)).order(ByteOrder.BIG_ENDIAN)
        osc.position(16);assertEquals(45f,osc.float,0f);assertEquals(-20f,osc.float,0f);assertEquals(5f,osc.float,0f)
        assertNull(ExternalPose.decode(bytes,47,ExternalPose.Format.OPENTRACK))
        assertNull(ExternalPose.decode(udp(Double.NaN,0.0,0.0),48,ExternalPose.Format.OPENTRACK))
        assertEquals(HeadAngles(0f,0f,0f),ExternalPose.relative(a,a))
    }
    @Test fun quaternionAxisAndBundle() {
        val c=cos(PI/8).toFloat();val s=sin(PI/8).toFloat()
        val q=quat(c,0f,0f,s)
        val a=ExternalPose.decode(q,40,ExternalPose.Format.QUAT)!!
        assertEquals(45f,a.angles.yaw,0.001f)
        assertEquals(0f,a.angles.pitch,0.001f)
        val p=ExternalPose.decode(quat(c,s,0f,0f),40,ExternalPose.Format.QUAT)!!
        assertEquals(-45f,p.angles.pitch,0.001f)
        val r=ExternalPose.decode(quat(c,0f,s,0f),40,ExternalPose.Format.QUAT)!!
        assertEquals(45f,r.angles.roll,0.001f)
        val bundle=ByteBuffer.allocate(60).order(ByteOrder.BIG_ENDIAN)
            .put("#bundle\u0000".toByteArray(Charsets.US_ASCII)).putLong(1).putInt(40).put(q).array()
        assertEquals(a,ExternalPose.decode(bundle,bundle.size,ExternalPose.Format.QUAT))
        assertNull(ExternalPose.decode(quat(0f,0f,0f,0f),40,ExternalPose.Format.QUAT))
        assertNull(ExternalPose.decode(bundle,59,ExternalPose.Format.QUAT))
        assertEquals(0f,ExternalPose.relative(a,a).yaw,0.001f)
    }
}
