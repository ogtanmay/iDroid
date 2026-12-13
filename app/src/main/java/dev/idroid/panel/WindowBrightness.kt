// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.view.Window
import android.view.WindowManager

/** Per-window brightness override helper without WRITE_SETTINGS permission. */
object WindowBrightness {
    private const val KEY = "windowBrightness"
    private const val FOLLOW = "windowBrightnessFollowSystem"

    private fun prefs(c: Context): SharedPreferences =
        c.getSharedPreferences("panel", Context.MODE_PRIVATE)

    fun isFollowingSystem(c: Context): Boolean {
        val p = prefs(c)
        return p.getBoolean(FOLLOW, !p.contains(KEY))
    }

    fun brightnessPercent(c: Context): Int = prefs(c).getInt(KEY, 50).coerceIn(0, 100)

    fun setFollowSystem(c: Context, follow: Boolean) {
        prefs(c).edit().putBoolean(FOLLOW, follow).apply()
    }

    fun setBrightness(c: Context, percent: Int) {
        prefs(c).edit().putInt(KEY, percent.coerceIn(0, 100)).apply()
    }

    fun apply(activity: Activity) {
        val follow = isFollowingSystem(activity)
        set(activity.window, if (follow) -1 else brightnessPercent(activity))
    }

    fun apply(window: Window, followSystem: Boolean, percent: Int) {
        set(window, if (followSystem) -1 else percent)
    }

    private fun set(w: Window, value: Int) {
        val p = w.attributes
        val level = if (value < 0) {
            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        } else {
            maxOf(0.04f, value / 100f)
        }
        if (p.screenBrightness == level) return
        p.screenBrightness = level
        w.attributes = p
    }
}
