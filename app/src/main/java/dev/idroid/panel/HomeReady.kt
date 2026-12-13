// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.os.FileObserver
import java.io.File

/**
 * Watches /private/var/idroid/home-ready written by guest installer daemon once SpringBoard is ready.
 */
class HomeReady(c: Context, private val onHomeReady: (Boolean) -> Unit) {
    companion object {
        private const val NAME = "home-ready"

        private fun dir(c: Context): File = File(Kernel.home(c), "root/private/var/idroid")

        fun forget(c: Context) {
            File(dir(c), NAME).delete()
        }

        fun isSince(c: Context, ms: Long): Boolean {
            val at = File(dir(c), NAME).lastModified()
            val age = System.currentTimeMillis() - at
            return at != 0L && (age >= ms || age < 0L)
        }
    }

    private val dir = dir(c)
    private var observer: FileObserver? = null

    @Suppress("DEPRECATION")
    @Synchronized
    fun start() {
        stop()
        dir.mkdirs()
        observer = object : FileObserver(dir.path, MOVED_TO or CLOSE_WRITE or CREATE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == NAME) check()
            }
        }.also { it.startWatching() }
        check()
    }

    @Synchronized
    fun stop() {
        observer?.stopWatching()
        observer = null
    }

    private fun check() {
        onHomeReady(File(dir, NAME).exists())
    }
}
