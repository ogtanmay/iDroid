// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Client end of ikernel's torch link: bridges iOS flashlight requests to CameraManager.
 */
object TorchLink {
    private const val TAG = "iDroid"
    const val REQUEST_MAGIC = 0x52544449 // 'IDTR'
    const val STATUS_MAGIC = 0x53544449 // 'IDTS'
    const val REQUEST_OFF = 0
    const val REQUEST_ON = 1
    const val REQUEST_RELEASE = 2

    private var app: Context? = null
    private val lock = Object()
    private val hwLock = Object()
    private val state = TorchLinkState()
    private var cm: CameraManager? = null

    @Volatile
    private var callbackHandler: Handler? = null
    private var cameraId: String? = null
    private var maxStrength = 0
    private var lastStatus: ByteArray? = null
    private var fresh = false
    private var socket: LocalSocket? = null
    private var started = false

    fun socketPath(c: Context): File = File(Kernel.home(c), "torch.sock")

    @Synchronized
    fun start(c: Context) {
        if (app == null) app = c.applicationContext
        begin()
    }

    fun turnOff() {
        val startedNow = synchronized(this) { started }
        if (startedNow) turnOffIfOwned()
    }

    private fun begin() {
        val ctx = app ?: return
        if (started) return
        started = true
        cm = ctx.getSystemService(CameraManager::class.java)
        probeHardware()
        synchronized(lock) {
            state.configureHardware(cameraId != null, maxStrength)
        }
        publishStatus()
        val manager = cm
        val id = cameraId
        if (manager != null && id != null) {
            val cbThread = HandlerThread("torch-callback")
            cbThread.start()
            val handler = Handler(cbThread.looper)
            callbackHandler = handler
            try {
                manager.registerTorchCallback(object : CameraManager.TorchCallback() {
                    override fun onTorchModeUnavailable(camId: String) {
                        if (id != camId) return
                        synchronized(lock) { state.onTorchModeUnavailable() }
                        publishStatus()
                    }

                    override fun onTorchModeChanged(camId: String, enabled: Boolean) {
                        if (id != camId) return
                        val cur = if (enabled) {
                            if (Build.VERSION.SDK_INT >= 33 && maxStrength > 1) readStrengthLevel() else 1
                        } else {
                            0
                        }
                        val publish = synchronized(lock) { state.onTorchModeChanged(enabled, cur) }
                        if (publish) publishStatus()
                    }

                    override fun onTorchStrengthLevelChanged(camId: String, newStrengthLevel: Int) {
                        if (id != camId) return
                        synchronized(lock) { state.onTorchStrengthLevelChanged(newStrengthLevel) }
                        publishStatus()
                    }
                }, handler)
            } catch (e: RuntimeException) {
                callbackHandler = null
                cbThread.quitSafely()
                Log.w(TAG, "cannot register torch callback", e)
            }
        }
        Thread(::run, "torch-link").start()
    }

    private fun probeHardware() {
        val manager = cm ?: return
        var fallbackId: String? = null
        var fallbackMax = 0
        try {
            for (id in manager.cameraIdList) {
                val cc = manager.getCameraCharacteristics(id)
                val has = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
                if (has != true) continue
                val max = maxStrengthFor(cc)
                val facing = cc.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = id
                    maxStrength = max
                    return
                }
                if (fallbackId == null) {
                    fallbackId = id
                    fallbackMax = max
                }
            }
        } catch (e: CameraAccessException) {
            Log.w(TAG, "cannot query camera flash", e)
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot query camera flash", e)
        }
        cameraId = fallbackId
        maxStrength = fallbackMax
    }

    private fun maxStrengthFor(cc: CameraCharacteristics): Int {
        if (Build.VERSION.SDK_INT >= 33) {
            val max = maxStrengthApi33(cc)
            if (max != null && max > 1) return max
        }
        return 1
    }

    @RequiresApi(33)
    private fun maxStrengthApi33(cc: CameraCharacteristics): Int? =
        cc.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL)

    @RequiresApi(33)
    private fun readStrengthLevel(): Int {
        val manager = cm ?: return maxStrength
        val id = cameraId ?: return maxStrength
        return try {
            val level = manager.getTorchStrengthLevel(id)
            if (level > 0) minOf(maxStrength, level) else maxStrength
        } catch (_: CameraAccessException) {
            maxStrength
        } catch (_: RuntimeException) {
            maxStrength
        }
    }

    @RequiresApi(33)
    @Throws(CameraAccessException::class)
    private fun turnOnWithStrengthApi33(strengthLevel: Int) {
        val manager = cm ?: return
        val id = cameraId ?: return
        manager.turnOnTorchWithStrengthLevel(id, strengthLevel)
    }

    private fun publishStatus() {
        synchronized(lock) {
            lastStatus = state.encodeStatus()
            fresh = true
            lock.notifyAll()
        }
    }

    private fun postOwnershipBarrier(epoch: Long) {
        val h = callbackHandler
        if (h != null) {
            h.post { synchronized(lock) { state.onOwnershipBarrier(epoch) } }
        } else {
            synchronized(lock) { state.onOwnershipBarrier(epoch) }
        }
    }

    private fun applyRequest(s: LocalSocket, requestedOp: Int, level: Float) {
        var op = requestedOp
        if (op == REQUEST_ON && (level.isNaN() || level.isInfinite() || level <= 0.0f)) {
            op = REQUEST_OFF
        }
        synchronized(hwLock) {
            synchronized(lock) {
                if (socket !== s) return
            }
            if (op == REQUEST_RELEASE) {
                turnOffIfOwnedLocked()
                publishStatus()
                return
            }
            val manager = cm
            val id = cameraId
            if (manager == null || id == null) {
                publishStatus()
                return
            }
            var expectOffCb = false
            try {
                if (op == REQUEST_ON) {
                    var target = TorchLinkState.levelToStrength(level, maxStrength)
                    if (Build.VERSION.SDK_INT >= 33 && maxStrength > 1) {
                        turnOnWithStrengthApi33(target)
                    } else {
                        manager.setTorchMode(id, true)
                        target = 1
                    }
                    val epoch = synchronized(lock) { state.onLocalOnSucceeded(target) }
                    postOwnershipBarrier(epoch)
                } else {
                    synchronized(lock) {
                        expectOffCb = state.beginLocalOff(callbackHandler != null)
                    }
                    manager.setTorchMode(id, false)
                    synchronized(lock) { state.finishLocalOff() }
                }
            } catch (e: CameraAccessException) {
                Log.w(TAG, "cannot set torch mode ($op)", e)
                synchronized(lock) { state.failLocalOp(true, expectOffCb) }
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "cannot set torch mode ($op)", e)
                synchronized(lock) { state.failLocalOp(false, expectOffCb) }
            } catch (e: SecurityException) {
                Log.w(TAG, "cannot set torch mode ($op)", e)
                synchronized(lock) { state.failLocalOp(false, expectOffCb) }
            }
        }
        publishStatus()
    }

    private fun turnOffIfOwned() {
        synchronized(hwLock) { turnOffIfOwnedLocked() }
    }

    private fun turnOffIfOwnedLocked() {
        val manager = cm
        val id = cameraId
        val releaseAction = synchronized(lock) {
            state.beginReleaseIfOwned(callbackHandler != null, manager != null && id != null)
        }
        if (releaseAction == TorchLinkState.RELEASE_NOOP || manager == null || id == null) return
        try {
            manager.setTorchMode(id, false)
            synchronized(lock) { state.finishReleaseOff() }
        } catch (e: Exception) {
            synchronized(lock) {
                state.failReleaseOff(releaseAction == TorchLinkState.RELEASE_OFF_EXPECT_CB)
            }
            Log.w(TAG, "cannot turn torch off", e)
        }
    }

    private fun run() {
        while (true) {
            var status: ByteArray? = null
            var s: LocalSocket? = null
            var interrupted = false
            synchronized(lock) {
                while (!fresh) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        interrupted = true
                        break
                    }
                }
                if (!interrupted) {
                    status = lastStatus
                    fresh = false
                    s = socket
                }
            }
            if (interrupted) {
                turnOffIfOwned()
                return
            }
            val payload = status ?: continue
            try {
                if (s == null) s = connect()
                val out = s!!.outputStream
                out.write(payload)
                out.flush()
            } catch (_: IOException) {
                lost(s)
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    turnOffIfOwned()
                    return
                }
            }
        }
    }

    private fun connect(): LocalSocket {
        val ctx = app ?: throw IOException("not initialized")
        val s = LocalSocket()
        try {
            s.connect(LocalSocketAddress(socketPath(ctx).path, LocalSocketAddress.Namespace.FILESYSTEM))
            if (s.peerCredentials.uid != android.os.Process.myUid()) {
                throw IOException("unexpected torch socket peer")
            }
        } catch (e: IOException) {
            try { s.close() } catch (_: IOException) {}
            throw e
        }
        synchronized(lock) { socket = s }
        Thread({ readLoop(s) }, "torch-link-rx").start()
        return s
    }

    private fun readLoop(s: LocalSocket) {
        val pkt = ByteArray(12)
        try {
            val input = s.inputStream
            while (true) {
                var have = 0
                while (have < pkt.size) {
                    val n = input.read(pkt, have, pkt.size - have)
                    if (n < 0) return
                    have += n
                }
                val b = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
                val magic = b.int
                if (magic != REQUEST_MAGIC) return
                val op = b.int
                val level = b.float
                if (op != REQUEST_OFF && op != REQUEST_ON && op != REQUEST_RELEASE) return
                applyRequest(s, op, level)
            }
        } catch (_: IOException) {
        } finally {
            lost(s)
        }
    }

    private fun lost(s: LocalSocket?) {
        var dropped: Boolean
        synchronized(hwLock) {
            synchronized(lock) {
                if (socket !== s) return
                socket = null
                fresh = true
                dropped = s != null
                lock.notifyAll()
            }
            if (dropped) turnOffIfOwnedLocked()
        }
        if (s != null) {
            try { s.close() } catch (_: IOException) {}
        }
    }
}
