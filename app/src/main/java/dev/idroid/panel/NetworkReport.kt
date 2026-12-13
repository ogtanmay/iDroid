// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

/**
 * Parses the compact 3-stage guest network report (en0, DNS, HTTPS).
 */
object NetworkReport {
    private val STAGES_REGEX = Regex("[+-](?:[-T]|\\+[+HTS-]?)?")

    fun complete(codes: ByteArray, n: Int): Boolean =
        n == 3 || (n == 2 && codes[1] != '+'.code.toByte()) || (n == 1 && codes[0] == 'B'.code.toByte())

    fun stages(codes: String): String? {
        if (!STAGES_REGEX.matches(codes)) return null
        if (codes.length == 1) return codes + "T?"
        if (codes.length == 2) return codes + if (codes[1] == '+') "T" else "?"
        return codes
    }
}
