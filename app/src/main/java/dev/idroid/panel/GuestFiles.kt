// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.util.AtomicFile
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * Synchronizes bundled iDroid guest drivers, daemons, IOKit registry, timezone,
 * 8-bit framebuffer preference, and Camera2 capabilities into the guest root volume.
 */
object GuestFiles {
    private const val TAG = "iDroid"

    fun install(c: Context, root: File) {
        val device = Device.current(c)
        if (device == Device.MAC) {
            copy(c, "assets/audio-mac/iDroidAudio.driver/", File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"))
            copy(c, "assets/daemons-mac/", File(root, "usr/libexec"))
            daemonJobs(c, root)
            timeZone(root, device)
            registry(c, root)
            return
        }
        if (!device.ios()) {
            daemonJobs(c, root)
            registry(c, root)
            return
        }
        copy(c, "assets/audio/iDroidAudio.driver/", File(root, "Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"))
        copy(c, "assets/daemons/", File(root, "usr/libexec"))
        daemonJobs(c, root)
        shallowFramebuffer(root)
        timeZone(root, device)
        registry(c, root)
        camera(c, root)
    }

    private fun camera(c: Context, root: File) {
        val staging = File(c.filesDir, "camera-provider")
        if (copy(c, "assets/camera/", staging) == 0) return
        val fwprep = File(c.applicationInfo.nativeLibraryDir, "libfwprep.so")
        if (!fwprep.exists()) return
        try {
            val lenses = CameraLink.capabilities(c)
            val inventory = File(c.filesDir, "camera-capabilities.json")
            val file = AtomicFile(inventory)
            val out = file.startWrite()
            try {
                out.write(lenses.toString().toByteArray(StandardCharsets.UTF_8))
                file.finishWrite(out)
            } catch (e: IOException) {
                file.failWrite(out)
                throw e
            }
            if (lenses.length() == 0) return
            val p = ProcessBuilder(
                fwprep.path,
                "camera",
                root.path,
                File(staging, "ISP.mediacapture").path,
                inventory.path
            )
                .redirectErrorStream(true)
                .redirectOutput(File(c.filesDir, "fwprep-camera.log"))
                .start()
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                Log.w(TAG, "Camera preparation timed out")
            } else if (p.exitValue() != 0) {
                Log.w(TAG, "Camera preparation failed (files/fwprep-camera.log)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot prepare camera", e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun timeZone(root: File, device: Device) {
        val zone = TimeZone.getDefault().id
        if (!zone.matches(Regex("[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*"))) return
        if (!File(root, "usr/share/zoneinfo.default/$zone").isFile) {
            Log.w(TAG, "Guest zone data has no $zone: its time zone stays as it is")
            return
        }
        val target = "/var/db/timezone/zoneinfo/$zone"
        setTimeZoneLink(File(root, "private/var/db/timezone/localtime"), target)
        if (device == Device.MAC) setTimeZoneLink(File(root, "private/etc/localtime"), target)
    }

    private fun setTimeZoneLink(link: File, target: String) {
        try {
            if (target == Os.readlink(link.path)) return
        } catch (_: ErrnoException) {
        }
        try {
            val fresh = File(link.path + ".new")
            fresh.delete()
            link.parentFile?.mkdirs()
            Os.symlink(target, fresh.path)
            Os.rename(fresh.path, link.path)
        } catch (e: ErrnoException) {
            Log.w(TAG, "cannot set guest time zone at $link", e)
        }
    }

    private fun registry(c: Context, root: File) {
        val fwprep = File(c.applicationInfo.nativeLibraryDir, "libfwprep.so")
        if (!fwprep.exists()) return
        val tree = File(FirmwareDownload.dir(c), Device.current(c).deviceTree())
        val cmd = mutableListOf(fwprep.path, "registry", "-root", root.path)
        if (tree.exists()) cmd += tree.path
        try {
            val parent = root.parentFile ?: return
            val p = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .redirectOutput(File(parent, "fwprep-registry.log"))
                .start()
            if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroy()
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep registry failed (files/fwprep-registry.log)")
        } catch (e: IOException) {
            Log.w(TAG, "cannot make the registry again", e)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun shallowFramebuffer(root: File) {
        val f = File(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist")
        val key = "CAEnableDeepFramebuffer"
        try {
            if (f.exists() && String(readAll(f), StandardCharsets.ISO_8859_1).contains(key)) return
            val parent = f.parentFile
            if (parent != null && !parent.isDirectory && !parent.mkdirs()) throw IOException("no $parent")
            val plist = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>$key</key>
	<false/>
</dict>
</plist>
"""
            val fresh = File(f.path + ".new")
            FileOutputStream(fresh).use { out -> out.write(plist.toByteArray(StandardCharsets.UTF_8)) }
            fresh.setReadable(true, false)
            if (!fresh.renameTo(f)) throw IOException("cannot put $f in place")
        } catch (e: IOException) {
            Log.w(TAG, "cannot set the framebuffer's depth", e)
        }
    }

    private fun daemonJobs(c: Context, root: File) {
        if (!File(root, "System/Library/xpc/launchd.plist").exists() &&
            !File(root, "System/Library/xpc/launchd.plist.orig").exists()
        ) return
        val fwprep = File(c.applicationInfo.nativeLibraryDir, "libfwprep.so")
        if (!fwprep.exists()) {
            Log.w(TAG, "no fwprep in this build: cannot register guest daemons")
            return
        }
        try {
            val parent = root.parentFile ?: return
            val p = ProcessBuilder(fwprep.path, "job", "-root", root.path)
                .redirectErrorStream(true)
                .redirectOutput(File(parent, "fwprep-job.log"))
                .start()
            if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroy()
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep job failed (files/fwprep-job.log)")
        } catch (e: IOException) {
            Log.w(TAG, "cannot register guest daemons", e)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    fun copy(c: Context, prefix: String, to: File): Int {
        var files = 0
        try {
            ZipFile(c.applicationInfo.sourceDir).use { apk ->
                val all = apk.entries()
                while (all.hasMoreElements()) {
                    val e = all.nextElement()
                    if (e.isDirectory || !e.name.startsWith(prefix)) continue
                    files++
                    val f = File(to, e.name.substring(prefix.length))
                    if (!f.canonicalPath.startsWith(to.canonicalPath + File.separator)) continue
                    f.parentFile?.mkdirs()
                    val bytes = apk.getInputStream(e).use { readAll(it) }
                    if (f.exists() && f.length() == bytes.size.toLong() && bytes.contentEquals(readAll(f))) continue
                    val fresh = File(f.path + ".new")
                    FileOutputStream(fresh).use { out -> out.write(bytes) }
                    if (!fresh.renameTo(f)) throw IOException("cannot put $f in place")
                    f.setExecutable(true, false)
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "cannot install $prefix", e)
            return 0
        }
        return files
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
}
