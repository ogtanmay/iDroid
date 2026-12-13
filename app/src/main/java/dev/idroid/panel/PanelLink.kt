// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import java.io.DataInputStream
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue

/**
 * Client end of ikernel's panel link: frames, panel power state, touch/pointer/HID input,
 * motion sensor reports, and Air low-memory trim hooks.
 */
class PanelLink(
    private val listener: Listener,
    private val context: Context
) {
    interface Listener {
        fun onFrame(width: Int, height: Int, pixels: ByteBuffer)
        fun onPower(on: Boolean)
        fun onRefreshRate(hz: Int)
        fun onConnection(source: PanelLink, connected: Boolean)
    }

    private var sensors: MotionSensors? = null
    private val outgoing = LinkedBlockingQueue<ByteArray>()

    @Volatile
    private var running = true
    private var started = false
    private var port = PORT

    @Volatile
    private var socket: Socket? = null
    private var touchTime = 0L

    @Volatile
    private var ringerState = true

    @Volatile
    private var ringerSet = false
    private var reader: Thread? = null
    private var writer: Thread? = null

    init {
        activeRef = WeakReference(this)
    }

    @Synchronized
    fun start(port: Int) {
        if (!running || started || port <= 0) return
        this.port = port
        started = true
        sensors = MotionSensors(context, this)
        reader = Thread(::readLoop, "panel-link-in").apply { start() }
        writer = Thread(::writeLoop, "panel-link-out").apply { start() }
    }

    fun stop() {
        var s: Socket?
        var r: Thread?
        var w: Thread?
        var ms: MotionSensors?
        synchronized(this) {
            running = false
            s = socket
            r = reader
            w = writer
            ms = sensors
        }
        s?.let {
            try { it.close() } catch (_: IOException) {}
        }
        r?.interrupt()
        w?.interrupt()
        ms?.quit()
        if (activeRef.get() === this) {
            activeRef.clear()
        }
    }

    @Synchronized
    fun touch(nanos: Long, finger: Int, phase: Int, x: Float, y: Float) {
        if (nanos != touchTime) {
            touchTime = nanos
            send(packet(TIME).putLong(nanos).putLong(0))
        }
        send(packet(TOUCH).putInt(finger).putInt(phase).putFloat(x).putFloat(y))
    }

    @Synchronized
    fun pointer(nanos: Long, buttons: Int, flags: Int, x: Float, y: Float) {
        time(nanos)
        send(packet(POINTER).putInt(buttons).putInt(flags).putFloat(x).putFloat(y))
    }

    @Synchronized
    fun sensor(nanos: Long, sensor: Int, x: Float, y: Float, z: Float) {
        if (sensor != MotionSensors.ORIENTATION && outgoing.size > 8) return
        time(nanos)
        send(packet(SENSOR).putInt(sensor).putFloat(x).putFloat(y).putFloat(z))
    }

    @Synchronized
    fun deviceMotion(nanos: Long, m: FloatArray) {
        if (outgoing.size > 8) return
        time(nanos)
        val b = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN).putInt(DEVICE_MOTION)
        for (v in m) b.putFloat(v)
        send(b.putInt(0))
    }

    private fun time(nanos: Long) {
        if (nanos != touchTime) {
            touchTime = nanos
            send(packet(TIME).putLong(nanos).putLong(0))
        }
    }

    fun key(usage: Int, down: Boolean) {
        hidKey(PAGE_CONSUMER, usage, down)
    }

    fun hidKey(page: Int, usage: Int, down: Boolean) {
        send(packet(KEY).putInt(page).putInt(usage).putInt(if (down) 1 else 0).putInt(0))
    }

    fun ringer(ring: Boolean) {
        if (ringerSet && ringerState == ring) return
        ringerState = ring
        ringerSet = true
        sendRinger()
    }

    private fun sendRinger() {
        send(packet(KEY).putInt(0x0B).putInt(0x2E).putInt(if (ringerState) 1 else 0).putInt(0))
    }

    fun wheel(turn: Float) {
        wheel(turn, 0f)
    }

    fun wheel(dy: Float, dx: Float) {
        send(packet(WHEEL).putFloat(dy).putFloat(dx).putInt(0).putInt(0))
    }

    private fun packet(magic: Int): ByteBuffer =
        ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).putInt(magic)

    private fun send(packet: ByteBuffer) {
        if (socket != null) outgoing.offer(packet.array())
    }

    fun trimQueuedPackets() {
        val iterator = outgoing.iterator()
        while (iterator.hasNext()) {
            val pkt = iterator.next()
            if (pkt.size >= 8) {
                val b = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
                val magic = b.getInt(0)
                if (magic == DEVICE_MOTION || (magic == SENSOR && b.getInt(4) != MotionSensors.ORIENTATION)) {
                    iterator.remove()
                }
            }
        }
    }

    private fun readLoop() {
        var pixels: ByteBuffer? = null
        val header = ByteArray(16)
        while (running) {
            var notified = false
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 1000)
                    s.tcpNoDelay = true
                    synchronized(this) {
                        if (!running) return
                        outgoing.clear()
                        touchTime = 0
                        socket = s
                    }
                    if (DisplayLink.LOADED) {
                        send(packet(NO_PICTURES).putInt(1).putInt(0).putInt(0).putInt(0))
                    }
                    sendRinger()
                    listener.onConnection(this, true)
                    notified = true
                    val input = DataInputStream(s.getInputStream())
                    while (running) {
                        input.readFully(header)
                        val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                        val magic = h.int
                        val a = h.int
                        val b = h.int
                        when {
                            magic == POWER -> {
                                if (b > 0) listener.onRefreshRate(b)
                                listener.onPower(a != 0)
                            }
                            magic == SENSOR_RATE -> sensors?.rate(a, b)
                            magic == FRAME && a in 1..8192 && b in 1..8192 -> {
                                val size = a * b * 4
                                if (pixels == null || pixels.capacity() != size) {
                                    pixels = ByteBuffer.allocate(size)
                                }
                                val buf = pixels!!
                                input.readFully(buf.array(), 0, size)
                                buf.rewind()
                                listener.onFrame(a, b, buf)
                            }
                            else -> throw IOException("unexpected message ${Integer.toHexString(magic)}")
                        }
                    }
                }
            } catch (_: IOException) {
            } finally {
                sensors?.off()
                synchronized(this) { socket = null }
                if (notified) listener.onConnection(this, false)
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun writeLoop() {
        while (running) {
            try {
                val pkt = outgoing.take()
                val s = socket ?: continue
                val out = s.getOutputStream()
                out.write(pkt)
                out.flush()
            } catch (_: InterruptedException) {
                return
            } catch (_: IOException) {
            }
        }
    }

    companion object {
        const val PORT = 27042
        private const val FRAME = 0x42464449 // 'IDFB'
        const val POWER = 0x57504449 // 'IDPW'
        private const val TOUCH = 0x43544449 // 'IDTC'
        private const val POINTER = 0x54504449 // 'IDPT'
        private const val KEY = 0x594B4449 // 'IDKY'
        private const val WHEEL = 0x52434449 // 'IDCR'
        private const val TIME = 0x4D544449 // 'IDTM'
        private const val NO_PICTURES = 0x504E4449 // 'IDNP'
        private const val SENSOR_RATE = 0x52534449 // 'IDSR'
        private const val SENSOR = 0x4E534449 // 'IDSN'
        private const val DEVICE_MOTION = 0x4D444449 // 'IDDM'

        const val DOWN = 0
        const val MOVE = 1
        const val UP = 2
        const val CANCEL = 3
        const val POINTER_ABSOLUTE = 1

        const val PAGE_KEYBOARD = 0x07
        const val PAGE_CONSUMER = 0x0C
        const val USAGE_POWER = 0x30
        const val USAGE_VOLUME_UP = 0xE9
        const val USAGE_VOLUME_DOWN = 0xEA
        const val USAGE_HOME = 0x40
        const val USAGE_PLAY = 0xB0
        const val USAGE_PAUSE = 0xB1
        const val USAGE_NEXT = 0xB5
        const val USAGE_PREVIOUS = 0xB6
        const val USAGE_PLAY_PAUSE = 0xCD
        const val USAGE_MUTE = 0xE2

        @Volatile
        private var activeRef: WeakReference<PanelLink> = WeakReference(null)

        @Volatile
        var trimSurfaceListener: (() -> Unit)? = null

        @JvmStatic
        fun requestMemoryTrim() {
            activeRef.get()?.trimQueuedPackets()
            trimSurfaceListener?.invoke()
        }
    }
}
