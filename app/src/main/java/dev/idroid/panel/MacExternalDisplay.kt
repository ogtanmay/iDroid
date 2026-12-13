// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import androidx.annotation.RequiresApi

/**
 * Routes macOS rendering to a connected presentation display while turning the phone panel
 * into a trackpad surface.
 */
class MacExternalDisplay(
    private val activity: Activity,
    private val panel: PanelView,
    private val listener: ((available: Boolean, active: Boolean, label: String) -> Unit)?,
    private val keyHandler: ((KeyEvent) -> Boolean)?
) : DisplayManager.DisplayListener {

    private val displayManager: DisplayManager? = activity.getSystemService(DisplayManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var enabled = true
    private var presentation: ExternalPresentation? = null
    private var activeDisplayId = Display.INVALID_DISPLAY

    fun start() {
        if (started) return
        started = true
        displayManager?.registerDisplayListener(this, handler)
        sync()
    }

    fun stop() {
        if (!started) return
        started = false
        displayManager?.unregisterDisplayListener(this)
        dismissPresentation()
        notifyListener(false, false, "")
    }

    fun toggle() {
        enabled = !enabled
        sync()
    }

    override fun onDisplayAdded(displayId: Int) = sync()
    override fun onDisplayRemoved(displayId: Int) = sync()
    override fun onDisplayChanged(displayId: Int) = sync()

    private fun sync() {
        if (!started || activity.isFinishing || activity.isDestroyed) return
        val picked = pickDisplay(activity, activityDisplayId(activity))
        if (picked == null) {
            dismissPresentation()
            notifyListener(false, false, "")
            return
        }
        val label = formatLabel(picked)
        if (!enabled) {
            dismissPresentation()
            notifyListener(true, false, label)
            return
        }
        if (presentation != null && activeDisplayId == picked.displayId && presentation?.isShowing == true) {
            notifyListener(true, true, label)
            return
        }
        dismissPresentation()
        val next = ExternalPresentation(activity, picked)
        try {
            next.show()
            presentation = next
            activeDisplayId = picked.displayId
            notifyListener(true, true, label)
        } catch (_: WindowManager.InvalidDisplayException) {
            dismissPresentation()
            notifyListener(false, false, "")
        }
    }

    private fun dismissPresentation() {
        val p = presentation
        presentation = null
        activeDisplayId = Display.INVALID_DISPLAY
        if (p != null) {
            try {
                if (p.isShowing) p.dismiss()
            } catch (_: IllegalArgumentException) {
            }
            panel.setExternalSurface(null, 0, 0)
        }
    }

    private fun notifyListener(available: Boolean, active: Boolean, label: String) {
        listener?.invoke(available, active, label)
    }

    private inner class ExternalPresentation(
        outerContext: Context,
        display: Display
    ) : Presentation(outerContext, display), SurfaceHolder.Callback {

        private val surfaceView = SurfaceView(context).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            holder.addCallback(this@ExternalPresentation)
        }
        private val rehideBars = Runnable {
            if (isShowing) hideSystemBars(window)
        }

        init {
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            setOnDismissListener {
                if (presentation !== this) return@setOnDismissListener
                val dismissedId = activeDisplayId
                presentation = null
                activeDisplayId = Display.INVALID_DISPLAY
                val cur = pickDisplay(activity, activityDisplayId(activity))
                if (cur != null && cur.displayId == dismissedId) enabled = false
                panel.setExternalSurface(null, 0, 0)
                sync()
            }
        }

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            window?.let { w ->
                w.setBackgroundDrawable(ColorDrawable(Color.BLACK))
                w.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (Build.VERSION.SDK_INT >= 30) {
                    w.setDecorFitsSystemWindows(false)
                    installInsetsListener(w)
                }
            }
            setContentView(surfaceView)
            surfaceView.requestFocus()
            hideSystemBars(window)
        }

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            super.onWindowFocusChanged(hasFocus)
            if (hasFocus) hideSystemBars(window)
        }

        override fun onStop() {
            window?.peekDecorView()?.removeCallbacks(rehideBars)
            super.onStop()
        }

        @RequiresApi(30)
        private fun installInsetsListener(w: Window) {
            w.decorView.setOnApplyWindowInsetsListener { v, insets ->
                if (insets.isVisible(WindowInsets.Type.statusBars()) ||
                    insets.isVisible(WindowInsets.Type.navigationBars())
                ) {
                    v.removeCallbacks(rehideBars)
                    v.postDelayed(rehideBars, IMMERSIVE_REHIDE_DELAY_MS)
                } else {
                    v.removeCallbacks(rehideBars)
                }
                v.onApplyWindowInsets(insets)
            }
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (keyHandler?.invoke(event) == true) return true
            return super.dispatchKeyEvent(event)
        }

        @Suppress("DEPRECATION")
        private fun hideSystemBars(w: Window?) {
            if (w == null) return
            if (Build.VERSION.SDK_INT >= 30) {
                val c = w.insetsController ?: return
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsets.Type.systemBars())
            } else {
                w.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    )
            }
        }

        override fun surfaceCreated(holder: SurfaceHolder) {
            if (presentation !== this) return
            val f = holder.surfaceFrame
            var w = f?.width() ?: 0
            var h = f?.height() ?: 0
            if (w <= 0 || h <= 0) {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(dm)
                w = dm.widthPixels
                h = dm.heightPixels
            }
            panel.setExternalSurface(surfaceView, w, h)
        }

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (presentation === this) panel.setExternalSurface(surfaceView, width, height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (presentation === this) panel.setExternalSurface(null, 0, 0)
        }
    }

    companion object {
        private const val IMMERSIVE_REHIDE_DELAY_MS = 2000L

        fun pickDisplay(c: Context, excludeDisplayId: Int = Display.DEFAULT_DISPLAY): Display? {
            val dm = c.getSystemService(DisplayManager::class.java) ?: return null
            for (d in dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
                if (d != null &&
                    d.displayId != Display.DEFAULT_DISPLAY &&
                    d.displayId != excludeDisplayId &&
                    d.state != Display.STATE_OFF
                ) {
                    return d
                }
            }
            return null
        }

        @Suppress("DEPRECATION")
        private fun activityDisplayId(a: Activity): Int {
            val d = if (Build.VERSION.SDK_INT >= 30) a.display else a.windowManager.defaultDisplay
            return d?.displayId ?: Display.DEFAULT_DISPLAY
        }

        @Suppress("DEPRECATION")
        private fun formatLabel(d: Display): String {
            val dm = DisplayMetrics()
            d.getRealMetrics(dm)
            val res = if (dm.widthPixels > 0 && dm.heightPixels > 0) "${dm.widthPixels}x${dm.heightPixels}" else ""
            val name = d.name?.trim()
            if (!name.isNullOrEmpty() && res.isNotEmpty()) return "$name ($res)"
            if (res.isNotEmpty()) return res
            return name ?: "External"
        }
    }
}
