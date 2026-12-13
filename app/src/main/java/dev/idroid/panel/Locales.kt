// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Syncs Android locale, languages, keyboards, clock format, dark mode, and accessibility prefs to iOS.
 */
object Locales {
    private const val TAG = "iDroid"

    private val SIMPLE_KEYBOARDS = setOf(
        "en", "de", "fr", "es", "it", "pt", "nl", "sv", "da", "nb", "fi", "pl", "cs", "sk",
        "hu", "ro", "tr", "ru", "uk", "el", "hr", "ca", "id", "ms", "vi"
    )

    fun apply(c: Context, root: File) {
        val fwprep = File(c.applicationInfo.nativeLibraryDir, "libfwprep.so")
        if (!fwprep.exists()) return
        val cmd = mutableListOf(fwprep.path, "locale", "-root", root.path)
        val all = LocaleList.getDefault()
        val l = if (all.isEmpty) Locale.getDefault() else all[0]
        cmd += listOf("-locale", iosLocale(l))

        val langs = StringBuilder()
        for (i in 0 until all.size()) {
            if (i > 0) langs.append(',')
            langs.append(all[i].toLanguageTag())
        }
        if (langs.isNotEmpty()) cmd += listOf("-languages", langs.toString())

        val kbs = StringBuilder()
        for (i in 0 until all.size()) {
            val k = all[i]
            val lang = k.language
            val region = k.country
            if (!lang.matches(Regex("[a-z]{2,3}")) || !region.matches(Regex("[A-Z]{2}")) || !SIMPLE_KEYBOARDS.contains(lang)) {
                continue
            }
            if (kbs.isNotEmpty()) kbs.append(',')
            kbs.append(lang).append('_').append(region)
        }
        if (kbs.isNotEmpty()) cmd += listOf("-keyboards", kbs.toString())

        cmd += listOf("-hour24", if (DateFormat.is24HourFormat(c)) "yes" else "no")
        val night = c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        if (night != Configuration.UI_MODE_NIGHT_UNDEFINED) {
            cmd += listOf("-dark", if (night == Configuration.UI_MODE_NIGHT_YES) "yes" else "no")
        }
        accessibility(c, cmd)
        try {
            val parent = root.parentFile ?: return
            val p = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(File(parent, "fwprep-locale.log"))
                .start()
            if (!p.waitFor(15, TimeUnit.SECONDS)) p.destroy()
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep locale failed (files/fwprep-locale.log)")
        } catch (e: IOException) {
            Log.w(TAG, "cannot hand Android's locale to iOS", e)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun accessibility(c: Context, cmd: MutableList<String>) {
        cmd += listOf("-textsize", textSize(c.resources.configuration.fontScale))
        val animations = Settings.Global.getFloat(c.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        cmd += listOf("-reducemotion", if (animations == 0f) "yes" else "no")
        if (Build.VERSION.SDK_INT >= 31) {
            val weight = c.resources.configuration.fontWeightAdjustment
            if (weight != Configuration.FONT_WEIGHT_ADJUSTMENT_UNDEFINED) {
                cmd += listOf("-boldtext", if (weight > 0) "yes" else "no")
            }
        }
    }

    fun textSize(scale: Float): String {
        val size = when {
            scale < 0.9f -> "S"
            scale < 1.07f -> "L"
            scale < 1.22f -> "XL"
            scale < 1.4f -> "XXL"
            scale < 1.65f -> "XXXL"
            scale < 1.9f -> "AccessibilityM"
            else -> "AccessibilityL"
        }
        return "UICTContentSizeCategory$size"
    }

    fun iosLocale(l: Locale): String {
        val s = StringBuilder(if (l.language.isEmpty()) "en" else l.language)
        if (l.script.isNotEmpty()) s.append('-').append(l.script)
        if (l.country.isNotEmpty()) s.append('_').append(l.country)
        return s.toString()
    }
}
