// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class HeadAngles(val yaw: Float, val pitch: Float, val roll: Float) {
    fun finite() = yaw.isFinite() && pitch.isFinite() && roll.isFinite()
    companion object { val ZERO = HeadAngles(0f, 0f, 0f) }
}

internal object HeadOsc {
    // OSC 1.0 padded address and type tags, big-endian float32 in degrees.
    fun packet(a: HeadAngles): ByteArray {
        require(a.finite())
        return ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN)
            .put(byteArrayOf(47, 121, 112, 114, 0, 0, 0, 0))
            .put(byteArrayOf(44, 102, 102, 102, 0, 0, 0, 0))
            .putFloat(a.yaw).putFloat(a.pitch).putFloat(a.roll).array()
    }

    fun difference(a: Float, b: Float): Float {
        var d = (a-b) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }

    fun relative(a: HeadAngles, zero: HeadAngles) = HeadAngles(
        difference(a.yaw, zero.yaw), difference(a.pitch, zero.pitch), difference(a.roll, zero.roll))

    fun smooth(old: HeadAngles, next: HeadAngles, alpha: Float): HeadAngles {
        fun axis(a: Float, b: Float) = difference(a + alpha * difference(b, a), 0f)
        return HeadAngles(axis(old.yaw,next.yaw),axis(old.pitch,next.pitch),axis(old.roll,next.roll))
    }

    fun invert(a: HeadAngles, yaw: Boolean, pitch: Boolean, roll: Boolean) =
        HeadAngles(if (yaw) -a.yaw else a.yaw, if (pitch) -a.pitch else a.pitch, if (roll) -a.roll else a.roll)

    fun ipv4(value: String): ByteArray {
        val parts = value.trim().split('.')
        require(parts.size == 4 && parts.all { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }) {
            "Enter an IPv4 address, e.g. 127.0.0.1"
        }
        return parts.map { requireNotNull(it.toIntOrNull()).also { n -> require(n in 0..255) } .toByte() }.toByteArray()
    }
}
