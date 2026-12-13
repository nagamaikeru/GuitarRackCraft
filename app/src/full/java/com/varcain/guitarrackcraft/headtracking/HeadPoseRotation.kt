// SPDX-License-Identifier: GPL-3.0-or-later
package com.varcain.guitarrackcraft.headtracking

import kotlin.math.cos
import kotlin.math.sin

/** Viewer coordinates: x right, y up, z toward viewer.
 * Positive yaw points nose right, pitch up, roll counterclockwise.
 * Visualization convention only; does not alter the OSC data.
 */
internal class HeadPoseRotation(a: HeadAngles) {
    private val cy = cos(Math.toRadians(a.yaw.toDouble())).toFloat()
    private val sy = sin(Math.toRadians(a.yaw.toDouble())).toFloat()
    private val cp = cos(Math.toRadians(a.pitch.toDouble())).toFloat()
    private val sp = sin(Math.toRadians(a.pitch.toDouble())).toFloat()
    private val cr = cos(Math.toRadians(a.roll.toDouble())).toFloat()
    private val sr = sin(Math.toRadians(a.roll.toDouble())).toFloat()

    // Intrinsic yaw/pitch/roll, composed Rz * Rx(-pitch) * Ry.
    fun transform(x: Float, y: Float, z: Float, out: FloatArray, offset: Int = 0) {
        val x1 = cy*x + sy*z
        val z1 = -sy*x + cy*z
        val y2 = cp*y + sp*z1
        val z2 = -sp*y + cp*z1
        out[offset] = cr*x1 - sr*y2
        out[offset+1] = sr*x1 + cr*y2
        out[offset+2] = z2
    }
}
