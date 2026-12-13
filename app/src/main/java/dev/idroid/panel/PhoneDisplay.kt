// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import kotlin.math.roundToInt

/**
 * Logical iPhone viewport dimensions and pixel scale fixed for one boot.
 * Supports Air defaults (e.g. 346pt @2x on 2 GB RAM) while remaining manually tunable.
 */
class PhoneDisplay(
    requested: Int,
    requestedQuality: Int,
    saving: Boolean = false
) {
    val points: Int
    val quality: Int
    val scale: Int
    val width: Int
    val height: Int

    init {
        points = if (WIDTHS.contains(requested)) requested else 390
        quality = if (requestedQuality == AUTO || requestedQuality == 2) requestedQuality else 3
        scale = if (quality == AUTO) (if (saving) 2 else 3) else quality
        width = points * scale
        height = 2 * (points * 422f / 390f).roundToInt() * scale
    }

    fun spec(): String = "${mode()}@$scale"

    fun effective(args: List<String>): PhoneDisplay? {
        val i = args.lastIndexOf("--phone-display")
        if (i < 0 && quality == AUTO && args.contains("--panel")) return null
        if (i < 0) return if (standard()) null else this
        if (i + 1 < args.size) {
            for (w in WIDTHS) {
                for (s in 2..3) {
                    val candidate = PhoneDisplay(w, s)
                    if (candidate.spec() == args[i + 1]) return candidate
                }
            }
        }
        throw IllegalArgumentException("Invalid --phone-display")
    }

    fun standard(): Boolean = points == 390 && scale == 3

    fun mode(): String = "${width}x${height}"

    companion object {
        const val PREFS = "phone-display"
        const val WIDTH = "points"
        const val SCALE = "scale"
        const val AUTO = -1
        val WIDTHS = intArrayOf(320, 346, 390, 460, 520)
    }
}
