// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import java.util.zip.ZipException

/**
 * Resumable HTTP byte-range downloader for Apple IPSW firmware members.
 * Uses AirProfile's configurable stream count and compact worker buffers to protect 2 GB RAM devices.
 */
class FirmwareDownload(c: Context) {
    enum class Phase { IDLE, CONNECTING, DOWNLOADING, WAITING, VERIFYING, PAUSED, DONE, FAILED }

    class Status {
        @Volatile var phase: Phase = Phase.IDLE
        @Volatile var done: Long = 0L
        @Volatile var speed: Double = 0.0
        @Volatile var retryIn: Int = 0
        @Volatile var error: String? = null
        @Volatile var noSpace: Boolean = false
    }

    private class Member {
        var name: String = ""
        var method: Int = 0
        var crc: Long = 0
        var size: Long = 0
        var compressedSize: Long = 0
        var header: Long = 0
        var data: Long = 0
    }

    private class Stopped : IOException()
    private class Failed(why: String, val noSpace: Boolean) : IOException(why)

    private val context: Context = c.applicationContext
    private val device: Device = Device.current(context)

    @Volatile
    private var stopped = false
    private val connections: MutableSet<HttpURLConnection> = Collections.synchronizedSet(HashSet())
    private var etag: String? = null

    fun stop() {
        stopped = true
        disconnectAll()
    }

    private fun disconnectAll() {
        val open = synchronized(connections) { connections.toTypedArray() }
        for (c in open) c.disconnect()
    }

    fun run() {
        status.error = null
        status.noSpace = false
        status.speed = 0.0
        status.done = have(context)
        var wait = 2
        while (true) {
            status.phase = Phase.CONNECTING
            status.done = have(context)
            try {
                dir(context).mkdirs()
                val plan = plan()
                for (m in plan) {
                    if (file(context, m.name).exists()) continue
                    fetch(m)
                    wait = 2
                }
                status.phase = Phase.DONE
                return
            } catch (_: Stopped) {
                status.phase = Phase.PAUSED
                return
            } catch (e: Failed) {
                Log.e(TAG, "firmware download failed", e)
                status.error = e.message
                status.noSpace = e.noSpace
                status.phase = Phase.FAILED
                return
            } catch (e: IOException) {
                if (stopped) {
                    status.phase = Phase.PAUSED
                    return
                }
                if (isNoSpace(e)) {
                    status.error = e.message
                    status.noSpace = true
                    status.phase = Phase.FAILED
                    return
                }
                Log.w(TAG, "firmware download: $e; again in $wait s")
                status.speed = 0.0
                status.phase = Phase.WAITING
                var s = wait
                while (s > 0 && !stopped) {
                    status.retryIn = s
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                        stop()
                    }
                    s--
                }
                if (stopped) {
                    status.phase = Phase.PAUSED
                    return
                }
                wait = minOf(wait * 2, 30)
            }
        }
    }

    @Throws(IOException::class)
    private fun plan(): List<Member> {
        etag = null
        val tail = get(-1, 65536)
        val b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        var eocd = -1
        for (i in tail.size - 22 downTo 0) {
            if (b.getInt(i) == 0x06054b50) {
                eocd = i
                break
            }
        }
        if (eocd < 0) throw Failed("not a zip archive", false)
        var cdSize = b.getInt(eocd + 12).toLong() and 0xffffffffL
        var cdOffset = b.getInt(eocd + 16).toLong() and 0xffffffffL
        if (cdOffset == 0xffffffffL || cdSize == 0xffffffffL) {
            val loc = eocd - 20
            if (loc < 0 || b.getInt(loc) != 0x07064b50) throw Failed("no ZIP64 end record", false)
            val z = b.getLong(loc + 8)
            val rec = get(z, 56)
            val r = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN)
            if (r.getInt(0) != 0x06064b50) throw Failed("bad ZIP64 end record", false)
            cdSize = r.getLong(40)
            cdOffset = r.getLong(48)
        }
        if (cdSize > (16 shl 20)) throw Failed("central directory of $cdSize bytes", false)
        val cd = ByteBuffer.wrap(get(cdOffset, cdSize.toInt())).order(ByteOrder.LITTLE_ENDIAN)
        val plan = mutableListOf<Member>()
        var p = 0
        while (p + 46 <= cd.limit() && cd.getInt(p) == 0x02014b50) {
            val m = Member()
            m.method = cd.getShort(p + 10).toInt() and 0xffff
            m.crc = cd.getInt(p + 16).toLong() and 0xffffffffL
            m.compressedSize = cd.getInt(p + 20).toLong() and 0xffffffffL
            m.size = cd.getInt(p + 24).toLong() and 0xffffffffL
            val nameLen = cd.getShort(p + 28).toInt() and 0xffff
            val extraLen = cd.getShort(p + 30).toInt() and 0xffff
            val commentLen = cd.getShort(p + 32).toInt() and 0xffff
            m.header = cd.getInt(p + 42).toLong() and 0xffffffffL
            m.name = String(cd.array(), p + 46, nameLen, StandardCharsets.UTF_8)
            var e = p + 46 + nameLen
            while (e + 4 <= p + 46 + nameLen + extraLen) {
                val id = cd.getShort(e).toInt() and 0xffff
                val len = cd.getShort(e + 2).toInt() and 0xffff
                if (id == 1) {
                    var f = e + 4
                    if (m.size == 0xffffffffL) { m.size = cd.getLong(f); f += 8 }
                    if (m.compressedSize == 0xffffffffL) { m.compressedSize = cd.getLong(f); f += 8 }
                    if (m.header == 0xffffffffL) m.header = cd.getLong(f)
                }
                e += 4 + len
            }
            for (i in device.members.indices) {
                if (device.members[i] == m.name) {
                    if (m.compressedSize != device.sizes[i] || (m.method != 0 && m.method != 8)) {
                        throw Failed("${m.name} is not as expected", false)
                    }
                    plan += m
                }
            }
            p += 46 + nameLen + extraLen + commentLen
        }
        if (plan.size != device.members.size) throw Failed("the archive lacks members iDroid needs", false)
        plan.sortBy { it.compressedSize }
        for (m in plan) {
            val h = ByteBuffer.wrap(get(m.header, 30)).order(ByteOrder.LITTLE_ENDIAN)
            if (h.getInt(0) != 0x04034b50) throw Failed("bad local header of ${m.name}", false)
            m.data = m.header + 30 + (h.getShort(26).toInt() and 0xffff) + (h.getShort(28).toInt() and 0xffff)
        }
        return plan
    }

    @Throws(IOException::class)
    private fun fetch(m: Member) {
        val part = part(context, m.name)
        val whole = file(context, m.name)
        val list = chunks(context, m.name)
        val size = m.compressedSize
        val got = chunksGot(context, m.name, size)
        val have = bytes(got)
        if (have == 0L) {
            part.delete()
            list.delete()
        }
        val free = Setup.freeStorage(context)
        if (!File(Kernel.home(context), "setup-ignore-space").exists() && free < size - have + (256L shl 20)) {
            throw Failed("not enough free storage", true)
        }
        if (have < size) {
            val todo = mutableListOf<Int>()
            for (i in got.indices) if (got[i] < chunkSize(size, i)) todo += i
            status.phase = Phase.DOWNLOADING
            if (!list.exists()) {
                val b = StringBuilder()
                for (i in got.indices) {
                    if (got[i] == chunkSize(size, i)) b.append(i).append('\n')
                    else if (got[i] > 0) b.append(i).append('+').append(got[i]).append('\n')
                }
                val next = File(list.path + ".new")
                FileOutputStream(next).use { o ->
                    o.write(b.toString().toByteArray(StandardCharsets.US_ASCII))
                    o.fd.sync()
                }
                if (!next.renameTo(list)) throw IOException("cannot rename $next")
            }
            RandomAccessFile(part, "rw").use { file ->
                FileOutputStream(list, true).use { log ->
                    if (file.length() != size) file.setLength(size)
                    download(m, file.channel, log, todo, got)
                }
            }
        }
        status.phase = Phase.VERIFYING
        if (m.method == 8) {
            val inflated = File(part.path + ".inflated")
            try {
                if (inflateToFile(part, inflated, m.size) != m.crc) {
                    inflated.delete()
                    part.delete()
                    list.delete()
                    throw Failed("${m.name}: wrong checksum", false)
                }
            } catch (e: IOException) {
                inflated.delete()
                throw e
            }
            if (!inflated.renameTo(whole)) {
                inflated.delete()
                throw Failed("cannot rename $inflated", false)
            }
            part.delete()
            list.delete()
            Log.i(TAG, "firmware: ${m.name} downloaded")
            return
        } else if (crc(part) != m.crc) {
            addDone(-part.length())
            part.delete()
            list.delete()
            throw IOException("${m.name}: wrong checksum, downloading it again")
        }
        if (!part.renameTo(whole)) throw Failed("cannot rename $part", false)
        list.delete()
        Log.i(TAG, "firmware: ${m.name} downloaded")
    }

    @Throws(IOException::class)
    private fun download(
        m: Member,
        out: FileChannel,
        log: FileOutputStream,
        todo: List<Int>,
        got: LongArray
    ) {
        val air = AirProfile.current(context)
        val maxConnections = air.downloadConnections.coerceIn(1, 6)
        val workerBufSize = if (air.activeTier == RamTier.ULTRA_LOW_2GB) 512 * 1024 else 1024 * 1024
        val next = AtomicInteger()
        val failure = AtomicReference<IOException>()
        val n = minOf(maxConnections, todo.size)
        val workers = Array(n) { w ->
            Thread({
                val buf = ByteArray(workerBufSize)
                try {
                    while (true) {
                        val k = next.getAndIncrement()
                        if (k >= todo.size) break
                        if (stopped) throw Stopped()
                        if (failure.get() != null) return@Thread
                        val i = todo[k]
                        var attempt = 1
                        while (true) {
                            try {
                                fetchChunk(m, i, got, out, log, buf, failure)
                                break
                            } catch (e: Stopped) {
                                throw e
                            } catch (e: Failed) {
                                throw e
                            } catch (e: IOException) {
                                if (attempt == 3 || failure.get() != null) throw e
                                Log.w(TAG, "firmware chunk $i of ${m.name}: $e; again")
                                val until = System.nanoTime() + attempt * 1_000_000_000L
                                while (System.nanoTime() < until) {
                                    if (stopped) throw Stopped()
                                    if (failure.get() != null) return@Thread
                                    try {
                                        Thread.sleep(50)
                                    } catch (_: InterruptedException) {
                                        throw Stopped()
                                    }
                                }
                            }
                            attempt++
                        }
                    }
                } catch (e: IOException) {
                    if (failure.compareAndSet(null, e)) disconnectAll()
                } catch (e: RuntimeException) {
                    if (failure.compareAndSet(null, IOException(e))) disconnectAll()
                }
            }, "iDroid-firmware-$w").apply { start() }
        }
        var sampleAt = System.nanoTime()
        var sampleDone = status.done
        for (t in workers) {
            while (t.isAlive) {
                try {
                    t.join(1000)
                } catch (_: InterruptedException) {
                    stop()
                }
                val now = System.nanoTime()
                if (now - sampleAt >= 1_000_000_000L) {
                    val rate = (status.done - sampleDone) * 1e9 / (now - sampleAt)
                    status.speed = if (status.speed == 0.0) rate else 0.8 * status.speed + 0.2 * rate
                    sampleAt = now
                    sampleDone = status.done
                }
            }
        }
        if (stopped) throw Stopped()
        failure.get()?.let { throw it }
    }

    @Throws(IOException::class)
    private fun fetchChunk(
        m: Member,
        i: Int,
        got: LongArray,
        out: FileChannel,
        log: FileOutputStream,
        buf: ByteArray,
        failure: AtomicReference<IOException>
    ) {
        val start = got[i]
        val from = i * CHUNK
        val to = minOf(m.compressedSize, from + CHUNK)
        var at = from + start
        if (at >= to) return
        if (stopped) throw Stopped()
        if (failure.get() != null) return
        var ended: Exception? = null
        try {
            val c = open(m.data + at, m.data + to - 1)
            try {
                c.inputStream.use { input ->
                    while (at < to) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), to - at).toInt())
                        if (n <= 0) break
                        if (stopped) throw Stopped()
                        if (failure.get() != null) return
                        val b = ByteBuffer.wrap(buf, 0, n)
                        while (b.hasRemaining()) at += out.write(b, at)
                        addDone(n.toLong())
                    }
                }
            } finally {
                connections.remove(c)
                c.disconnect()
            }
            if (stopped) throw Stopped()
            if (failure.get() == null && at < to) throw IOException("the connection ended early")
        } catch (e: IOException) {
            ended = e
            throw e
        } catch (e: RuntimeException) {
            ended = e
            throw e
        } finally {
            if (at > from + start) {
                try {
                    out.force(false)
                    val line = if (at == to) "$i\n" else "$i+${at - from}\n"
                    synchronized(log) {
                        log.write(line.toByteArray(StandardCharsets.US_ASCII))
                        log.fd.sync()
                    }
                    got[i] = at - from
                } catch (e: IOException) {
                    if (ended == null) throw e
                    ended.addSuppressed(e)
                }
            }
        }
    }

    @Throws(IOException::class)
    private fun crc(f: File): Long {
        val crc = CRC32()
        val bufSize = if (AirProfile.current(context).activeTier == RamTier.ULTRA_LOW_2GB) 2 shl 20 else 4 shl 20
        val buf = ByteArray(bufSize)
        FileInputStream(f).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                if (stopped) throw Stopped()
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }

    @Throws(IOException::class)
    private fun inflateToFile(src: File, dst: File, size: Long): Long {
        if (size > (256L shl 20)) throw Failed("deflated member of $size bytes", false)
        val crc = CRC32()
        val inf = Inflater(true)
        var total = 0L
        val buf = ByteArray(65536)
        try {
            InflaterInputStream(FileInputStream(src), inf, 65536).use { input ->
                FileOutputStream(dst).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (stopped) throw Stopped()
                        total += n
                        if (total > size) throw Failed("deflated member larger than expected", false)
                        crc.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (_: ZipException) {
            throw Failed("bad deflated member", false)
        } finally {
            inf.end()
        }
        if (total != size) throw Failed("short deflated member", false)
        return crc.value
    }

    @Throws(IOException::class)
    private fun get(from: Long, count: Int): ByteArray {
        val c = if (from < 0) open(-count.toLong(), -1) else open(from, from + count - 1)
        return try {
            c.inputStream.use { readAll(it) }
        } finally {
            connections.remove(c)
            c.disconnect()
        }
    }

    @Throws(IOException::class)
    private fun open(from: Long, to: Long): HttpURLConnection {
        if (stopped) throw Stopped()
        val c = URL(device.ipswUrl).openConnection() as HttpURLConnection
        connections.add(c)
        if (stopped) {
            connections.remove(c)
            throw Stopped()
        }
        c.connectTimeout = 20000
        c.readTimeout = 30000
        c.setRequestProperty("Accept-Encoding", "identity")
        c.setRequestProperty("Range", if (from < 0) "bytes=$from" else "bytes=$from-$to")
        etag?.let { c.setRequestProperty("If-Range", it) }
        val code = try {
            c.responseCode
        } catch (e: IOException) {
            connections.remove(c)
            c.disconnect()
            throw e
        }
        if (code != 206) {
            c.disconnect()
            connections.remove(c)
            if (code == 200) throw Failed("the firmware on Apple's server has changed", false)
            if (code == 404 || code == 410) throw Failed("the firmware is no longer on Apple's server ($code)", false)
            throw IOException("HTTP $code")
        }
        val range = c.getHeaderField("Content-Range")
        if (range != null && range.contains("/")) {
            val totalStr = range.substring(range.indexOf('/') + 1).trim()
            if (totalStr != "*" && totalStr.toLong() != device.ipswSize) {
                throw Failed("the firmware on Apple's server is not the expected one", false)
            }
        }
        if (etag == null) etag = c.getHeaderField("ETag")
        return c
    }

    companion object {
        private const val TAG = "iDroid"
        private const val CHUNK = 32L shl 20

        @JvmField
        val status = Status()

        fun total(c: Context): Long = Device.current(c).downloadTotal()

        fun dir(c: Context): File = File(Kernel.home(c), "firmware")

        fun file(c: Context, member: String): File =
            File(dir(c), member.substring(member.lastIndexOf('/') + 1))

        private fun part(c: Context, member: String): File = File(file(c, member).path + ".part")

        private fun chunks(c: Context, member: String): File = File(file(c, member).path + ".part.chunks")

        private fun chunkSize(size: Long, i: Int): Long =
            minOf(size, (i + 1) * CHUNK) - i * CHUNK

        private fun chunksGot(c: Context, member: String, size: Long): LongArray {
            val partFile = part(c, member)
            val list = chunks(c, member)
            val got = LongArray(((size + CHUNK - 1) / CHUNK).toInt())
            if (!partFile.exists()) return got
            if (!list.exists()) {
                val have = partFile.length()
                if (have > size) return got
                for (i in got.indices) got[i] = (minOf(chunkSize(size, i), have - i * CHUNK)).coerceAtLeast(0)
                return got
            }
            val text = try {
                String(readAll(list), StandardCharsets.US_ASCII)
            } catch (e: IOException) {
                Log.w(TAG, "cannot read $list", e)
                return got
            }
            val lastNl = text.lastIndexOf('\n')
            if (lastNl >= 0) {
                for (line in text.substring(0, lastNl + 1).split("\n")) {
                    if (line.isEmpty()) continue
                    try {
                        val plus = line.indexOf('+')
                        val i = (if (plus < 0) line else line.substring(0, plus)).toInt()
                        if (i !in got.indices) continue
                        val n = if (plus < 0) chunkSize(size, i) else line.substring(plus + 1).toLong()
                        if (n in 0..chunkSize(size, i)) got[i] = maxOf(got[i], n)
                    } catch (_: NumberFormatException) {
                    }
                }
            }
            return got
        }

        private fun bytes(got: LongArray): Long = got.sum()

        fun downloaded(c: Context): Boolean =
            Device.current(c).members.all { file(c, it).exists() }

        fun have(c: Context): Long {
            var n = 0L
            for (m in Device.current(c).members) {
                val size = sizeOf(c, m)
                n += if (file(c, m).exists()) size else bytes(chunksGot(c, m, size))
            }
            return n
        }

        fun delete(c: Context) {
            for (m in Device.current(c).members) deleteMember(c, m)
            status.phase = Phase.IDLE
            status.done = 0
        }

        fun deleteMember(c: Context, member: String): Boolean {
            val list = chunks(c, member)
            val partFile = part(c, member)
            var deleted = true
            val targets = arrayOf(
                partFile,
                File(partFile.path + ".inflated"),
                list,
                File(list.path + ".new"),
                file(c, member)
            )
            for (f in targets) {
                if (!f.delete() && f.exists()) {
                    Log.w(TAG, "cannot delete $f")
                    deleted = false
                }
            }
            return deleted
        }

        private fun sizeOf(c: Context, member: String): Long {
            val d = Device.current(c)
            for (i in d.members.indices) {
                if (d.members[i] == member) return d.sizes[i]
            }
            throw IllegalArgumentException(member)
        }

        @Synchronized
        private fun addDone(n: Long) {
            status.done += n
        }

        private fun isNoSpace(e: IOException): Boolean {
            val m = e.message.toString()
            return m.contains("ENOSPC") || m.contains("No space left")
        }

        @Throws(IOException::class)
        private fun readAll(f: File): ByteArray = FileInputStream(f).use { readAll(it) }

        @Throws(IOException::class)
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
    }
}
