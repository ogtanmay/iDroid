// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import kotlin.math.roundToLong

/** Tracks timing milestones and frame rate samples for one local guest boot. */
class BootStats(val start: Long, baseline: Long) {
    companion object {
        fun requestsGpu(command: List<String>): Boolean {
            var i = 1
            while (i + 1 < command.size && command[i].startsWith("-")) {
                if (command[i] == "--gpu" && command[i + 1].isNotEmpty()) return true
                i += 2
            }
            return false
        }
    }

    var launched: Long = -1L
    var connected: Long = -1L
    var ready: Long = -1L
    var first: Long = -1L
    var last: Long = -1L
    var sampled: Long = -1L
    var fps: Long = -1L
    var failed: Boolean = false
    var gpu: Boolean = false
    var child: Process? = null

    private var frames: Long = baseline
    private var since: Long = start

    @Synchronized
    fun ended(): Boolean = failed || (child?.let { !it.isAlive } ?: false)

    @Synchronized
    fun sample(now: Long, count: Long) {
        if (now <= since) return
        if (count > frames) {
            if (first < 0) first = now
            last = now
        }
        if (now - since >= 500 && count >= frames) {
            fps = ((count - frames) * 1000.0 / (now - since)).roundToLong()
            sampled = now
        }
        frames = count
        since = now
    }

    @Synchronized
    fun resume(now: Long, count: Long) {
        since = now
        frames = count
    }

    @Synchronized
    fun connection(now: Long) {
        if (connected < 0) connected = now
    }

    @Synchronized
    fun home(now: Long) {
        if (ready < 0) ready = now
    }
}
