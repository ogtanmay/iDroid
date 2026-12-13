// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Application
import android.content.ComponentCallbacks2
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Application entry point for iDroid Air.
 * Monitors Android memory pressure callbacks (onTrimMemory / onLowMemory) so low-RAM
 * 2 GB devices reclaim non-essential UI and buffer allocations immediately.
 */
class IDroidAirApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        AirProfile.ensureInitialized(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            AirMemoryEvents.notifyTrimRequested(level)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        AirMemoryEvents.notifyTrimRequested(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }
}

object AirMemoryEvents {
    private val _trimCount = MutableStateFlow(0)
    val trimCount: StateFlow<Int> = _trimCount.asStateFlow()

    @Volatile
    var lastTrimLevel: Int = 0
        private set

    fun notifyTrimRequested(level: Int) {
        lastTrimLevel = level
        _trimCount.value += 1
        PanelLink.requestMemoryTrim()
    }
}
