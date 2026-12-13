// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.Locale

/**
 * Hardware capability checks, Android phantom-process & battery restrictions,
 * and first-run completion tracking. Tuned for iDroid Air so 2 GB RAM devices
 * auto-configure lightweight limits instead of being flagged unsupported.
 */
object Setup {
    private const val PREFS = "setup"
    private const val DONE = "done"
    private const val PHANTOM_ADB = "phantom-adb"

    private val CPU_REQUIRED = arrayOf("atomics")
    private val CPU_EMULATED = arrayOf("lrcpc", "jscvt", "paca", "pacg", "sha3")

    const val PHANTOM_ADB_COMMANDS =
        "adb shell device_config set_sync_disabled_for_tests persistent\n" +
            "adb shell device_config put activity_manager max_phantom_processes 2147483647\n" +
            "adb shell settings put global settings_enable_monitor_phantom_procs false"

    fun storageNeededWhole(c: Context): Long {
        val d = Device.current(c)
        val air = AirProfile.current(c)
        // With auto-clean enabled, Air needs peak archive + single rootfs footprint, saving post-install bloat.
        return if (air.autoCleanArchives) {
            (d.storageNeeded * 0.85).toLong()
        } else {
            d.storageNeeded
        }
    }

    fun storageNeededLocal(c: Context): Long = (storageNeededWhole(c) - FirmwareDownload.total(c)).coerceAtLeast(4L shl 30)

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun macGuideSeenFile(c: Context): File = File(Kernel.home(c), "mac-guide-seen")

    fun needsMacGuide(c: Context): Boolean =
        Device.current(c) == Device.MAC && Kernel.hasFirmware(c) && !macGuideSeenFile(c).exists()

    fun needed(c: Context): Boolean {
        if (!Kernel.hasFirmware(c)) return true
        if (File(Kernel.home(c), "setup-by-script").exists()) return false
        if (needsMacGuide(c)) return true
        return !prefs(c).getBoolean(DONE, false) || phantom(c) == Phantom.ON
    }

    fun markDone(c: Context) {
        prefs(c).edit().putBoolean(DONE, true).apply()
        if (Device.current(c) == Device.MAC) {
            try {
                macGuideSeenFile(c).createNewFile()
            } catch (_: IOException) {
            }
        }
    }

    fun firstBoot(c: Context): Boolean {
        if (!Device.current(c).ios()) return false
        return !File(Kernel.home(c), "root/private/var/mobile/Library/SpringBoard/IconState.plist").exists()
    }

    data class CpuCheck(
        val missingRequired: String?,
        val emulated: String?,
        val pauth: Boolean?
    )

    fun checkCpu(): CpuCheck {
        val arm64 = Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" }
        if (!arm64) return CpuCheck("", null, true)
        val have = mutableListOf<String>()
        try {
            BufferedReader(FileReader("/proc/cpuinfo")).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (!line.startsWith("Features")) continue
                    val idx = line.indexOf(':')
                    if (idx >= 0) {
                        have += line.substring(idx + 1).trim().split(Regex("\\s+"))
                    }
                    break
                }
            }
        } catch (_: IOException) {
            return CpuCheck(null, null, null)
        }
        if (have.isEmpty()) return CpuCheck(null, null, null)
        return CpuCheck(
            missingRequired = missingFeatures(have, CPU_REQUIRED),
            emulated = missingFeatures(have, CPU_EMULATED),
            pauth = have.contains("paca")
        )
    }

    private fun missingFeatures(have: List<String>, features: Array<String>): String? {
        val missing = features.filterNot { have.contains(it) }
        return if (missing.isEmpty()) null else missing.joinToString(", ")
    }

    fun kernelRelease(): String = Os.uname().release

    fun kernelMinVersion(pauth: Boolean?): String = if (pauth == false) "4.19" else "5.13"

    fun kernelOk(pauth: Boolean?): Boolean {
        if (pauth == false) return kernelVersionOk(kernelRelease(), 4, 19)
        return try {
            Os.prctl(60 /* PR_PAC_SET_ENABLED_KEYS */, 0, 0, 0, 0)
            true
        } catch (_: ErrnoException) {
            pauth == null && kernelVersionOk(kernelRelease(), 5, 13)
        }
    }

    fun kernelVersionOk(release: String, minMajor: Int, minMinor: Int): Boolean {
        val v = release.split(Regex("[.-]"))
        return try {
            val major = v[0].toInt()
            val minor = v[1].toInt()
            major > minMajor || (major == minMajor && minor >= minMinor)
        } catch (_: RuntimeException) {
            true
        }
    }

    fun totalMemory(c: Context): Long {
        val m = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java)?.getMemoryInfo(m)
        return m.totalMem
    }

    fun availableMemoryMiB(c: Context): Long {
        val m = ActivityManager.MemoryInfo()
        c.getSystemService(ActivityManager::class.java)?.getMemoryInfo(m)
        return m.availMem / (1024L * 1024L)
    }

    fun freeStorage(c: Context): Long = StatFs(Kernel.home(c).path).availableBytes

    fun storageNeeded(c: Context): Long {
        val have = FirmwareDownload.have(c).coerceIn(0L, FirmwareDownload.total(c))
        return (storageNeededWhole(c) - have).coerceAtLeast(0L)
    }

    fun storageOk(c: Context): Boolean = storageOk(c, storageNeeded(c))

    fun storageOkLocal(c: Context): Boolean = storageOk(c, storageNeededLocal(c))

    private fun storageOk(c: Context, needed: Long): Boolean =
        Kernel.hasFirmware(c) || freeStorage(c) >= needed || File(Kernel.home(c), "setup-ignore-space").exists()

    enum class Phantom { NONE, OFF, ADB, ON }

    fun phantom(c: Context): Phantom {
        if (Build.VERSION.SDK_INT < 31) return Phantom.NONE
        val flag = "settings_enable_monitor_phantom_procs"
        var v: String? = null
        try {
            v = Settings.Global.getString(c.contentResolver, flag)
        } catch (_: RuntimeException) {
        }
        if (v.isNullOrEmpty()) v = property("persist.sys.fflag.override.$flag")
        if (!flagOn(v)) return Phantom.OFF
        return if (prefs(c).getBoolean(PHANTOM_ADB, false)) Phantom.ADB else Phantom.ON
    }

    private fun flagOn(v: String?): Boolean = v.isNullOrEmpty() || v.toBoolean()

    fun phantomLiftedWithAdb(c: Context) {
        prefs(c).edit().putBoolean(PHANTOM_ADB, true).apply()
    }

    fun developerOptions(c: Context): Boolean =
        Settings.Global.getInt(c.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0

    fun batteryUnrestricted(c: Context): Boolean =
        c.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(c.packageName) == true

    private fun property(name: String): String? {
        return try {
            val p = ProcessBuilder("/system/bin/getprop", name).redirectErrorStream(true).start()
            try {
                BufferedReader(InputStreamReader(p.inputStream)).use { r ->
                    r.readLine()?.trim()
                }
            } finally {
                p.destroy()
            }
        } catch (_: IOException) {
            null
        }
    }

    fun bytes(n: Long): String {
        if (n >= 1_000_000_000L) return String.format(Locale.ROOT, "%.1f GB", n / 1e9)
        if (n >= 1_000_000L) return String.format(Locale.ROOT, "%.0f MB", n / 1e6)
        return String.format(Locale.ROOT, "%.0f KB", n / 1e3)
    }

    fun duration(c: Context, seconds: Long): String {
        if (seconds < 60) return c.getString(R.string.seconds)
        val minutes = (seconds + 59) / 60
        if (minutes < 60) return c.getString(R.string.minutes, minutes.toInt())
        return c.getString(R.string.hours_minutes, (minutes / 60).toInt(), (minutes % 60).toInt())
    }
}
