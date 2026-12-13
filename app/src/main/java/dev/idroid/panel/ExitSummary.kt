// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

/** Maps raw ikernel exit reason lines into exit_categories string-array indices. */
object ExitSummary {
    fun category(line: String?): Int {
        if (line == null) return 0
        if (line.contains("guest breakpoint")) return 1
        if (line.contains("panic")) return 2
        if (line.contains("abort")) return 3
        if (line.contains("exits, status")) return 4
        return 0
    }
}
