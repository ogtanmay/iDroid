// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/**
 * Unpacks IPA Payload/ entries into iOS's inbox and wakes the guest installer daemon.
 */
object Installer {
    private const val TAG = "iDroid"
    const val ACTION = "dev.idroid.panel.INSTALL"
    private val worker = Executors.newSingleThreadExecutor()

    private val _historyVisible = MutableStateFlow(false)
    val historyVisible: StateFlow<Boolean> = _historyVisible.asStateFlow()

    fun showHistory() {
        _historyVisible.value = true
    }

    fun hideHistory() {
        _historyVisible.value = false
    }

    fun displayName(c: Context, u: Uri): String? {
        if (u.scheme == "file") return u.lastPathSegment
        try {
            c.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
                if (cur.moveToFirst() && !cur.isNull(0)) return cur.getString(0)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "no name for $u", e)
        }
        return null
    }

    fun recover(c: Context) {
        val device = Device.current(c)
        if (!device.ios()) return
        val home = device.home(c)
        worker.execute {
            try {
                InstallJobs(home).recover()
            } catch (e: IOException) {
                Log.w(TAG, "Cannot recover IPA jobs", e)
            }
        }
    }

    fun handle(activity: Activity, intent: Intent?) {
        if (intent == null || intent.action != ACTION || intent.clipData == null) return
        val app = activity.applicationContext
        val device = Device.current(app)
        if (!device.ios()) return
        val home = device.home(app)
        val clip = intent.clipData ?: return
        worker.execute {
            try {
                val store = InstallJobs(home)
                try {
                    store.recover()
                } catch (e: IOException) {
                    Log.w(TAG, "Cannot recover earlier IPA jobs", e)
                }
                val queue = LinkedHashMap<InstallJobs.Job, Uri>()
                for (i in 0 until clip.itemCount) {
                    val u = clip.getItemAt(i).uri ?: continue
                    val name = displayName(app, u)
                    val job = InstallJobs.Job(InstallJobs.newId(), name ?: u.lastPathSegment.toString())
                    try {
                        store.save(job, "queued", "")
                        queue[job] = u
                    } catch (e: Exception) {
                        Log.e(TAG, "Cannot queue IPA", e)
                        toast(app, app.getString(R.string.ipa_status_error))
                    }
                }
                for ((job, uri) in queue) {
                    try {
                        install(app, store, job, uri)
                    } catch (e: Exception) {
                        Log.e(TAG, "Cannot save IPA result", e)
                        toast(app, app.getString(R.string.ipa_status_error))
                    }
                }
                store.recover()
            } catch (e: Exception) {
                Log.e(TAG, "IPA queue unavailable", e)
                toast(app, app.getString(R.string.ipa_status_error))
            }
        }
        showHistory()
    }

    @Throws(IOException::class)
    private fun install(c: Context, store: InstallJobs, job: InstallJobs.Job, uri: Uri) {
        val inbox = store.inbox
        val part = File(inbox, "${job.id}.part")
        var staging: File? = null
        var failure: String? = null
        try {
            if (!inbox.isDirectory && !inbox.mkdirs()) throw IOException("Cannot create inbox")
            store.save(job, "unpacking", "")
            if (!part.mkdir()) throw IOException("Cannot create staging directory")
            staging = part
            val found = unpack(c, uri, part, store, job)
            if (found != 0) {
                failure = c.getString(if (found < 0) R.string.ipa_not_zip else R.string.ipa_no_payload, job.name)
            } else {
                store.save(job, "waiting", "")
                if (!part.renameTo(File(inbox, job.id))) throw IOException("Cannot publish IPA")
            }
        } catch (e: IpaSpace.Full) {
            failure = if (e.needed < 0) {
                c.getString(R.string.ipa_storage_full)
            } else {
                c.getString(R.string.ipa_no_space, Setup.bytes(e.needed), Setup.bytes(e.free))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Cannot unpack IPA", e)
            failure = if (diskFull(e)) {
                c.getString(R.string.ipa_storage_full)
            } else {
                c.getString(R.string.ipa_read_failed, job.name) + (e.message?.let { " $it" } ?: "")
            }
        }
        if (failure != null) {
            store.fail(job, staging, failure)
        } else {
            wake(File(inbox, ".wake"))
        }
    }

    fun installClip(context: Context) {
        val c = context.applicationContext
        worker.execute {
            val inbox = InstallJobs(Device.PHONE.home(c)).inbox
            val entry = File(inbox, InstallJobs.newId())
            val stage = File("$entry.part")
            try {
                if (GuestFiles.copy(c, "assets/clip/", stage) < 2 || !stage.renameTo(entry)) {
                    throw IOException("Could not stage Clip")
                }
                wake(File(inbox, ".wake"))
                toast(c, c.getString(R.string.clip_pending))
            } catch (_: IOException) {
                InstallJobs.deletePart(stage)
                toast(c, c.getString(R.string.clip_failed))
            }
        }
    }

    @Throws(IOException::class)
    private fun unpack(c: Context, uri: Uri, to: File, store: InstallJobs, job: InstallJobs.Job): Int {
        val space = IpaSpace { to.usableSpace }
        val bufSize = if (AirProfile.current(c).activeTier == RamTier.ULTRA_LOW_2GB) 32 shl 10 else 64 shl 10
        c.contentResolver.openAssetFileDescriptor(uri, "r").use { asset ->
            if (asset == null) throw IOException("no stream")
            val length = asset.parcelFileDescriptor.statSize
            val whole = length >= 0 && asset.startOffset == 0L &&
                (asset.declaredLength < 0 || asset.declaredLength == length)
            space.check(
                if (whole) IpaSpace.payloadBytes(File("/proc/self/fd/${asset.parcelFileDescriptor.fd}")) else 0L
            )
            ZipInputStream(BufferedInputStream(asset.createInputStream(), bufSize)).use { zip ->
                return extract(to, store, job, zip, space, bufSize)
            }
        }
    }

    @Throws(IOException::class)
    private fun extract(
        to: File,
        store: InstallJobs,
        job: InstallJobs.Job,
        zip: ZipInputStream,
        space: IpaSpace,
        bufSize: Int
    ): Int {
        var any = false
        var payload = false
        var last = SystemClock.elapsedRealtime()
        val buf = ByteArray(bufSize)
        while (true) {
            val e: ZipEntry = zip.nextEntry ?: break
            any = true
            val f = InstallJobs.payloadFile(to, e.name) ?: continue
            payload = true
            space.entry()
            if (e.isDirectory) {
                f.mkdirs()
                continue
            }
            f.parentFile?.mkdirs()
            FileOutputStream(f).use { out ->
                while (true) {
                    val n = zip.read(buf)
                    if (n <= 0) break
                    space.beforeWrite(n)
                    out.write(buf, 0, n)
                    job.bytes += n
                    val now = SystemClock.elapsedRealtime()
                    if (now - last >= 350) {
                        store.save(job, "unpacking", "")
                        last = now
                    }
                }
            }
        }
        space.check(0)
        return if (!any) -1 else if (payload) 0 else 1
    }

    private fun diskFull(error: Throwable?): Boolean {
        var t = error
        while (t != null) {
            if (t is ErrnoException && t.errno == OsConstants.ENOSPC) return true
            t = t.cause
        }
        return false
    }

    private fun wake(fifo: File) {
        signal(fifo, '\n'.code.toByte())
    }

    @JvmStatic
    fun quickAction(c: Context, command: Byte): Boolean =
        signal(File(Device.PHONE.home(c), "quick-actions.fifo"), command)

    fun checkNetwork(c: Context, device: Device): Boolean =
        device.ios() && Device.current(c) == device && device.installed(c) &&
            signal(File(device.home(c), "quick-actions.fifo"), 'D'.code.toByte())

    private fun signal(fifo: File, command: Byte): Boolean {
        return try {
            val fd: FileDescriptor = Os.open(
                fifo.path,
                OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW,
                0
            )
            try {
                OsConstants.S_ISFIFO(Os.fstat(fd).st_mode) && Os.write(fd, byteArrayOf(command), 0, 1) == 1
            } finally {
                Os.close(fd)
            }
        } catch (e: Exception) {
            Log.i(TAG, "Guest FIFO unavailable: ${e.message}")
            false
        }
    }

    private fun toast(c: Context, text: String) {
        Log.w(TAG, text)
        Handler(Looper.getMainLooper()).post { Toast.makeText(c, text, Toast.LENGTH_LONG).show() }
    }
}
