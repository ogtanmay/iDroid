// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Manages the guest ikernel lifecycle, Air memory/display flags, and graceful detection
 * of bundled native runtime binaries.
 */
object Kernel {
    private const val TAG = "iDroid"
    private const val PANEL_GONE_MS = 5000L
    private const val HALT_STATUS = 'H'.code
    private const val RESTART_STATUS = 'R'.code
    private const val HOST_EXIT_MS = 3000L

    @Volatile
    var panelPort: Int = PanelLink.PORT
        private set

    @Volatile
    var stats: BootStats? = null
        private set

    private var process: Process? = null

    @Volatile
    private var generation: Int = 0

    private val bootLock = Any()

    fun interface EndListener {
        fun onEnd(restart: Boolean)
    }

    @Volatile
    var onEnd: EndListener? = null

    enum class State { NO_FIRMWARE, RUNNING, FAILED }

    @JvmStatic
    fun home(c: Context): File = Device.current(c).home(c)

    @JvmStatic
    fun hasFirmware(c: Context): Boolean = File(home(c), "root/sbin/launchd").exists()

    fun hasNativeKernel(c: Context): Boolean =
        File(c.applicationInfo.nativeLibraryDir, "libikernel.so").exists()

    @Synchronized
    fun boot(c: Context): State {
        if (!hasFirmware(c)) return State.NO_FIRMWARE
        if (process?.isAlive == true) return State.RUNNING
        ExitReport.finish()
        NetworkLink.start(c, home(c))
        panelPort = savedPort(c)
        if (panelAnswers()) return State.RUNNING

        synchronized(bootLock) {
            killAll()
            ++generation
        }

        val boot = BootStats(SystemClock.elapsedRealtime(), DisplayLink.frames())
        stats = boot
        val homeDir = home(c)
        val extra = lines(File(homeDir, "ikernel.args"))
        val override = overridePort(extra)
        val port = override ?: freePorts()
        HomeReady.forget(c)

        val ikernelFile = File(c.applicationInfo.nativeLibraryDir, "libikernel.so")
        if (!ikernelFile.exists()) {
            return launchFailed(c, boot, "libikernel.so missing in nativeLibraryDir", IOException("Native ikernel binary not bundled"))
        }

        val air = AirProfile.ensureInitialized(c)
        val cmd = mutableListOf(
            ikernelFile.path,
            "--root", File(homeDir, "root").path,
            "--battery-socket", BatteryLink.socketPath(c).path,
            "--torch-socket", TorchLink.socketPath(c).path
        )
        GuestFiles.install(c, File(homeDir, "root"))

        val device = Device.current(c)
        var display: PhoneDisplay? = null
        if (device == Device.PHONE) {
            val prefs = c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE)
            val quality = prefs.getInt(PhoneDisplay.SCALE, air.displayScale)
            val widthPt = prefs.getInt(PhoneDisplay.WIDTH, air.displayWidthPt)
            val power = if (quality == PhoneDisplay.AUTO) c.getSystemService(PowerManager::class.java) else null
            val saving = air.activeTier != RamTier.STANDARD || (power?.isPowerSaveMode == true)
            display = try {
                PhoneDisplay(widthPt, quality, saving).effective(extra)
            } catch (e: IllegalArgumentException) {
                return launchFailed(c, boot, "Invalid phone display option", e)
            }
            if (display != null && !extra.contains("--phone-display")) {
                cmd += listOf("--phone-display", display.spec())
            }
        } else if (device == Device.MAC) {
            val geom = Device.macPanelGeometry(c)
            cmd += listOf("--panel", "${geom[0]}x${geom[1]}@${geom[2]}", "--touch-rotate", "0")
        }

        val gpuOpts = Gpu.start(c, homeDir, display)
        cmd += gpuOpts
        if (gpuOpts.isEmpty()) {
            val limited = Gpu.limitedRate(c)
            if (limited > 0) cmd += listOf("--refresh", limited.toString())
        }
        if (device.ios() && gpuOpts.isEmpty()) {
            cmd += listOf("--guest-env", "CA_DISABLE_ASYNCHRONOUS=1")
        }
        if (air.activeTier != RamTier.STANDARD) {
            cmd += listOf("--guest-env", "IDROID_AIR_LOW_RAM=1")
        }
        if (override == null && port != PanelLink.PORT) {
            cmd += listOf("--panel-port", port.toString())
        }
        cmd += extra
        val requestsGpu = BootStats.requestsGpu(cmd)
        if (device.ios()) Locales.apply(c, File(homeDir, "root"))
        val program = lines(File(homeDir, "ikernel.run"))
        if (program.isEmpty()) cmd += "/sbin/launchd" else cmd += program

        val ended = File(homeDir, "ikernel.reboot")
        ended.delete()
        val thisBoot = generation

        return try {
            val startedProc = ProcessBuilder(cmd)
                .directory(homeDir)
                .redirectErrorStream(true)
                .redirectOutput(File(homeDir, "ikernel.log"))
                .start()
            process = startedProc
            synchronized(boot) {
                boot.launched = SystemClock.elapsedRealtime()
                boot.child = startedProc
                boot.gpu = requestsGpu
            }
            ExitReport.watch(c, startedProc)
            panelPort = port
            savePort(c, port)
            Log.i(TAG, "booted: ${ikernelFile.path}")
            watchEnd(c.applicationContext, startedProc, ended, thisBoot)
            State.RUNNING
        } catch (e: IOException) {
            launchFailed(c, boot, "cannot start ikernel", e)
        }
    }

    private fun launchFailed(c: Context, boot: BootStats, reason: String, e: Exception): State {
        synchronized(boot) { boot.failed = true }
        ExitReport.save(c, 0, 0, 0)
        Log.e(TAG, reason, e)
        return State.FAILED
    }

    fun started(): Boolean = process != null

    fun generation(): Int = generation

    fun report(boot: Int, block: Runnable) {
        synchronized(bootLock) {
            if (boot == generation) block.run()
        }
    }

    fun ended(): Boolean {
        val p = process
        return p != null && !p.isAlive
    }

    fun why(c: Context): String? {
        val log = File(home(c), "ikernel.log")
        val tail = 64 * 1024L
        try {
            RandomAccessFile(log, "r").use { f ->
                val from = maxOf(0L, f.length() - tail)
                f.seek(from)
                val b = ByteArray((f.length() - from).toInt())
                f.readFully(b)
                val lines = String(b, StandardCharsets.UTF_8).split("\n")
                var recent: String? = null
                for (i in lines.indices.reversed()) {
                    val line = lines[i].trim()
                    if (line.isEmpty()) continue
                    if (!(line.contains("guest breakpoint") || line.contains("exits, status") ||
                            line.contains("panic") || line.contains("abort"))
                    ) continue
                    if (line.contains("launchd") || line.contains("pid 1 ")) return shorten(line)
                    if (recent == null) recent = line
                }
                return recent?.let { shorten("last log: $it") }
            }
        } catch (e: IOException) {
            Log.w(TAG, "cannot read the end of $log", e)
        }
        return null
    }

    private fun shorten(line: String): String = if (line.length > 200) line.substring(0, 200) else line

    fun lines(f: File): List<String> {
        val args = mutableListOf<String>()
        if (!f.exists()) return args
        try {
            BufferedReader(FileReader(f)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) args += trimmed
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "cannot read $f", e)
        }
        return args
    }

    @Synchronized
    fun switchTo(c: Context, d: Device) {
        if (process == null) panelPort = savedPort(c)
        BackgroundService.stop()
        ExitReport.finish()
        killAll()
        stats = null
        process = null
        val deadline = SystemClock.uptimeMillis() + PANEL_GONE_MS
        while (panelAnswers() && SystemClock.uptimeMillis() < deadline) {
            SystemClock.sleep(50)
        }
        Device.select(c, d)
    }

    @Synchronized
    fun restartPhone(c: Context) {
        if (Device.current(c) != Device.PHONE || !hasFirmware(c)) return
        switchTo(c, Device.PHONE)
        boot(c)
    }

    private fun watchEnd(c: Context, p: Process, ended: File, boot: Int) {
        Thread({
            try {
                p.waitFor()
            } catch (_: InterruptedException) {
                return@Thread
            }
            val restart: Boolean
            synchronized(bootLock) {
                if (boot != generation) return@Thread
                var how: String? = null
                try {
                    how = String(Files.readAllBytes(ended.toPath()), StandardCharsets.US_ASCII).trim()
                } catch (_: IOException) {
                }
                ended.delete()
                val status = p.exitValue()
                restart = when {
                    how == "restart" || (how == null && status == RESTART_STATUS) -> true
                    how == "halt" || (how == null && status == HALT_STATUS) -> false
                    else -> return@Thread
                }
                ++generation
                Log.i(TAG, "iOS ended itself: ${if (restart) "restart" else "shut down"}")
            }
            shutdown()
            val listener = onEnd
            if (listener != null) listener.onEnd(restart)
            else if (restart) boot(c)
        }, "ikernel-end").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun shutdown() {
        BackgroundService.stop()
        ExitReport.finish()
        TorchLink.turnOff()
        killAll()
        stats = null
        process = null
    }

    private fun panelAnswers(): Boolean {
        val port = panelPort
        if (port <= 0) return false
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 300)
                s.soTimeout = 1000
                val magic = ByteArray(4)
                DataInputStream(s.getInputStream()).readFully(magic)
                ByteBuffer.wrap(magic).order(ByteOrder.LITTLE_ENDIAN).int == PanelLink.POWER
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun overridePort(args: List<String>): Int? {
        var port: Int? = null
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (!arg.startsWith("-")) break
            if (arg == "--panel-port" && i + 1 < args.size) {
                port = try {
                    val p = args[++i].toInt()
                    if (p in 1..65534) p else 0
                } catch (_: NumberFormatException) {
                    0
                }
            } else if (i + 1 < args.size) {
                i++
            }
            i++
        }
        return port
    }

    private fun freePorts(): Int {
        val deadline = SystemClock.uptimeMillis() + 1000
        while (!canBind(PanelLink.PORT) || !canBind(PanelLink.PORT + 1)) {
            if (SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(50)
                continue
            }
            var port = PanelLink.PORT + 2
            while (port < PanelLink.PORT + 34) {
                if (canBind(port) && canBind(port + 1)) {
                    Log.w(TAG, "another program has port ${PanelLink.PORT}: panel link on $port")
                    return port
                }
                port += 2
            }
            break
        }
        return PanelLink.PORT
    }

    private fun canBind(port: Int): Boolean {
        return try {
            ServerSocket().use { s ->
                s.reuseAddress = true
                s.bind(InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (_: IOException) {
            false
        }
    }

    private fun portFile(c: Context): File = File(home(c), "panel.port")

    private fun savedPort(c: Context): Int {
        val saved = lines(portFile(c))
        return try {
            val port = if (saved.isEmpty()) PanelLink.PORT else saved[0].toInt()
            if (port in 0..65534) port else PanelLink.PORT
        } catch (_: NumberFormatException) {
            PanelLink.PORT
        }
    }

    private fun savePort(c: Context, port: Int) {
        val f = portFile(c)
        if (port == PanelLink.PORT) {
            f.delete()
            return
        }
        try {
            FileWriter(f).use { w -> w.write("$port\n") }
        } catch (e: IOException) {
            Log.w(TAG, "cannot keep the panel link's port", e)
        }
    }

    private fun killAll() {
        val began = SystemClock.uptimeMillis()
        val entries = File("/proc").listFiles() ?: return
        val self = android.os.Process.myPid()
        val uid = android.os.Process.myUid()
        var mine = 0
        val hosts = mutableListOf<Int>()
        for (e in entries) {
            val pid = e.name.toIntOrNull() ?: continue
            if (pid == self) continue
            try {
                if (Os.stat(e.path).st_uid != uid) continue
            } catch (_: ErrnoException) {
                continue
            }
            ++mine
            try {
                val exe = Os.readlink("/proc/$pid/exe")
                when {
                    exe.endsWith("/libikernel.so") -> android.os.Process.killProcess(pid)
                    exe.endsWith("/${Gpu.HOST}") -> hosts += pid
                    Gpu.PROGRAMS.any { exe.endsWith("/$it") } -> android.os.Process.killProcess(pid)
                }
            } catch (_: ErrnoException) {
            }
        }
        Log.i(TAG, "killAll: ${entries.size} entries, $mine ours, ${SystemClock.uptimeMillis() - began} ms")
        for (pid in hosts) {
            try {
                Os.kill(pid, OsConstants.SIGTERM)
            } catch (_: ErrnoException) {
            }
        }
        val deadline = SystemClock.uptimeMillis() + HOST_EXIT_MS
        for (pid in hosts) {
            while (File("/proc/$pid").exists() && SystemClock.uptimeMillis() < deadline) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (File("/proc/$pid").exists()) android.os.Process.killProcess(pid)
        }
    }
}
