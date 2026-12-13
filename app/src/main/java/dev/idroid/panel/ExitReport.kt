// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Persists a safe, log-free summary of the last unexpected guest exit. */
object ExitReport {
    private const val KEY = "latest"
    private var watched: Process? = null
    private var started: Long = 0L
    private var owner: Context? = null

    data class SavedExit(val id: String, val summary: String)

    fun watch(context: Context, child: Process) {
        owner = context.applicationContext
        watched = child
        started = SystemClock.elapsedRealtime()
        Thread({
            try {
                child.waitFor()
                synchronized(Kernel::class.java) {
                    if (child === watched) finish()
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }, "guest-exit").start()
    }

    fun finish() {
        val c = owner
        owner = null
        val child = watched
        watched = null
        if (c == null || child == null || child.isAlive) return
        val code = child.exitValue()
        if (code != 0) {
            save(c, code, (SystemClock.elapsedRealtime() - started) / 1000L, ExitSummary.category(Kernel.why(c)))
        }
    }

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("guest-exit", Context.MODE_PRIVATE)

    @Synchronized
    fun save(c: Context, code: Int, seconds: Long, category: Int) {
        prefs(c).edit().clear()
            .putString(KEY, UUID.randomUUID().toString())
            .putString("version", UpdateCheck.currentVersion(c))
            .putInt("api", Build.VERSION.SDK_INT)
            .putString("system", Device.current(c).system)
            .putString("time", Instant.now().truncatedTo(ChronoUnit.MINUTES).toString())
            .putInt("code", code)
            .putLong("seconds", seconds)
            .putInt("category", category)
            .apply()
    }

    private fun format(c: Context, p: SharedPreferences): String {
        val code = p.getInt("code", 0)
        val categories = c.resources.getStringArray(R.array.exit_categories)
        val catIndex = p.getInt("category", 0).coerceIn(0, categories.lastIndex)
        val detail = if (code == 0) {
            c.getString(R.string.exit_launch)
        } else {
            c.getString(R.string.exit_status, p.getLong("seconds", 0L), code, categories[catIndex])
        }
        val sys = p.getString("system", if (p.getBoolean("watch", false)) "watchOS" else "iOS")
        return "iDroid Air ${p.getString("version", "")} / Android API ${p.getInt("api", 0)} / $sys\n" +
            "${p.getString("time", "")}\n$detail"
    }

    @Synchronized
    fun read(c: Context): SavedExit? {
        val p = prefs(c)
        val id = p.getString(KEY, null) ?: return null
        return SavedExit(id, format(c, p))
    }

    @Synchronized
    fun clear(c: Context, id: String) {
        val p = prefs(c)
        if (id == p.getString(KEY, null)) {
            p.edit().clear().apply()
        }
    }
}
