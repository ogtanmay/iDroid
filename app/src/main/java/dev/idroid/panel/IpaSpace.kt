// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import java.io.File
import java.io.IOException
import java.util.function.LongSupplier
import java.util.zip.ZipFile

/** Checks available filesystem space while streaming IPA Payload/ contents. */
class IpaSpace(private val available: LongSupplier) {
    companion object {
        const val RESERVE: Long = 8L shl 20
        private const val INTERVAL: Long = 1L shl 20

        fun payloadBytes(file: File): Long {
            return try {
                ZipFile(file).use { archive ->
                    var bytes = 0L
                    val it = archive.entries()
                    while (it.hasMoreElements()) {
                        val e = it.nextElement()
                        if (e.isDirectory || !e.name.startsWith("Payload/")) continue
                        val size = e.size
                        if (size < 0) return 0L
                        if (size > Long.MAX_VALUE - bytes) return Long.MAX_VALUE
                        bytes += size
                    }
                    bytes
                }
            } catch (_: IOException) {
                0L
            } catch (_: RuntimeException) {
                0L
            }
        }
    }

    class Full(bytes: Long, val free: Long, knownPayload: Boolean) :
        IOException("Insufficient storage to unpack IPA") {
        val needed: Long = if (knownPayload) {
            if (bytes > Long.MAX_VALUE - RESERVE) Long.MAX_VALUE else bytes + RESERVE
        } else {
            -1L
        }
    }

    private var remaining: Long = 0L
    private var entries: Int = 0

    @Throws(Full::class)
    fun check(bytes: Long) {
        refresh(bytes, bytes > 0)
    }

    @Throws(Full::class)
    private fun refresh(bytes: Long, knownPayload: Boolean) {
        val free = available.asLong
        if (free < RESERVE || bytes > free - RESERVE) throw Full(bytes, free, knownPayload)
        remaining = minOf(INTERVAL, free - RESERVE)
        entries = 0
    }

    @Throws(Full::class)
    fun entry() {
        if (++entries >= 128) check(0)
    }

    @Throws(Full::class)
    fun beforeWrite(count: Int) {
        if (remaining < count) refresh(count.toLong(), false)
        remaining -= count
    }
}
