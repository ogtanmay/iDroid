// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceView
import kotlin.math.roundToLong

/**
 * Zero-copy native DisplayLink surface bridge (libidroidpanel.so).
 * Gracefully no-ops when the native JNI library is absent in pure-Kotlin builds.
 */
object DisplayLink {
    @Volatile
    private var owner: PanelView? = null

    @JvmField
    val LOADED: Boolean = try {
        System.loadLibrary("idroidpanel")
        true
    } catch (_: Throwable) {
        false
    }

    @Synchronized
    fun surface(view: PanelView, surface: Surface?) {
        surface(view, view, surface)
    }

    @Synchronized
    fun surface(view: PanelView, target: SurfaceView?, surface: Surface?) {
        if (!LOADED || (surface == null && owner !== view)) return
        owner = if (surface == null) null else view
        val parent: SurfaceControl? = if (surface != null && target != null && Build.VERSION.SDK_INT >= 34) {
            target.surfaceControl
        } else {
            null
        }
        setSurface(surface, if (parent != null && parent.isValid) parent else null)
    }

    @Synchronized
    fun panel(view: PanelView, left: Int, top: Int, width: Int, height: Int, on: Boolean) {
        if (view === owner) setPanel(left, top, width, height, on)
    }

    @Synchronized
    fun alpha(view: PanelView, alpha: Float) {
        if (view === owner) setAlpha(alpha)
    }

    fun frames(): Long = if (LOADED) frameCount() else 0L

    fun frameSize(): Long = if (LOADED) frameSizeNative() else 0L

    @JvmStatic
    @Suppress("unused")
    private fun onFrameSize() {
        val view = owner ?: return
        view.post { view.layoutByFrameSize() }
    }

    @Synchronized
    fun frameRate(view: PanelView, hz: Float) {
        if (view === owner) setFrameRate(hz)
    }

    @Synchronized
    fun fling(view: PanelView, start: Boolean) {
        if (view !== owner || Build.VERSION.SDK_INT < 31) return
        val d: Display? = if (start) view.display else null
        val waitNanos = if (d == null) 0L else (1e9 / maxOf(60f, d.refreshRate)).roundToLong() / 2L
        setFling(waitNanos)
    }

    @JvmStatic
    private external fun setFling(waitNanos: Long)

    @JvmStatic
    private external fun setSurface(surface: Surface?, parent: SurfaceControl?)

    @JvmStatic
    private external fun setFrameRate(hz: Float)

    @JvmStatic
    private external fun setAlpha(alpha: Float)

    @JvmStatic
    private external fun frameCount(): Long

    @JvmStatic
    private external fun frameSizeNative(): Long

    @JvmStatic
    private external fun setPanel(left: Int, top: Int, width: Int, height: Int, on: Boolean)
}
