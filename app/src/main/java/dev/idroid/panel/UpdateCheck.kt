// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Checks GitHub releases once per app start and exposes release offers for Compose dialogs. */
object UpdateCheck {
    const val REPO = "tiann/iDroid"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val PREFS = "update"
    private const val SKIPPED = "skipped"
    private const val LATER = "later-version"
    private const val LATER_UNTIL = "later-until"
    private const val LATER_FOR = 24L * 3600L * 1000L

    data class Release(
        val version: String,
        val name: String,
        val notes: String,
        val download: String,
        val page: String
    )

    private var launched = false
    private val _pendingLaunchRelease = MutableStateFlow<Release?>(null)
    val pendingLaunchRelease: StateFlow<Release?> = _pendingLaunchRelease.asStateFlow()

    fun onLaunch(c: Context) {
        if (launched) return
        launched = true
        val app = c.applicationContext
        check(app) { newer, _ ->
            if (newer == null) return@check
            val p = prefs(app)
            if (newer.version == p.getString(SKIPPED, null)) return@check
            if (newer.version == p.getString(LATER, null) && System.currentTimeMillis() < p.getLong(LATER_UNTIL, 0L)) {
                return@check
            }
            _pendingLaunchRelease.value = newer
        }
    }

    fun dismissLaunchOffer() {
        _pendingLaunchRelease.value = null
    }

    fun markLater(c: Context, release: Release) {
        _pendingLaunchRelease.value = null
        prefs(c).edit()
            .putString(LATER, release.version)
            .putLong(LATER_UNTIL, System.currentTimeMillis() + LATER_FOR)
            .apply()
    }

    fun skipVersion(c: Context, release: Release) {
        _pendingLaunchRelease.value = null
        prefs(c).edit().putString(SKIPPED, release.version).apply()
    }

    fun check(c: Context, onResult: (newer: Release?, error: String?) -> Unit) {
        val current = currentVersion(c)
        val chinese = Locale.getDefault().language == "zh"
        val main = Handler(Looper.getMainLooper())
        Thread({
            var newer: Release? = null
            var error: String? = null
            try {
                val latest = fetch(current, chinese)
                if (compare(latest.version, current) > 0) newer = latest
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            main.post { onResult(newer, error) }
        }, "update-check").start()
    }

    fun currentVersion(c: Context): String {
        return try {
            c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "0"
        } catch (_: PackageManager.NameNotFoundException) {
            "0"
        }
    }

    fun open(c: Context, url: String) {
        try {
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: RuntimeException) {
            Toast.makeText(c, url, Toast.LENGTH_LONG).show()
        }
    }

    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Throws(Exception::class)
    private fun fetch(current: String, chinese: Boolean): Release {
        val h = URL(API).openConnection() as HttpURLConnection
        h.connectTimeout = 10_000
        h.readTimeout = 15_000
        h.setRequestProperty("Accept", "application/vnd.github+json")
        h.setRequestProperty("User-Agent", "iDroid-Air/$current")
        return try {
            val code = h.responseCode
            if (code != 200) throw IOException("HTTP $code")
            val j = JSONObject(read(h.inputStream))
            val tag = j.getString("tag_name")
            val page = j.optString("html_url", "https://github.com/$REPO/releases/latest")
            var download = page
            val assets = j.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    if (asset.optString("name").lowercase(Locale.ROOT).endsWith(".apk")) {
                        download = asset.optString("browser_download_url", page)
                        break
                    }
                }
            }
            val version = if (tag.startsWith("v", ignoreCase = true)) tag.substring(1) else tag
            Release(version, j.optString("name", tag), notes(j.optString("body", ""), chinese), download, page)
        } finally {
            h.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun read(stream: InputStream): String = stream.use { i ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = i.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        out.toString("UTF-8")
    }

    fun notes(rawBody: String, chinese: Boolean): String {
        val body = rawBody.replace("\r\n", "\n")
        val halves = body.split(Regex("\n---+\n"))
        var part = halves[0]
        if (halves.size > 1) {
            for (h in halves) {
                if (hasHan(h) == chinese) {
                    part = h
                    break
                }
            }
        }
        val out = StringBuilder()
        for (line in part.split("\n")) {
            var l = line.trim()
            if (l.matches(Regex(">?\\s*\\[![A-Z]+\\]"))) continue
            l = l.replaceFirst(Regex("^>\\s?"), "")
                .replaceFirst(Regex("^#{1,6}\\s+"), "")
                .replaceFirst(Regex("^[-*]\\s+"), "• ")
                .replace(Regex("\\[([^\\]]+)\\]\\([^)]+\\)"), "$1")
                .replace("**", "")
                .replace("`", "")
            if (l.isEmpty() && (out.isEmpty() || out.toString().endsWith("\n\n"))) continue
            out.append(l).append('\n')
        }
        return out.toString().trim()
    }

    private fun hasHan(s: String): Boolean {
        for (ch in s) {
            if (Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.HAN) return true
        }
        return false
    }

    fun compare(a: String, b: String): Int {
        val x = release(a).split(Regex("[^0-9]+"))
        val y = release(b).split(Regex("[^0-9]+"))
        val maxLen = maxOf(x.size, y.size)
        for (i in 0 until maxLen) {
            val p = if (i < x.size && x[i].isNotEmpty()) x[i].toLong() else 0L
            val q = if (i < y.size && y[i].isNotEmpty()) y[i].toLong() else 0L
            if (p != q) return if (p < q) -1 else 1
        }
        return 0
    }

    private fun release(version: String): String {
        val dash = version.indexOf('-')
        return if (dash < 0) version else version.substring(0, dash)
    }
}
