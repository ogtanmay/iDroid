// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import java.io.File

/**
 * iDroid Air adaptive memory and storage engine.
 * Detects device RAM capacity (including 2 GB and 3-4 GB phones), auto-applies lightweight
 * runtime limits on first launch, and persists manual user tuning.
 */
enum class RamTier(val key: String) {
    ULTRA_LOW_2GB("2gb"),
    LOW_4GB("4gb"),
    STANDARD("standard");

    companion object {
        fun detect(context: Context): RamTier {
            val am = context.getSystemService(ActivityManager::class.java)
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            val totalMiB = info.totalMem / (1024L * 1024L)
            return when {
                totalMiB <= 2800L -> ULTRA_LOW_2GB
                totalMiB <= 4600L -> LOW_4GB
                else -> STANDARD
            }
        }

        fun fromKey(key: String?): RamTier? = entries.firstOrNull { it.key == key }
    }
}

data class AirSettings(
    val detectedTier: RamTier,
    val activeTier: RamTier,
    val refreshCapHz: Int,         // 0 = Auto, 30, 60
    val displayScale: Int,         // PhoneDisplay.AUTO (-1), 2, 3
    val displayWidthPt: Int,       // 320, 346, 390, 460, 520
    val downloadConnections: Int,  // 1..6 (2 default on 2 GB Air)
    val autoCleanArchives: Boolean,
    val staticBootSplash: Boolean,
    val flatWatchCase: Boolean,
    val cameraLowMemReuse: Boolean,
    val hasManualOverrides: Boolean
)

data class StorageBreakdown(
    val archivesBytes: Long,
    val rootfsBytes: Long,
    val cachesAndLogsBytes: Long,
    val freeDeviceBytes: Long
) {
    val totalAppBytes: Long get() = archivesBytes + rootfsBytes + cachesAndLogsBytes
    val purgeableBytes: Long get() = archivesBytes + cachesAndLogsBytes
}

object AirProfile {
    private const val PREFS = "air-profile"
    private const val KEY_INIT = "initialized"
    private const val KEY_ACTIVE_TIER = "active_tier"
    private const val KEY_REFRESH_HZ = "refresh_hz"
    private const val KEY_SCALE = "display_scale"
    private const val KEY_WIDTH_PT = "display_width_pt"
    private const val KEY_CONNECTIONS = "download_connections"
    private const val KEY_AUTO_CLEAN = "auto_clean_archives"
    private const val KEY_STATIC_SPLASH = "static_boot_splash"
    private const val KEY_FLAT_WATCH = "flat_watch_case"
    private const val KEY_CAMERA_LOW_MEM = "camera_low_mem"
    private const val KEY_OVERRIDDEN = "manual_overridden"

    fun defaultsFor(tier: RamTier, detected: RamTier = tier): AirSettings = when (tier) {
        RamTier.ULTRA_LOW_2GB -> AirSettings(
            detectedTier = detected,
            activeTier = tier,
            refreshCapHz = 30,
            displayScale = 2,
            displayWidthPt = 346,
            downloadConnections = 2,
            autoCleanArchives = true,
            staticBootSplash = true,
            flatWatchCase = true,
            cameraLowMemReuse = true,
            hasManualOverrides = false
        )
        RamTier.LOW_4GB -> AirSettings(
            detectedTier = detected,
            activeTier = tier,
            refreshCapHz = 60,
            displayScale = 2,
            displayWidthPt = 390,
            downloadConnections = 3,
            autoCleanArchives = true,
            staticBootSplash = false,
            flatWatchCase = false,
            cameraLowMemReuse = true,
            hasManualOverrides = false
        )
        RamTier.STANDARD -> AirSettings(
            detectedTier = detected,
            activeTier = tier,
            refreshCapHz = 0,
            displayScale = PhoneDisplay.AUTO,
            displayWidthPt = 390,
            downloadConnections = 6,
            autoCleanArchives = true,
            staticBootSplash = false,
            flatWatchCase = false,
            cameraLowMemReuse = false,
            hasManualOverrides = false
        )
    }

    fun ensureInitialized(context: Context): AirSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_INIT, false)) {
            val detected = RamTier.detect(context)
            val def = defaultsFor(detected, detected)
            write(context, def, overridden = false)
            return def
        }
        return current(context)
    }

    fun current(context: Context): AirSettings {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val detected = RamTier.detect(context)
        if (!prefs.getBoolean(KEY_INIT, false)) {
            val def = defaultsFor(detected, detected)
            write(context, def, overridden = false)
            return def
        }
        val activeTier = RamTier.fromKey(prefs.getString(KEY_ACTIVE_TIER, null)) ?: detected
        val def = defaultsFor(activeTier, detected)
        return AirSettings(
            detectedTier = detected,
            activeTier = activeTier,
            refreshCapHz = prefs.getInt(KEY_REFRESH_HZ, def.refreshCapHz),
            displayScale = prefs.getInt(KEY_SCALE, def.displayScale),
            displayWidthPt = prefs.getInt(KEY_WIDTH_PT, def.displayWidthPt),
            downloadConnections = prefs.getInt(KEY_CONNECTIONS, def.downloadConnections).coerceIn(1, 6),
            autoCleanArchives = prefs.getBoolean(KEY_AUTO_CLEAN, def.autoCleanArchives),
            staticBootSplash = prefs.getBoolean(KEY_STATIC_SPLASH, def.staticBootSplash),
            flatWatchCase = prefs.getBoolean(KEY_FLAT_WATCH, def.flatWatchCase),
            cameraLowMemReuse = prefs.getBoolean(KEY_CAMERA_LOW_MEM, def.cameraLowMemReuse),
            hasManualOverrides = prefs.getBoolean(KEY_OVERRIDDEN, false)
        )
    }

    fun applyTierPreset(context: Context, tier: RamTier) {
        val detected = RamTier.detect(context)
        val preset = defaultsFor(tier, detected)
        write(context, preset, overridden = tier != detected)
    }

    fun update(context: Context, transform: (AirSettings) -> AirSettings): AirSettings {
        val updated = transform(current(context)).copy(hasManualOverrides = true)
        write(context, updated, overridden = true)
        return updated
    }

    fun resetToRecommended(context: Context): AirSettings {
        val detected = RamTier.detect(context)
        val def = defaultsFor(detected, detected)
        write(context, def, overridden = false)
        return def
    }

    private fun write(context: Context, settings: AirSettings, overridden: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_INIT, true)
            .putString(KEY_ACTIVE_TIER, settings.activeTier.key)
            .putInt(KEY_REFRESH_HZ, settings.refreshCapHz)
            .putInt(KEY_SCALE, settings.displayScale)
            .putInt(KEY_WIDTH_PT, settings.displayWidthPt)
            .putInt(KEY_CONNECTIONS, settings.downloadConnections.coerceIn(1, 6))
            .putBoolean(KEY_AUTO_CLEAN, settings.autoCleanArchives)
            .putBoolean(KEY_STATIC_SPLASH, settings.staticBootSplash)
            .putBoolean(KEY_FLAT_WATCH, settings.flatWatchCase)
            .putBoolean(KEY_CAMERA_LOW_MEM, settings.cameraLowMemReuse)
            .putBoolean(KEY_OVERRIDDEN, overridden)
            .apply()

        // Sync with legacy PhoneDisplay and Gpu.RefreshMode preferences
        context.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE).edit()
            .putInt(PhoneDisplay.WIDTH, settings.displayWidthPt)
            .putInt(PhoneDisplay.SCALE, settings.displayScale)
            .apply()
        val refreshMode = when (settings.refreshCapHz) {
            30 -> Gpu.RefreshMode.HZ30
            60 -> Gpu.RefreshMode.HZ60
            else -> Gpu.RefreshMode.AUTO
        }
        refreshMode.save(context)
    }
}

object StorageCleaner {
    fun inspect(context: Context): StorageBreakdown {
        var archives = 0L
        var rootfs = 0L
        var caches = 0L
        for (device in Device.listed()) {
            val home = device.homeIfExists(context) ?: continue
            val fw = File(home, "firmware")
            if (fw.isDirectory) archives += dirSize(fw)
            val root = File(home, "root")
            if (root.isDirectory) rootfs += dirSize(root)
            val staging = File(home, "root.new")
            if (staging.isDirectory) caches += dirSize(staging)
            val gpu = File(home, "gpu")
            if (gpu.isDirectory) caches += dirSize(gpu)
            home.listFiles()?.forEach { child ->
                if (child.isFile && (child.name.endsWith(".log") || child.name.endsWith(".tmp"))) {
                    caches += child.length()
                }
            }
        }
        val free = try {
            StatFs(context.filesDir.path).availableBytes
        } catch (_: Throwable) {
            0L
        }
        return StorageBreakdown(archives, rootfs, caches, free)
    }

    /**
     * Purges large downloaded firmware archives (.aea, .dmg, .part, .chunks, .inflated) after
     * preparation while retaining the small DeviceTree file needed for fast boot registry checks.
     */
    fun purgeFirmwareArchivesAfterInstall(context: Context, device: Device): Long {
        val fwDir = File(device.home(context), "firmware")
        if (!fwDir.isDirectory) return 0L
        var freed = 0L
        val keepTree = device.deviceTree()
        fwDir.listFiles()?.forEach { f ->
            if (f.name == keepTree) return@forEach
            val len = if (f.isDirectory) dirSize(f) else f.length()
            if (deleteRecursively(f)) {
                freed += len
            }
        }
        return freed
    }

    /**
     * One-tap cleaner invoked by the user in Settings: cleans unused firmware archives for
     * installed devices, staging directories, logs, and GPU temporary shader caches.
     */
    fun cleanNow(context: Context): Long {
        var freed = 0L
        for (device in Device.listed()) {
            val home = device.homeIfExists(context) ?: continue
            if (device.installed(context)) {
                freed += purgeFirmwareArchivesAfterInstall(context, device)
            }
            val staging = File(home, "root.new")
            if (staging.isDirectory) {
                val sz = dirSize(staging)
                if (deleteRecursively(staging)) freed += sz
            }
            val gpuTmp = File(home, "gpu/tmp")
            if (gpuTmp.isDirectory) {
                val sz = dirSize(gpuTmp)
                if (deleteRecursively(gpuTmp)) freed += sz
            }
            home.listFiles()?.forEach { child ->
                if (child.isFile && (child.name.endsWith(".log") || child.name.endsWith(".tmp"))) {
                    val sz = child.length()
                    if (child.delete()) freed += sz
                }
            }
        }
        val logZip = File(context.cacheDir, "logs")
        if (logZip.isDirectory) {
            val sz = dirSize(logZip)
            if (deleteRecursively(logZip)) freed += sz
        }
        return freed
    }

    private fun dirSize(dir: File): Long {
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val f = stack.removeLast()
            if (java.nio.file.Files.isSymbolicLink(f.toPath())) continue
            if (f.isDirectory) {
                f.listFiles()?.forEach { stack.addLast(it) }
            } else {
                total += f.length()
            }
        }
        return total
    }

    private fun deleteRecursively(file: File): Boolean {
        if (file.isDirectory && !java.nio.file.Files.isSymbolicLink(file.toPath())) {
            file.listFiles()?.forEach { deleteRecursively(it) }
        }
        return file.delete() || !file.exists()
    }
}
