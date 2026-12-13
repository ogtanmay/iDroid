// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import java.nio.ByteBuffer

/**
 * Packs Camera2 YUV_420_888 into the guest's NV12 frame using a bounded per-reader scratch buffer.
 */
class CameraYuv(
    private val width: Int,
    private val height: Int,
    private val rotation: Int
) {
    private val scratch = ByteArray(width * if (rotation == 90 || rotation == 270) ROWS else 2)

    fun copy(
        dst: ByteArray,
        start: Int,
        y: ByteBuffer,
        yRow: Int,
        yPixel: Int,
        u: ByteBuffer,
        uRow: Int,
        uPixel: Int,
        v: ByteBuffer,
        vRow: Int,
        vPixel: Int
    ) {
        val uv = start + width * height
        plane(y, yRow, yPixel, dst, start, width, height, 1)
        if ((rotation == 0 || rotation == 180) && uPixel == vPixel && (uPixel == 1 || uPixel == 2)) {
            chroma(u, uRow, v, vRow, uPixel, dst, uv)
        } else {
            plane(u, uRow, uPixel, dst, uv, width / 2, height / 2, 2)
            plane(v, vRow, vPixel, dst, uv + 1, width / 2, height / 2, 2)
        }
    }

    private fun chroma(
        u: ByteBuffer,
        uRow: Int,
        v: ByteBuffer,
        vRow: Int,
        pixel: Int,
        dst: ByteArray,
        startAt: Int
    ) {
        val count = (width / 2 - 1) * pixel + 1
        val pu = u.position()
        val pv = v.position()
        var at = startAt
        if (rotation == 180) at += width * (height / 2 - 1)
        for (row in 0 until height / 2) {
            u.position(pu + row * uRow)
            v.position(pv + row * vRow)
            u.get(scratch, 0, count)
            v.get(scratch, width, count)
            when {
                rotation == 180 -> {
                    var x = 0
                    var i = count - 1
                    while (x < width) {
                        dst[at + x] = scratch[i]
                        dst[at + x + 1] = scratch[width + i]
                        x += 2
                        i -= pixel
                    }
                }
                pixel == 2 -> {
                    var x = 0
                    while (x < width) {
                        dst[at + x] = scratch[x]
                        dst[at + x + 1] = scratch[width + x]
                        x += 2
                    }
                }
                else -> {
                    for (x in 0 until width / 2) {
                        dst[at + 2 * x] = scratch[x]
                        dst[at + 2 * x + 1] = scratch[width + x]
                    }
                }
            }
            at += if (rotation == 180) -width else width
        }
    }

    private fun plane(
        src: ByteBuffer,
        row: Int,
        pixel: Int,
        dst: ByteArray,
        startAt: Int,
        w: Int,
        h: Int,
        step: Int
    ) {
        val first = src.position()
        val count = (w - 1) * pixel + 1
        var at = startAt
        var dx = step
        var dy = w * step
        when (rotation) {
            90 -> {
                at += (h - 1) * step
                dx = h * step
                dy = -step
            }
            180 -> {
                at += (w * h - 1) * step
                dx = -step
                dy = -w * step
            }
            270 -> {
                at += (w - 1) * h * step
                dx = -h * step
                dy = step
            }
        }
        if (rotation == 0 && step == 1 && pixel == 1) {
            if (row == w) {
                src.get(dst, at, w * h)
                return
            }
            for (y in 0 until h) {
                src.position(first + row * y)
                src.get(dst, at + w * y, w)
            }
            return
        }
        if (rotation == 180 && step == 1 && pixel == 1) {
            for (y in 0 until h) {
                src.position(first + row * y)
                src.get(scratch, 0, w)
                for (x in 0 until w) dst[at - x] = scratch[x]
                at -= w
            }
            return
        }
        val rows = if (rotation == 90 || rotation == 270) ROWS else 1
        if (count > width) {
            for (y in 0 until h) {
                val base = first + y * row
                for (x in 0 until w) dst[at + dx * x] = src.get(base + x * pixel)
                at += dy
            }
            return
        }
        var top = 0
        while (top < h) {
            val n = minOf(h - top, rows)
            if (row == width && count == width) {
                src.position(first + top * row)
                src.get(scratch, 0, n * width)
            } else {
                for (y in 0 until n) {
                    src.position(first + (top + y) * row)
                    src.get(scratch, y * width, count)
                }
            }
            for (x in 0 until w) {
                var outIdx = at + dx * x
                var inIdx = x * pixel
                for (y in 0 until n) {
                    dst[outIdx] = scratch[inIdx]
                    outIdx += dy
                    inIdx += width
                }
            }
            at += dy * n
            top += rows
        }
    }

    companion object {
        private const val ROWS = 16
    }
}
