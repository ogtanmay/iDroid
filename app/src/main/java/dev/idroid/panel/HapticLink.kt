// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.InterruptedIOException

/**
 * Receives guest actuator waveforms on haptic.sock and triggers HapticDetector -> Haptics.
 */
class HapticLink private constructor(c: Context) : Closeable {
    private val app: Context = c.applicationContext
    private val haptics: Haptics = Haptics.of(c)
    private val bound: LocalSocket
    private val listener: LocalServerSocket

    @Volatile
    private var closed = false
    private var current: LocalSocket? = null

    init {
        val path = File(c.filesDir, "haptic.sock")
        path.delete()
        bound = LocalSocket(LocalSocket.SOCKET_SEQPACKET)
        try {
            bound.bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
            listener = LocalServerSocket(bound.fileDescriptor)
        } catch (e: IOException) {
            try { bound.close() } catch (_: IOException) {}
            throw e
        }
        Thread(::serve, "haptic-link").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            shutdown(bound.fileDescriptor)
            current?.let { shutdown(it.fileDescriptor) }
        }
    }

    private fun serve() {
        try {
            while (!closed) {
                val accepted = listener.accept()
                try {
                    accepted.use { peer ->
                        synchronized(this) {
                            if (closed) return@use
                            current = peer
                        }
                        if (peer.peerCredentials.uid == android.os.Process.myUid()) {
                            play(peer.fileDescriptor)
                        }
                    }
                } catch (e: ErrnoException) {
                    Log.w(TAG, "haptic link", e)
                } catch (e: IOException) {
                    Log.w(TAG, "haptic link", e)
                } finally {
                    synchronized(this) { current = null }
                }
            }
        } catch (e: IOException) {
            if (!closed) Log.w(TAG, "haptic link closed", e)
        } finally {
            try { listener.close() } catch (_: IOException) {}
            try { bound.close() } catch (_: IOException) {}
        }
    }

    @Throws(ErrnoException::class)
    private fun play(fd: FileDescriptor) {
        var detector: HapticDetector? = null
        val deadline = System.currentTimeMillis() + 30_000L
        val record = ByteArray(1 shl 14)
        val poll = StructPollfd().apply {
            this.fd = fd
            this.events = OsConstants.POLLIN.toShort()
        }
        try {
            while (!closed) {
                if (detector == null) {
                    if (HomeReady.isSince(app, STARTED_MS.toLong())) {
                        detector = HapticDetector(RATE, haptics)
                    } else if (System.currentTimeMillis() > deadline) {
                        return
                    }
                }
                val timeout = if (detector != null) (if (detector.active()) STOPPED_MS else -1) else 200
                if (Os.poll(arrayOf(poll), timeout) == 0) {
                    detector?.end()
                    continue
                }
                val n = Os.read(fd, record, 0, record.size)
                if (n <= 0) return
                if (detector == null && HomeReady.isSince(app, STARTED_MS.toLong())) {
                    detector = HapticDetector(RATE, haptics)
                }
                detector?.feed(record, n)
            }
        } catch (_: InterruptedIOException) {
        } finally {
            detector?.end()
        }
    }

    companion object {
        private const val TAG = "iDroidHaptic"
        private const val RATE = 48000
        private const val STOPPED_MS = 100
        private const val STARTED_MS = 3000

        fun open(c: Context): HapticLink? {
            return try {
                HapticLink(c)
            } catch (e: IOException) {
                Log.w(TAG, "cannot serve haptics", e)
                null
            }
        }

        private fun shutdown(fd: FileDescriptor) {
            try {
                Os.shutdown(fd, OsConstants.SHUT_RDWR)
            } catch (_: ErrnoException) {
            }
        }
    }
}
