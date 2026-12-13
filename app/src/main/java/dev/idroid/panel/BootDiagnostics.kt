// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.Locale

/** Builds a live diagnostic snapshot of host RAM, thermal state, and active guest boot milestones. */
object BootDiagnostics {
    private fun seconds(stamp: Long, base: Long): String =
        if (stamp < 0) "—" else String.format(Locale.ROOT, "%.1f s", maxOf(0L, stamp - base) / 1000.0)

    fun snapshot(c: Context): String {
        val m = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java)?.getMemoryInfo(m)
        var heat = "—"
        if (Build.VERSION.SDK_INT >= 29) {
            val status = c.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: -1
            val levels = c.resources.getStringArray(R.array.diag_heat)
            if (status in levels.indices) heat = levels[status]
        }
        val host = c.getString(R.string.diag_host, m.availMem shr 20, m.totalMem shr 20, heat)
        val b = Kernel.stats
        val boot = if (b == null) {
            c.getString(R.string.diag_none)
        } else {
            synchronized(b) {
                val now = SystemClock.elapsedRealtime()
                c.getString(
                    R.string.diag_boot,
                    if (b.ended()) c.getString(R.string.diag_ended) else seconds(now, b.start),
                    seconds(b.launched, b.start),
                    seconds(b.connected, b.start),
                    seconds(b.first, b.start),
                    seconds(b.ready, b.start),
                    if (b.last < 0) "—" else seconds(now, b.last),
                    if (b.fps < 0) "—" else b.fps.toString(),
                    if (b.sampled < 0) "—" else seconds(now, b.sampled),
                    if (b.launched < 0) "—" else if (b.gpu) "GPU" else "CPU"
                )
            }
        }
        return "$boot\n\n$host"
    }
}
