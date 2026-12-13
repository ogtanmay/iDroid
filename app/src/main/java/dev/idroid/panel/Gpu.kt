// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.math.roundToInt

/**
 * Hardware rendering host bridge, Turnip mode selection, GPU floor probe, and Air refresh caps.
 */
object Gpu {
    private const val TAG = "iDroid"
    private const val SOCKET = "@dev.idroid.panel.gpu"
    private const val BUNDLE = "assets/gpu/reims-graphics.bundle/"
    private const val WATCH_BUNDLE = "assets/gpu-watch/reims-graphics.bundle/"
    private const val MAC_BUNDLE = "assets/gpu-mac/reims-graphics.bundle/"
    const val HOST = "libgpuhost.so"
    val PROGRAMS = arrayOf(HOST, "libreims_vgpu_compile.so", "libidroidrelay.so")
    const val TURNIP = "libvulkan_freedreno.so"
    private const val SHIM = "libidroid_vulkan.so"
    private const val DRIVER = "gpu-driver"

    fun supportsHost(): Boolean = Build.VERSION.SDK_INT >= 30

    enum class TurnipMode(val label: Int, vararg val env: String) {
        SAFE(R.string.settings_turnip_safe, "TU_DEBUG=noubwc"),
        UBWC_HINT(R.string.settings_turnip_ubwc_hint, "TU_DEBUG=", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1"),
        UBWC(R.string.settings_turnip_ubwc, "TU_DEBUG="),
        SYSMEM(R.string.settings_turnip_sysmem, "TU_DEBUG=sysmem,noubwc");

        fun save(c: Context) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name).apply()
        }

        companion object {
            private const val PREF = "turnip_mode"

            fun current(c: Context): TurnipMode {
                val saved = c.getSharedPreferences("panel", Context.MODE_PRIVATE).getString(PREF, SAFE.name)
                return try {
                    valueOf(saved ?: SAFE.name)
                } catch (_: IllegalArgumentException) {
                    SAFE
                }
            }
        }
    }

    enum class RefreshMode(val label: Int, val detail: Int, val hz: Int) {
        AUTO(R.string.settings_refresh_auto, R.string.settings_refresh_auto_detail, 0),
        HZ60(R.string.settings_refresh_60, R.string.settings_refresh_60_detail, 60),
        HZ30(R.string.settings_refresh_30, R.string.settings_refresh_30_detail, 30);

        fun save(c: Context) {
            c.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString(PREF, name).apply()
        }

        companion object {
            private const val PREF = "refresh_mode"
            private const val LEGACY_CAP_60 = "cap-60hz"

            fun current(c: Context): RefreshMode {
                val prefs = c.getSharedPreferences("panel", Context.MODE_PRIVATE)
                val saved = prefs.getString(PREF, null)
                if (saved == null) return if (prefs.getBoolean(LEGACY_CAP_60, false)) HZ60 else AUTO
                return try {
                    valueOf(saved)
                } catch (_: IllegalArgumentException) {
                    AUTO
                }
            }
        }
    }

    enum class Probe { YES, APPS, NO_HOST, REFUSED }

    fun start(c: Context, home: File, display: PhoneDisplay?): List<String> {
        if (!supportsHost()) return emptyList()
        val libs = c.applicationInfo.nativeLibraryDir
        val host = File(libs, HOST)
        if (!host.exists() || File(home, "no-gpu").exists()) return emptyList()
        val dir = File(home, "gpu")
        val log = File(home, "gpu-host.log")
        File(dir, "tmp").mkdirs()
        try {
            val device = Device.current(c)
            val bundleDst = File(home, "root/System/Library/Extensions/reims-graphics.bundle")
            val bundleAsset = when (device) {
                Device.WATCH -> WATCH_BUNDLE
                Device.MAC -> MAC_BUNDLE
                else -> BUNDLE
            }
            if (!installBundle(c, bundleAsset, bundleDst)) {
                val hasMacBundle = device == Device.MAC && File(bundleDst, "Contents/MacOS/reims-graphics").exists()
                if (!hasMacBundle) return emptyList()
            }
            val order = drivers(c, home)
            log.delete()
            val watch = device == Device.WATCH
            var stuck = false
            val passes = if (watch) 2 else 1
            for (pass in 0 until passes) {
                if (stuck) break
                for (turnip in order) {
                    val small = pass == 1
                    val cmd = mutableListOf(host.path)
                    cmd += driver(c, turnip)
                    val flags = Kernel.lines(File(home, "gpu-host.args"))
                    if (flags.isEmpty()) cmd += "-v" else cmd += flags
                    if (device == Device.MAC) {
                        val geom = Device.macPanelGeometry(c)
                        cmd += listOf("--mode", "${geom[0]}x${geom[1]}")
                    } else if (display != null) {
                        cmd += listOf("--mode", display.mode())
                    } else if (device != Device.WATCH) {
                        panel(home)?.let { cmd += listOf("--mode", "${it[0]}x${it[1]}") }
                    }
                    cmd += listOf("--display", "$libs/libidroidrelay.so", SOCKET)
                    val from = log.length()
                    val p = launch(cmd, dir, log, small)
                    if (listens(p, log, from, SOCKET)) {
                        Log.i(TAG, "GPU host up (${if (turnip) "Turnip" else "system"}${if (small) ", apps only" else ""})")
                        remember(c, home, turnip)
                        val o = options(c, home).toMutableList()
                        if (small) o += listOf("--gpu-not", "backboardd")
                        return o
                    }
                    val ended = end(p)
                    Log.w(TAG, "GPU host failed with ${if (turnip) "Turnip" else "system"}")
                    if (!ended) {
                        stuck = true
                        break
                    }
                }
            }
            Log.w(TAG, "no GPU host (files/gpu-host.log): drawing on CPU")
        } catch (e: IOException) {
            Log.w(TAG, "no GPU host: drawing on CPU", e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return emptyList()
    }

    fun probe(c: Context): Probe {
        if (!supportsHost()) return Probe.NO_HOST
        val host = File(c.applicationInfo.nativeLibraryDir, HOST)
        if (!host.exists()) return Probe.NO_HOST
        val home = Kernel.home(c)
        val dir = File(home, "gpu")
        val log = File(home, "gpu-probe.log")
        File(dir, "tmp").mkdirs()
        log.delete()
        try {
            val watch = Device.current(c) == Device.WATCH
            var stuck = false
            val passes = if (watch) 2 else 1
            for (pass in 0 until passes) {
                if (stuck) break
                for (turnip in drivers(c, null)) {
                    val cmd = mutableListOf(host.path)
                    cmd += driver(c, turnip)
                    cmd += listOf("-v", "$SOCKET-probe")
                    val from = log.length()
                    val p = launch(cmd, dir, log, pass == 1)
                    val up = listens(p, log, from, "$SOCKET-probe")
                    val ended = end(p)
                    if (up) {
                        remember(c, home, turnip)
                        return if (pass == 1) Probe.APPS else Probe.YES
                    }
                    if (!ended) {
                        stuck = true
                        break
                    }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "GPU probe error", e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return Probe.REFUSED
    }

    private fun drivers(c: Context, home: File?): List<Boolean> {
        val carried = carriesTurnip(c)
        val preferTurnip = carried && home != null && preferTurnip(home, stamp(c), Device.current(c))
        val order = mutableListOf(preferTurnip)
        if (carried) order += !preferTurnip
        return order
    }

    fun preferTurnip(home: File, stamp: String, device: Device): Boolean {
        val record = Kernel.lines(File(home, DRIVER))
        if (record == listOf("turnip", stamp)) return true
        return device == Device.MAC && record == listOf("system", stamp) &&
            says(File(home, "gpu-host.log"), 0, "(rt-device-lost)")
    }

    fun carriesTurnip(c: Context): Boolean {
        val libs = File(c.applicationInfo.nativeLibraryDir)
        return File(libs, TURNIP).exists() && File(libs, SHIM).exists()
    }

    private fun driver(c: Context, turnip: Boolean): List<String> {
        if (!turnip) return emptyList()
        val o = mutableListOf<String>()
        for (env in TurnipMode.current(c).env) {
            o += listOf("--env", env)
        }
        o += listOf("--driver", c.applicationInfo.nativeLibraryDir)
        return o
    }

    private fun remember(c: Context, home: File?, turnip: Boolean) {
        if (home == null) return
        val record = "${if (turnip) "turnip" else "system"}\n${stamp(c)}\n"
        try {
            FileOutputStream(File(home, DRIVER)).use { out ->
                out.write(record.toByteArray(StandardCharsets.UTF_8))
            }
        } catch (e: IOException) {
            Log.w(TAG, "cannot record GPU driver", e)
        }
    }

    private fun stamp(c: Context): String {
        val installed = try {
            @Suppress("DEPRECATION")
            c.packageManager.getPackageInfo(c.packageName, 0).lastUpdateTime
        } catch (_: Exception) {
            0L
        }
        return "$installed ${Build.FINGERPRINT}"
    }

    private fun end(p: Process): Boolean {
        p.destroy()
        if (p.waitFor(3, TimeUnit.SECONDS)) return true
        p.destroyForcibly()
        return p.waitFor(3, TimeUnit.SECONDS)
    }

    private fun launch(cmd: List<String>, dir: File, log: File, small: Boolean): Process {
        val b = ProcessBuilder(cmd)
            .directory(dir)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        b.environment()["HOME"] = dir.path
        if (small) b.environment()["M2V_SMALL_FLOOR"] = "1"
        b.environment()["TMPDIR"] = File(dir, "tmp").path
        return b.start()
    }

    private fun listens(p: Process, log: File, from: Long, socket: String): Boolean {
        val ready = "gpu-host: listening on $socket\n"
        for (i in 0 until 150) {
            val said = says(log, from, ready)
            if (!p.isAlive) return false
            if (said) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun panel(home: File): IntArray? {
        var w = 0
        var h = 0
        for (line in Kernel.lines(File(home, "root/System/Library/Caches/idroid/identity"))) {
            try {
                if (line.startsWith("panel_width=")) w = line.substring(12).trim().toInt()
                else if (line.startsWith("panel_height=")) h = line.substring(13).trim().toInt()
            } catch (_: NumberFormatException) {
                return null
            }
        }
        return if (w > 0 && h > 0) intArrayOf(w, h) else null
    }

    fun probeDetail(c: Context, outcome: Probe): String {
        val detail = StringBuilder()
        if (outcome != Probe.NO_HOST) {
            val log = File(Kernel.home(c), "gpu-probe.log")
            try {
                RandomAccessFile(log, "r").use { r ->
                    val b = ByteArray(minOf(r.length(), 65536L).toInt())
                    r.readFully(b)
                    for (raw in String(b, StandardCharsets.UTF_8).split("\n")) {
                        val line = raw.trim()
                        if (!line.contains("the device is below the runtime floor: it lacks") &&
                            !line.contains("the device is below the runtime's floor: it lacks") &&
                            !line.startsWith("gpu-host:")
                        ) continue
                        val limit = minOf(1024, 4096 - detail.length - if (detail.isNotEmpty()) 1 else 0)
                        if (limit < 2) break
                        if (detail.isNotEmpty()) detail.append('\n')
                        detail.append(if (line.length > limit) line.substring(0, limit - 1) + "…" else line)
                        if (detail.length >= 4096) break
                    }
                }
            } catch (_: IOException) {
            }
        }
        return outcome.name + "\n" + if (detail.isEmpty()) c.getString(R.string.gpu_detail_missing) else detail.toString()
    }

    private fun options(c: Context, home: File): List<String> {
        val o = mutableListOf("--gpu", SOCKET)
        val cameraProvider = File(home, "root/System/Library/MediaCapture/ISP.mediacapture")
        if (!cameraProvider.isFile) o += listOf("--gpu-not", "cameracaptured")
        if (Device.current(c) != Device.MAC) {
            o += listOf(
                "--guest-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                "--guest-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1"
            )
        }
        o += listOf(
            "--guest-env", "RB_DISABLE_GPU=1",
            "--guest-env", "CA_DISABLE_COMPUTE_BLUR=1",
            "--guest-env", "CA_DISABLE_BACKDROP_COMPUTE=1"
        )
        var allowed = allowedRate(c, false)
        val limit = AirProfile.current(c).refreshCapHz
        if (limit > 0 && allowed > limit) allowed = limit.toFloat()
        if (allowed >= 10) o += listOf("--refresh", allowed.roundToInt().toString())
        return o
    }

    fun limitedRate(c: Context): Int {
        val limit = AirProfile.current(c).refreshCapHz
        return if (limit > 0 && allowedRate(c, false) > limit) limit else 0
    }

    fun allowedRate(c: Context, saver: Boolean): Float {
        var allowed = 0f
        val d = c.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY) ?: return 0f
        var peak = Settings.System.getFloat(c.contentResolver, "peak_refresh_rate", 0f)
        if (saver) peak = minOf(if (peak == 0f) 60f else peak, 60f)
        val active = d.mode.refreshRate
        for (m in d.supportedModes) {
            if (m.physicalWidth == d.mode.physicalWidth &&
                m.physicalHeight == d.mode.physicalHeight &&
                (peak == 0f || m.refreshRate <= peak + 1)
            ) {
                allowed = maxOf(allowed, m.refreshRate)
            }
        }
        if (allowed == 0f) allowed = if (peak == 0f) active else minOf(active, peak)
        return allowed
    }

    private fun installBundle(c: Context, from: String, to: File): Boolean {
        var any = false
        ZipFile(c.applicationInfo.sourceDir).use { apk ->
            val all = apk.entries()
            while (all.hasMoreElements()) {
                val e = all.nextElement()
                if (e.isDirectory || !e.name.startsWith(from)) continue
                any = true
                val f = File(to, e.name.substring(from.length))
                if (!f.canonicalPath.startsWith(to.canonicalPath + File.separator)) continue
                f.parentFile?.mkdirs()
                val bytes = apk.getInputStream(e).use { readAll(it) }
                if (f.exists() && f.length() == bytes.size.toLong() && bytes.contentEquals(readAll(f))) continue
                val fresh = File(f.path + ".new")
                FileOutputStream(fresh).use { out -> out.write(bytes) }
                if (!fresh.renameTo(f)) throw IOException("cannot put $f in place")
            }
        }
        return any
    }

    private fun readAll(input: InputStream): ByteArray {
        val all = ByteArrayOutputStream()
        val buf = ByteArray(65536)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            all.write(buf, 0, n)
        }
        return all.toByteArray()
    }

    private fun readAll(f: File): ByteArray = FileInputStream(f).use { readAll(it) }

    private fun says(log: File, from: Long, what: String): Boolean {
        return try {
            RandomAccessFile(log, "r").use { r ->
                r.seek(minOf(from, r.length()))
                val b = ByteArray(minOf(r.length() - r.filePointer, 65536L).toInt())
                r.readFully(b)
                String(b, StandardCharsets.ISO_8859_1).contains(what)
            }
        } catch (_: IOException) {
            false
        }
    }
}
