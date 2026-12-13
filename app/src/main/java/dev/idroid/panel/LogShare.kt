// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Arrays
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Collects host, Air profile, kernel, GPU, firmware, and iOS crash logs into one ZIP archive. */
object LogShare {
    private const val LOG_TAIL = 16L shl 20
    private const val CRASH_TAIL = 1L shl 20
    private const val CRASH_REPORTS = 30
    private val LOGS = arrayOf(
        "ikernel.log", "gpu-host.log", "gpu-probe.log",
        "fwprep.log", "fwprep-job.log", "fwprep-registry.log"
    )
    private val SETTINGS = arrayOf("ikernel.args", "ikernel.run", "gpu-host.args")
    private val CRASH_DIRS = arrayOf(
        "root/private/var/mobile/Library/Logs/CrashReporter",
        "root/private/var/root/Library/Logs/CrashReporter"
    )

    fun deviceInfo(c: Context): String {
        val current = Device.current(c)
        val installed = Device.listed().filter { it.installed(c) }.joinToString(", ") { it.displayName }
        val air = AirProfile.current(c)
        val totalMiB = Setup.totalMemory(c) shr 20
        val availMiB = Setup.availableMemoryMiB(c)
        return buildString {
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
            appendLine("RAM: $availMiB / $totalMiB MiB (detected=${air.detectedTier.key}, active=${air.activeTier.key})")
            appendLine("Air: fpsCap=${air.refreshCapHz}Hz, scale=${air.displayScale}, widthPt=${air.displayWidthPt}, conns=${air.downloadConnections}, autoClean=${air.autoCleanArchives}, staticSplash=${air.staticBootSplash}, flatWatch=${air.flatWatchCase}")
            appendLine("App: ${UpdateCheck.currentVersion(c)} (${c.packageName})")
            appendLine("Active guest: ${current.displayName} (${current.model}, ${current.system} ${current.version})")
            appendLine("Installed guests: ${installed.ifEmpty { "none" }}")
            appendLine("GPU mode: ${Gpu.TurnipMode.current(c).name}, refreshMode=${Gpu.RefreshMode.current(c).name}")
        }
    }

    @Throws(IOException::class)
    fun collect(c: Context): File {
        val dir = LogProvider.dir(c)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("no $dir")
        dir.listFiles()?.forEach { it.delete() }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val zip = File(dir, "idroid-air-logs-$stamp.zip")
        val home = Kernel.home(c)
        val logcatLimit = if (AirProfile.current(c).activeTier == RamTier.ULTRA_LOW_2GB) {
            1L shl 20
        } else {
            4L shl 20
        }
        ZipOutputStream(FileOutputStream(zip)).use { out ->
            text(out, "device.txt", "Collected ${Date()}\n\n${deviceInfo(c)}\n${listing(home)}")
            for (name in LOGS) tail(out, name, File(home, name), LOG_TAIL)
            for (name in SETTINGS) tail(out, name, File(home, name), LOG_TAIL)
            logcat(out, logcatLimit.toInt())
            for (d in CRASH_DIRS) crashReports(out, File(home, d))
        }
        return zip
    }

    fun shareSummary(a: Activity, text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        a.startActivity(Intent.createChooser(send, a.getString(R.string.exit_title)))
    }

    fun share(a: Activity, zip: File) {
        val uri = LogProvider.uri(a, zip)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, zip.name)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(zip.name, uri)
        val chooser = Intent.createChooser(send, a.getString(R.string.settings_logs))
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(a, InstallActivity::class.java)))
        a.startActivity(chooser)
    }

    private fun listing(home: File): String {
        val s = StringBuilder("files/:\n")
        val files = home.listFiles() ?: return s.append("  (cannot list)\n").toString()
        Arrays.sort(files)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        for (f in files) {
            s.append("  ").append(f.name)
            if (f.isDirectory) {
                s.append('/')
            } else {
                s.append("  ").append(f.length()).append(" bytes  ").append(time.format(Date(f.lastModified())))
            }
            s.append('\n')
        }
        return s.toString()
    }

    @Throws(IOException::class)
    private fun text(out: ZipOutputStream, name: String, text: String) {
        out.putNextEntry(ZipEntry(name))
        out.write(text.toByteArray(StandardCharsets.UTF_8))
        out.closeEntry()
    }

    @Throws(IOException::class)
    private fun tail(out: ZipOutputStream, name: String, f: File, max: Long) {
        if (!f.isFile) return
        try {
            RandomAccessFile(f, "r").use { r ->
                val len = r.length()
                val from = maxOf(0L, len - max)
                out.putNextEntry(ZipEntry(name))
                if (from > 0) {
                    out.write("[the first $from of $len bytes are left out]\n".toByteArray(StandardCharsets.UTF_8))
                }
                r.seek(from)
                if (from > 0) while (r.filePointer < len && r.read() != '\n'.code) {}
                val buf = ByteArray(64 shl 10)
                while (true) {
                    val n = r.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.closeEntry()
            }
        } catch (_: IOException) {
            out.closeEntry()
        }
    }

    @Throws(IOException::class)
    private fun logcat(out: ZipOutputStream, ringBytes: Int) {
        val p = try {
            ProcessBuilder("logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start()
        } catch (e: IOException) {
            text(out, "logcat.txt", "logcat did not start: $e\n")
            return
        }
        val ring = ByteArray(ringBytes)
        var total = 0L
        try {
            p.inputStream.use { input ->
                val buf = ByteArray(64 shl 10)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    var i = 0
                    while (i < n) {
                        val at = ((total + i) % ring.size).toInt()
                        val k = minOf(n - i, ring.size - at)
                        System.arraycopy(buf, i, ring, at, k)
                        i += k
                    }
                    total += n
                }
            }
        } finally {
            p.destroy()
        }
        out.putNextEntry(ZipEntry("logcat.txt"))
        if (total <= ring.size) {
            out.write(ring, 0, total.toInt())
        } else {
            val at = (total % ring.size).toInt()
            out.write(ring, at, ring.size - at)
            out.write(ring, 0, at)
        }
        out.closeEntry()
    }

    @Throws(IOException::class)
    private fun crashReports(out: ZipOutputStream, dir: File) {
        val files = dir.listFiles { f -> f.isFile } ?: return
        if (files.isEmpty()) return
        Arrays.sort(files) { x, y -> java.lang.Long.compare(y.lastModified(), x.lastModified()) }
        val prefix = "crash/" + (dir.parentFile?.parentFile?.parentFile?.name ?: "ios") + "/"
        for (i in 0 until minOf(files.size, CRASH_REPORTS)) {
            tail(out, prefix + files[i].name, files[i], CRASH_TAIL)
        }
    }
}
