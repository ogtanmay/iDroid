// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files

sealed interface NetworkCheckDialogState {
    data object Hidden : NetworkCheckDialogState
    data class ConfirmRun(val device: Device, val message: String) : NetworkCheckDialogState
    data class InProgress(val device: Device, val message: String) : NetworkCheckDialogState
    data class Info(val message: String) : NetworkCheckDialogState
}

/**
 * Coordinates host Android network status inspection and exclusive guest network diagnostics.
 */
object NetworkCheck {
    private val _state = MutableStateFlow<NetworkCheckDialogState>(NetworkCheckDialogState.Hidden)
    val state: StateFlow<NetworkCheckDialogState> = _state.asStateFlow()

    @Volatile
    private var activeDevice: Device? = null

    @Volatile
    private var running = false

    @Volatile
    private var unseenMessage: String? = null

    private fun androidNetwork(c: Context): String {
        return try {
            val cm = c.getSystemService(ConnectivityManager::class.java)
                ?: return c.getString(R.string.net_unknown)
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                ?: return c.getString(R.string.net_offline)
            val base = c.getString(
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    R.string.net_validated
                } else {
                    R.string.net_unverified
                }
            )
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) "$base · VPN" else base
        } catch (_: RuntimeException) {
            c.getString(R.string.net_unknown)
        }
    }

    private fun host(c: Context): String = c.getString(R.string.net_host, androidNetwork(c)) + "\n\n"

    fun openDialog(c: Context, device: Device) {
        if (running && activeDevice != null) {
            val dev = activeDevice!!
            _state.value = NetworkCheckDialogState.InProgress(dev, host(c) + c.getString(R.string.net_in_progress, dev.system))
            return
        }
        val unseen = unseenMessage
        if (unseen != null && activeDevice == device) {
            _state.value = NetworkCheckDialogState.Info(c.getString(R.string.net_previous, unseen))
            unseenMessage = null
            activeDevice = null
            return
        }
        if (!device.installed(c)) {
            _state.value = NetworkCheckDialogState.Info(host(c) + c.getString(R.string.net_not_running))
            return
        }
        _state.value = NetworkCheckDialogState.ConfirmRun(
            device = device,
            message = host(c) + c.getString(R.string.net_consent, device.system)
        )
    }

    fun startCheck(c: Context, device: Device) {
        if (running) {
            val dev = activeDevice ?: device
            _state.value = NetworkCheckDialogState.InProgress(dev, host(c) + c.getString(R.string.net_in_progress, dev.system))
            return
        }
        val app = c.applicationContext
        activeDevice = device
        unseenMessage = null
        running = true
        _state.value = NetworkCheckDialogState.InProgress(device, host(app) + app.getString(R.string.net_in_progress, device.system))
        Thread({
            val result = try {
                check(app, device)
            } catch (_: Exception) {
                app.getString(R.string.net_unavailable)
            }
            val full = host(app) + result
            running = false
            if (_state.value is NetworkCheckDialogState.InProgress) {
                _state.value = NetworkCheckDialogState.Info(full)
                activeDevice = null
                unseenMessage = null
            } else {
                unseenMessage = full
            }
        }, "guest-network-check").start()
    }

    fun dismiss() {
        _state.value = NetworkCheckDialogState.Hidden
        if (!running) {
            activeDevice = null
            unseenMessage = null
        }
    }

    @Throws(IOException::class, ErrnoException::class)
    private fun check(c: Context, device: Device): String {
        if (Device.current(c) != device || !device.ios() || !device.installed(c)) {
            return c.getString(R.string.net_not_running)
        }
        val file = File(device.home(c), "network-check.report")
        Files.deleteIfExists(file.toPath())
        val fd = Os.open(
            file.path,
            OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or OsConstants.O_RDONLY or OsConstants.O_CLOEXEC,
            0x180
        )
        try {
            if (!Installer.checkNetwork(c, device)) return c.getString(R.string.net_not_running)
            val deadline = SystemClock.elapsedRealtime() + 22_000L
            val codes = ByteArray(3)
            var n = 0
            while (SystemClock.elapsedRealtime() < deadline) {
                if (Device.current(c) != device) return c.getString(R.string.net_unavailable)
                val bytes = Os.read(fd, codes, n, codes.size - n)
                if (bytes > 0) n += bytes
                if (NetworkReport.complete(codes, n)) break
                SystemClock.sleep(150)
            }
            return report(c, device.system, String(codes, 0, n, StandardCharsets.US_ASCII))
        } finally {
            try {
                Os.close(fd)
            } finally {
                Files.deleteIfExists(file.toPath())
            }
        }
    }

    private fun report(c: Context, system: String, codes: String): String {
        if (codes == "B") return c.getString(R.string.net_busy, system)
        val stages = NetworkReport.stages(codes) ?: return c.getString(R.string.net_unavailable)
        return c.getString(
            R.string.net_report,
            system,
            status(c, stages[0]),
            status(c, stages[1]),
            status(c, stages[2])
        )
    }

    private fun status(c: Context, code: Char): String = when (code) {
        '+' -> c.getString(R.string.net_ok)
        '-' -> c.getString(R.string.net_failed)
        'H' -> c.getString(R.string.net_http)
        'S' -> c.getString(R.string.net_tls)
        'T' -> c.getString(R.string.net_timeout)
        else -> c.getString(R.string.net_skipped)
    }
}
