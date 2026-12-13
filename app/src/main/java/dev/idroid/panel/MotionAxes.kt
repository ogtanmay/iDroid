// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Remaps Android sensor vectors and attitude quaternions from natural orientation into the display frame.
 */
object MotionAxes {
    const val ROTATION_0 = 0
    const val ROTATION_90 = 1
    const val ROTATION_180 = 2
    const val ROTATION_270 = 3
    private const val INV_SQRT2 = 0.70710678f
    private val ANGLES = doubleArrayOf(0.0, 0.0, 180.0, -90.0, 90.0)

    fun remapX(rotation: Int, x: Float, y: Float): Float = when (rotation) {
        ROTATION_90 -> -y
        ROTATION_180 -> -x
        ROTATION_270 -> y
        else -> x
    }

    fun remapY(rotation: Int, x: Float, y: Float): Float = when (rotation) {
        ROTATION_90 -> x
        ROTATION_180 -> -y
        ROTATION_270 -> -x
        else -> y
    }

    fun remapQuaternion(rotation: Int, q: FloatArray, out: FloatArray) {
        val w = q[0]
        val x = q[1]
        val y = q[2]
        val z = q[3]
        when (rotation) {
            ROTATION_90 -> {
                out[0] = (x - y) * INV_SQRT2
                out[1] = (y + x) * INV_SQRT2
                out[2] = (z - w) * INV_SQRT2
                out[3] = (w + z) * INV_SQRT2
            }
            ROTATION_180 -> {
                out[0] = y
                out[1] = -x
                out[2] = w
                out[3] = -z
            }
            ROTATION_270 -> {
                out[0] = (x + y) * INV_SQRT2
                out[1] = (y - x) * INV_SQRT2
                out[2] = (z + w) * INV_SQRT2
                out[3] = (w - z) * INV_SQRT2
            }
            else -> {
                out[0] = x
                out[1] = y
                out[2] = z
                out[3] = w
            }
        }
    }

    fun fromGravity(v: FloatArray, gEarth: Float, rotation: Int, held: Int): Int {
        val sx = remapX(rotation, v[0], v[1])
        val sy = remapY(rotation, v[0], v[1])
        val x = -sx / gEarth
        val y = -sy / gEarth
        val z = -v[2] / gEarth
        val g = sqrt(x * x + y * y + z * z)
        if (g < 0.8f || g > 1.2f) return held
        var now = held
        if (hypot(x.toDouble(), y.toDouble()) > 0.5f * g) {
            val angle = Math.toDegrees(atan2(x.toDouble(), -y.toDouble()))
            if (held < 1 || held > 4 || distance(angle, ANGLES[held]) > 60.0) {
                now = 1
                for (o in 2..4) {
                    if (distance(angle, ANGLES[o]) < distance(angle, ANGLES[now])) now = o
                }
            }
        } else if (abs(z) > 0.9f * g) {
            now = if (z < 0) 5 else 6
        }
        return now
    }

    private fun distance(a: Double, b: Double): Double {
        val d = abs(a - b) % 360.0
        return if (d > 180.0) 360.0 - d else d
    }
}
