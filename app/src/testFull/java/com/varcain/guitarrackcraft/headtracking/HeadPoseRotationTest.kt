// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import org.junit.Assert.assertArrayEquals
import org.junit.Test

class HeadPoseRotationTest {
    private fun rotate(a:HeadAngles,x:Float,y:Float,z:Float):FloatArray =
        FloatArray(3).also { HeadPoseRotation(a).transform(x,y,z,it) }
    @Test fun neutral() {
        assertArrayEquals(floatArrayOf(1f,2f,3f),rotate(HeadAngles.ZERO,1f,2f,3f),0.0001f)
    }
    @Test fun positiveYawPointsRight() {
        assertArrayEquals(floatArrayOf(1f,0f,0f),rotate(HeadAngles(90f,0f,0f),0f,0f,1f),0.0001f)
    }
    @Test fun positivePitchPointsUp() {
        assertArrayEquals(floatArrayOf(0f,1f,0f),rotate(HeadAngles(0f,90f,0f),0f,0f,1f),0.0001f)
    }
    @Test fun positiveRollTurnsCounterclockwise() {
        assertArrayEquals(floatArrayOf(0f,1f,0f),rotate(HeadAngles(0f,0f,90f),1f,0f,0f),0.0001f)
    }
    @Test fun yawInversionMirrorsNose() {
        val a=HeadAngles(45f,0f,0f)
        val b=HeadOsc.invert(a,true,false,false)
        val original=rotate(a,0f,0f,1f)
        val inverted=rotate(b,0f,0f,1f)
        assertArrayEquals(floatArrayOf(-original[0],original[1],original[2]),inverted,0.0001f)
    }
}
