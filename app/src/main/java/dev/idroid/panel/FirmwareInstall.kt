// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStreamReader
import java.util.UUID

/**
 * Unpacks downloaded or local IPSW firmware via libfwprep.so (using zero-copy SCM_RIGHTS
 * descriptor handoff for local IPSWs) and auto-purges firmware archives upon success when
 * enabled in AirProfile.
 */
class FirmwareInstall(
    c: Context,
    private val local: Uri? = null
) {
    enum class Phase { IDLE, RUNNING, DONE, FAILED }

    class Status {
        @Volatile var phase: Phase = Phase.IDLE
        @Volatile var step: Int = -1
        @Volatile var done: Long = 0L
        @Volatile var startedAt: Long = 0L
        @Volatile var error: String? = null
    }

    private val context: Context = c.applicationContext

    @Volatile
    private var process: Process? = null

    @Volatile
    private var stopped = false

    fun stop() {
        stopped = true
        process?.destroyForcibly()
    }

    fun run(): Boolean {
        val device = Device.current(context)
        val stepWeights = device.installWeights
        weights = stepWeights
        status.step = -1
        status.done = 0L
        status.startedAt = System.nanoTime()
        status.error = null
        status.phase = Phase.RUNNING

        val home = Kernel.home(context)
        val root = File(home, "root")
        val staging = staging(context)
        val libs = context.applicationInfo.nativeLibraryDir
        val fwprep = File(libs, "libfwprep.so")
        var lastError: String? = null
        val socketPath = if (local == null) {
            null
        } else {
            File(home, "ipsw-${UUID.randomUUID().toString().take(12)}.sock")
        }

        if (!fwprep.exists()) {
            status.error = context.getString(R.string.runtime_missing_native)
            status.phase = Phase.FAILED
            return false
        }

        try {
            val pfd = if (local == null) null else context.contentResolver.openFileDescriptor(local, "r")
            pfd.use { fd ->
                if (local != null && fd == null) throw IOException("Cannot open local IPSW")
                val cmd = mutableListOf(
                    fwprep.path,
                    "install",
                    "-firmware", FirmwareDownload.dir(context).path,
                    "-root", staging.path,
                    "-ikernel", "$libs/libikernel.so",
                    "-device", device.model
                )
                if (fd != null && socketPath != null) {
                    try {
                        Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_SET)
                    } catch (e: ErrnoException) {
                        throw IOException("Select a local, seekable IPSW file", e)
                    }
                    cmd += listOf("-local-ipsw", "-local-ipsw-socket", socketPath.absolutePath)
                }
                val proc = ProcessBuilder(cmd)
                    .directory(home)
                    .redirectError(File(home, "fwprep.log"))
                    .start()
                process = proc
                if (stopped) proc.destroyForcibly()
                if (fd != null && socketPath != null && !stopped) sendFirmwareFd(proc, socketPath, fd)

                var base = 0L
                var finished = false
                BufferedReader(InputStreamReader(proc.inputStream)).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        val w = line.split(" ", limit = 3)
                        when {
                            w[0] == "step" && w.size > 1 -> {
                                if (status.step >= 0 && status.step < stepWeights.size) {
                                    base += stepWeights[status.step]
                                }
                                status.step = indexOf(w[1])
                                if (w[1] == "done") finished = true
                                status.done = base
                            }
                            w[0] == "progress" && w.size > 2 && status.step >= 0 && status.step < stepWeights.size -> {
                                val a = w[1].toLong()
                                val t = w[2].split(" ")[0].toLong()
                                val weight = stepWeights[status.step]
                                val part = if (status.step <= 1) {
                                    minOf(a, weight)
                                } else if (t > 0) {
                                    (weight * (a.toDouble() / t)).toLong()
                                } else {
                                    0L
                                }
                                status.done = base + part
                            }
                            w[0] == "error" && line.length > 6 -> {
                                lastError = line.substring(6)
                            }
                        }
                    }
                }

                val exit = proc.waitFor()
                if (stopped) {
                    status.phase = Phase.IDLE
                    return false
                }
                if (exit != 0 || !finished) {
                    throw IOException(lastError ?: "fwprep exited with $exit")
                }
                if (root.exists() && !deleteTree(root)) throw IOException("cannot remove the old $root")
                if (!staging.renameTo(root)) throw IOException("cannot rename $staging")
                if (AirProfile.current(context).autoCleanArchives) {
                    val freed = StorageCleaner.purgeFirmwareArchivesAfterInstall(context, device)
                    if (freed > 0L) Log.i(TAG, "Air auto-clean purged ${Setup.bytes(freed)} of firmware archives")
                }
                status.done = total()
                status.phase = Phase.DONE
                Log.i(TAG, "firmware installed")
                return true
            }
        } catch (e: Exception) {
            Log.e(TAG, "firmware install failed (files/fwprep.log)", e)
            val message = if (stopped) null else integrityError(device, lastError)
            status.error = message ?: context.getString(R.string.install_failed, e.message ?: "")
            status.phase = if (stopped) Phase.IDLE else Phase.FAILED
            return false
        } finally {
            val p = process
            if (p != null && p.isAlive) {
                p.destroyForcibly()
                try {
                    p.waitFor()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            process = null
            socketPath?.delete()
            if (local != null) {
                File(FirmwareDownload.dir(context), device.deviceTree() + ".local").delete()
            }
            if (status.phase != Phase.DONE) deleteTree(staging)
        }
    }

    private fun integrityError(device: Device, error: String?): String? {
        if (error == null) return null
        val causes = error.split(": ")
        for (i in 0 until causes.size - 1) {
            val cause = causes[i + 1]
            val matches = (cause.startsWith("invalid ") && (cause.endsWith(" HMAC") || cause.contains(" checksum"))) ||
                cause.startsWith("integrity check failed")
            if (!matches) continue
            for (member in device.members) {
                if (causes[i] != FirmwareDownload.file(context, member).path) continue
                if (local != null) return context.getString(R.string.install_corrupt_local)
                return if (FirmwareDownload.deleteMember(context, member)) {
                    context.getString(R.string.install_corrupt_download)
                } else {
                    null
                }
            }
        }
        return null
    }

    @Throws(IOException::class, InterruptedException::class)
    private fun sendFirmwareFd(proc: Process, path: File, fd: ParcelFileDescriptor) {
        val deadline = System.nanoTime() + 15_000_000_000L
        var last: IOException? = null
        while (!stopped && proc.isAlive && System.nanoTime() < deadline) {
            try {
                LocalSocket().use { socket ->
                    try {
                        socket.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    } catch (e: IOException) {
                        last = e
                        Thread.sleep(50)
                        return@use
                    }
                    if (socket.peerCredentials.uid != android.os.Process.myUid()) {
                        throw IOException("Unexpected firmware socket peer")
                    }
                    socket.setFileDescriptorsForSend(arrayOf<FileDescriptor>(fd.fileDescriptor))
                    socket.outputStream.write(1)
                    socket.outputStream.flush()
                    return
                }
            } catch (e: IOException) {
                throw e
            }
        }
        throw IOException("Firmware descriptor handoff failed", last)
    }

    companion object {
        private const val TAG = "iDroid"
        private val STEPS = arrayOf("system", "cryptex", "cache", "registry", "data")

        @Volatile
        private var weights: LongArray = Device.PHONE.installWeights

        @JvmField
        val status = Status()

        fun total(): Long = weights.sum()

        fun staging(c: Context): File = File(Kernel.home(c), "root.new")

        fun stepName(): String? {
            val s = status.step
            return if (s in STEPS.indices) STEPS[s] else null
        }

        fun installStep(c: Context): String {
            return when (stepName()) {
                "system" -> c.getString(R.string.install_system)
                "cryptex" -> c.getString(R.string.install_cryptex)
                "cache" -> c.getString(R.string.install_cache)
                "registry" -> c.getString(R.string.install_registry)
                "data" -> c.getString(R.string.install_data)
                else -> c.getString(R.string.install_starting)
            }
        }

        fun progressDetail(c: Context): String {
            if (status.phase == Phase.RUNNING) {
                val done = status.done
                val totalVal = total()
                val elapsed = (System.nanoTime() - status.startedAt) / 1e9
                if (elapsed >= 10 && done > 0 && done >= totalVal / 100.0 && done < totalVal) {
                    val left = elapsed * (totalVal - done) / done
                    if (left <= 24 * 60 * 60) {
                        return c.getString(R.string.time_left, Setup.duration(c, left.toLong()))
                    }
                }
            }
            return c.getString(R.string.install_keep_open)
        }

        private fun indexOf(step: String): Int = STEPS.indexOf(step)

        private fun deleteTree(f: File): Boolean {
            if (f.isDirectory && !java.nio.file.Files.isSymbolicLink(f.toPath())) {
                f.listFiles()?.forEach { deleteTree(it) }
            }
            return f.delete() || !f.exists()
        }
    }
}
