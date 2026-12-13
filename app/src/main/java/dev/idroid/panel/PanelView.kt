// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Interactive display surface rendering guest frames or DisplayLink GPU layers, translating touch,
 * rim-edge, predictive back, trackpad/mouse, and zoom gestures to PanelLink.
 * Includes iDroid Air's low-RAM static boot splash optimization and idle surface bitmap trimming.
 */
class PanelView(context: Context) : SurfaceView(context), SurfaceHolder.Callback, PanelLink.Listener {

    @Volatile
    private var requestedHz = 0

    @Volatile
    private var saverOn = saverOnNow()

    private val saverObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            val saver = saverOnNow()
            if (saver == saverOn) return
            saverOn = saver
            applyRate(effectiveHz(saver))
        }
    }

    private val watch: Boolean
    private val mac: Boolean
    private val defaultAspect: Float

    @Volatile
    private var pixelScaleValue = 0f

    private val zoomButton: ZoomButton?
    private var zoomTakes = true
    private var zoom = 1f
    private var zoomX = 0.5f
    private var zoomY = 0.5f
    private var zooming = false
    private var zoomFrom = 1f
    private var zoomSpan = 0f
    private var zoomAtX = 0.5f
    private var zoomAtY = 0.5f

    private var onLayoutCallback: (() -> Unit)? = null
    private val outline = Path()
    private val poseMatrix = Matrix()
    private val poseBack = Matrix()
    private var posed = false
    private var away = false

    private val readyAtLatest: Long
    private val lock = Object()
    private var frame: Bitmap? = null
    private var surfaceReady = false
    private var externalHolder: SurfaceHolder? = null
    private var externalWidth = 0
    private var externalHeight = 0
    private var trackpadDrawn = false

    @Volatile
    private var panelOnState = true
    private var stats: BootStats? = null
    private var linkBaseline = 0L

    private var connected = false
    private var ready = false
    private var connectedAt = 0L
    private var readyAt = 0L
    private var framesAtReady = 0L
    private var framesSeen = 0L
    private var lastFrameAt = 0L
    private var firstFrameAt = 0L
    private var linkFrames = 0L

    @Volatile
    private var laidOutSize = 0L
    private val screen = RectF()
    private var exclusionWidth = 0
    private var exclusionHeight = 0
    private var exclusionDensity = 0f
    private var exclusionActive = false

    private val controlsRefreshQueued = AtomicBoolean()
    private val controlsRefresh = Runnable {
        controlsRefreshQueued.set(false)
        updateControls()
    }

    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY
        textAlign = Paint.Align.CENTER
    }
    private val pointerOfFinger = IntArray(MAX_FINGERS) { -1 }
    private val fingerX = FloatArray(MAX_FINGERS)
    private val fingerY = FloatArray(MAX_FINGERS)
    private var mouseHasLast = false
    private var mouseLastX = 0f
    private var mouseLastY = 0f
    private var mouseButtons = 0
    private var mouseSplashPress = false

    private var waking = false

    @Volatile
    private var status = ""

    @Volatile
    private var statusDetail = ""

    @Volatile
    private var failed = false
    private val drawLock = Object()
    private var link: PanelLink? = null

    private val animation = BootAnimation()
    private var downSince = SystemClock.uptimeMillis()
    private var splashStart = 0L
    private var splashFade = 0L
    private var ticking = false
    private val tick = Choreographer.FrameCallback {
        ticking = false
        drawFrame()
        keepMoving()
    }

    private var velocity: VelocityTracker? = null
    private var startX = 0f
    private var startY = 0f
    private var lastMoveAt = -1L

    private var backFinger = -1
    private var backEnding = false
    private var backX = 0f
    private var backY = 0f

    private var downX = -1f
    private var notedEdge = EDGE_NONE

    private val useStaticSplash: Boolean
        get() = AirProfile.current(context).staticBootSplash

    init {
        val device = Device.current(context)
        watch = device == Device.WATCH
        mac = device == Device.MAC
        if (mac) {
            if (Build.VERSION.SDK_INT >= 24) {
                pointerIcon = PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
            }
            val geom = Device.macPanelGeometry(context)
            defaultAspect = geom[0].toFloat() / geom[1].toFloat()
        } else {
            defaultAspect = device.aspect
        }
        readyAtLatest = when {
            watch -> WATCH_READY_MS
            mac -> MAC_READY_MS
            else -> READY_AT_LATEST_MS
        }
        zoomButton = if (device == Device.PAD) ZoomButton(context) else null
        holder.addCallback(this)
    }

    fun observe(source: PanelLink?, boot: BootStats?, fresh: Boolean) {
        synchronized(lock) {
            if (link !== source) return
            stats = boot
            linkBaseline = linkFrames
            if (boot != null && !fresh) {
                boot.resume(SystemClock.elapsedRealtime(), DisplayLink.frames())
            }
        }
    }

    fun sampleFrames() {
        synchronized(lock) {
            val s = stats
            if (s != null && s === Kernel.stats && !s.ended()) {
                s.sample(SystemClock.elapsedRealtime(), DisplayLink.frames() + linkFrames - linkBaseline)
            }
        }
    }

    fun releaseIdleBitmap() {
        synchronized(lock) {
            if ((!surfaceReady || DisplayLink.LOADED || externalHolder != null) && frame != null) {
                frame = null
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        context.contentResolver.registerContentObserver(
            Settings.Global.getUriFor("low_power"),
            false,
            saverObserver
        )
        val hz = requestedHz
        if (hz > 0) onRefreshRate(hz)
    }

    override fun onDetachedFromWindow() {
        context.contentResolver.unregisterContentObserver(saverObserver)
        endFling()
        super.onDetachedFromWindow()
    }

    fun setStatus(line: String, detail: String) {
        status = line
        statusDetail = detail
        drawFrame()
    }

    fun showFailure(line: String, detail: String) {
        status = line
        statusDetail = detail
        failed = true
        drawFrame()
    }

    fun clearFailure() {
        layerFramesAtBoot = DisplayLink.frames()
        requestedHz = 0
        failed = false
        status = ""
        statusDetail = ""
        drawFrame()
    }

    fun setLink(link: PanelLink?) {
        synchronized(lock) { this.link = link }
        if (link != null) onConnection(link, false)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(right - left, bottom - top)
    }

    private fun updateControls() {
        zoomButton?.visibility = if (!failed && showsIos()) VISIBLE else INVISIBLE
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(width, height)
    }

    private fun refreshControls() {
        if (zoomButton == null && Build.VERSION.SDK_INT < 29) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateControls()
        } else if (controlsRefreshQueued.compareAndSet(false, true)) {
            post(controlsRefresh)
        }
    }

    @RequiresApi(29)
    private fun updateGestureExclusion(width: Int, height: Int) {
        if (!showsIos()) {
            if (exclusionActive || exclusionWidth != 0) {
                exclusionActive = false
                exclusionWidth = 0
                exclusionHeight = 0
                systemGestureExclusionRects = emptyList()
            }
            return
        }
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        if (exclusionActive && width == exclusionWidth && height == exclusionHeight && density == exclusionDensity) {
            return
        }
        val exclW = min(width / 2, ceil(GESTURE_EXCLUSION_WIDTH_DP * density).toInt())
        val exclH = min(height, (GESTURE_EXCLUSION_HEIGHT_DP * density).toInt())
        if (exclW <= 0 || exclH <= 0) return
        exclusionActive = true
        exclusionWidth = width
        exclusionHeight = height
        exclusionDensity = density
        val exclTop = (height - exclH) / 2
        systemGestureExclusionRects = listOf(Rect(0, exclTop, exclW, exclTop + exclH))
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val hasExternal: Boolean
        synchronized(lock) {
            surfaceReady = true
            trackpadDrawn = false
            downSince = SystemClock.uptimeMillis()
            hasExternal = externalHolder != null
        }
        if (!hasExternal) {
            DisplayLink.surface(this, holder.surface)
            placeLayer()
            applyRateNow()
        }
        drawFrame()
        keepMoving()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        val hasExternal: Boolean
        synchronized(lock) {
            hasExternal = externalHolder != null
            if (hasExternal) trackpadDrawn = false
        }
        if (!hasExternal) layoutScreen(width, height)
        drawFrame()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        endFling()
        val hasExternal: Boolean
        synchronized(lock) {
            surfaceReady = false
            trackpadDrawn = false
            frame = null
            hasExternal = externalHolder != null
        }
        if (!hasExternal) DisplayLink.surface(this, null)
    }

    fun setExternalSurface(view: SurfaceView?, width: Int, height: Int) {
        val holder = view?.holder
        var activeView: SurfaceView
        var activeSurface: Surface?
        var layoutW: Int
        var layoutH: Int
        var targetChanged: Boolean
        var routingChanged: Boolean
        synchronized(drawLock) {
            synchronized(lock) {
                if (holder === externalHolder && width == externalWidth && height == externalHeight) return
                targetChanged = holder !== externalHolder
                routingChanged = (holder != null) != (externalHolder != null)
                externalHolder = holder
                externalWidth = width
                externalHeight = height
                if (holder != null) {
                    trackpadDrawn = false
                    activeView = view
                    activeSurface = holder.surface
                    layoutW = if (width > 0) width else getWidth()
                    layoutH = if (height > 0) height else getHeight()
                } else {
                    activeView = this
                    activeSurface = if (surfaceReady) getHolder().surface else null
                    layoutW = getWidth()
                    layoutH = getHeight()
                }
            }
            if (routingChanged) cancelTouches()
            if (targetChanged) DisplayLink.surface(this, activeView, activeSurface)
        }
        if (layoutW > 0 && layoutH > 0) layoutScreen(layoutW, layoutH)
        placeLayer()
        if (targetChanged) applyRateNow()
        drawFrame()
        keepMoving()
    }

    private fun layoutScreen(width: Int, height: Int) {
        var aspect = defaultAspect
        var panelWidth = 0
        var panelHeight = 0
        var hostSize = 0L
        synchronized(lock) {
            frame?.let { f ->
                aspect = f.width.toFloat() / f.height.toFloat()
                panelWidth = f.width
                panelHeight = f.height
            }
        }
        if (panelWidth == 0 && !watch) {
            hostSize = DisplayLink.frameSize()
            val w = (hostSize ushr 32).toInt()
            val h = hostSize.toInt()
            if (w > 0 && h > 0) {
                aspect = w.toFloat() / h.toFloat()
                panelWidth = w
                panelHeight = h
            } else {
                hostSize = 0L
            }
        }
        var w = min(width.toFloat(), height * aspect)
        if (watch) {
            w *= WATCH_FILL
            if (panelWidth == 0) panelWidth = Device.WATCH.panelWidth
            if (w >= 2f * panelWidth) w = floor(w / panelWidth) * panelWidth
        }
        var h = w / aspect
        pixelScaleValue = if (panelWidth > 0) w / panelWidth else 0f
        laidOutSize = hostSize
        var left = (width - w) / 2f
        var top = (height - h) / 2f
        synchronized(lock) {
            if (zoomButton != null && zoom > 1f) {
                w *= zoom
                h *= zoom
                pixelScaleValue *= zoom
                left = if (w <= width) (width - w) / 2f else max(width - w, min(0f, width / 2f - zoomX * w))
                top = if (h <= height) (height - h) / 2f else max(height - h, min(0f, height / 2f - zoomY * h))
                zoomX = (width / 2f - left) / w
                zoomY = (height / 2f - top) / h
            }
            screen.set(left, top, left + w, top + h)
            outline.rewind()
            if (watch) outline.addRoundRect(screen, w * WATCH_CORNER, w * WATCH_CORNER, Path.Direction.CW)
        }
        placeLayer()
        onLayoutCallback?.let { post(it) }
    }

    fun pose(m: Matrix?, away: Boolean) {
        val hidden: Boolean
        synchronized(lock) {
            val was = this.away
            posed = m != null && m.invert(poseBack)
            if (posed && m != null) poseMatrix.set(m)
            this.away = away || (m != null && !posed)
            hidden = this.away && !was
        }
        if (hidden) cancelTouches()
        drawFrame()
    }

    fun canPose(): Boolean = DisplayLink.frames() == layerFramesAtBoot

    fun cancelTouches() {
        endFling()
        val l = link ?: return
        val now = SystemClock.uptimeMillis() * 1_000_000L
        for (f in 0 until MAX_FINGERS) {
            if (pointerOfFinger[f] < 0) continue
            l.touch(now, f, PanelLink.CANCEL, fingerX[f], fingerY[f])
            pointerOfFinger[f] = -1
        }
        mouseHasLast = false
        mouseSplashPress = false
        if (mouseButtons != 0) {
            mouseButtons = 0
            l.pointer(now, 0, 0, 0f, 0f)
        }
        if (waking) {
            waking = false
            refreshControls()
            l.key(PanelLink.USAGE_POWER, false)
        }
    }

    fun screen(out: RectF) {
        synchronized(lock) { out.set(screen) }
    }

    fun pixelScale(): Float = pixelScaleValue

    fun onLayout(r: () -> Unit) {
        onLayoutCallback = r
    }

    private fun placeLayer() {
        val l: Int
        val t: Int
        val w: Int
        val h: Int
        val alpha: Float
        synchronized(lock) {
            l = screen.left.roundToInt()
            t = screen.top.roundToInt()
            w = screen.width().roundToInt()
            h = screen.height().roundToInt()
            alpha = shown(SystemClock.uptimeMillis())
        }
        DisplayLink.alpha(this, if (failed) 0f else alpha)
        DisplayLink.panel(this, l, t, w, h, panelOnState)
    }

    private fun drawFrame() {
        synchronized(drawLock) {
            val alpha: Float
            val byFrame: Boolean
            var target: SurfaceHolder?
            var showTrackpad: Boolean
            synchronized(lock) {
                target = externalHolder ?: if (surfaceReady) holder else null
                if (target == null) return
                byFrame = frame == null
            }
            if (byFrame) layoutByFrameSize()
            synchronized(lock) {
                target = externalHolder ?: if (surfaceReady) holder else null
                val activeTarget = target ?: return
                showTrackpad = externalHolder != null && surfaceReady && !trackpadDrawn
                val c = try {
                    activeTarget.lockHardwareCanvas()
                } catch (_: IllegalStateException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
                if (c != null) {
                    try {
                        c.drawColor(Color.BLACK)
                        c.save()
                        val turned = canPose()
                        if (posed && turned) c.concat(poseMatrix)
                        if (away && turned) {
                            c.clipRect(0, 0, 0, 0)
                        } else if (watch) {
                            c.clipPath(outline)
                        } else {
                            c.clipRect(screen)
                        }
                        val now = SystemClock.uptimeMillis()
                        val shownFrac = iosShown(now)
                        if (failed) {
                            drawFailure(c)
                        } else {
                            val bmp = frame
                            if (bmp != null && panelOnState && shownFrac > 0f) {
                                c.drawBitmap(bmp, null, screen, bitmapPaint)
                            }
                            if (splashStart != 0L) {
                                drawSplash(c, splashTime(now), if (bmp != null) 1f - shownFrac else 1f)
                            }
                        }
                        c.restore()
                    } finally {
                        try {
                            activeTarget.unlockCanvasAndPost(c)
                        } catch (_: IllegalStateException) {
                        } catch (_: IllegalArgumentException) {
                        }
                    }
                }
                alpha = shown(SystemClock.uptimeMillis())
            }
            if (showTrackpad && drawTrackpad()) {
                synchronized(lock) { trackpadDrawn = true }
            }
            DisplayLink.alpha(this, if (failed) 0f else alpha)
            refreshControls()
        }
    }

    private fun drawTrackpad(): Boolean {
        val phone = holder
        val c = try {
            phone.lockHardwareCanvas()
        } catch (_: IllegalStateException) {
            return false
        } catch (_: IllegalArgumentException) {
            return false
        } ?: return false
        return try {
            val w = c.width
            val h = c.height
            val d = resources.displayMetrics.density
            c.drawColor(0xFF0A0A0C.toInt())
            val pad = 16f * d
            val radius = 24f * d
            val box = RectF(pad, pad, max(pad + 1f, w - pad), max(pad + 1f, h - pad))
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = 0xFF111115.toInt()
            }
            c.drawRoundRect(box, radius, radius, p)
            p.style = Paint.Style.STROKE
            p.strokeWidth = max(1f, d)
            p.color = 0xFF242429.toInt()
            c.drawRoundRect(box, radius, radius, p)
            p.style = Paint.Style.FILL
            p.textAlign = Paint.Align.CENTER
            p.color = 0xFFAEAEB2.toInt()
            p.textSize = 16f * d
            c.drawText("Trackpad", w / 2f, h * 0.48f, p)
            p.color = 0xFF6E6E73.toInt()
            p.textSize = 12f * d
            c.drawText(
                "1 finger move · Tap click · 2 fingers right-click & scroll",
                w / 2f,
                h * 0.48f + 24f * d,
                p
            )
            true
        } finally {
            try {
                phone.unlockCanvasAndPost(c)
            } catch (_: IllegalStateException) {
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    fun withZoomButton(): View {
        val all = FrameLayout(context)
        all.isMotionEventSplittingEnabled = false
        all.addView(this)
        val zb = zoomButton ?: return all
        val d = resources.displayMetrics.density
        val size = (ZOOM_BUTTON_DP * d).roundToInt()
        val layout = FrameLayout.LayoutParams(size, size, Gravity.BOTTOM or Gravity.START).apply {
            val margin = (ZOOM_BUTTON_MARGIN_DP * d).roundToInt()
            leftMargin = margin
            bottomMargin = margin
        }
        all.addView(zb, layout)
        return all
    }

    private inner class ZoomButton(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        init {
            visibility = INVISIBLE
            contentDescription = context.getString(R.string.pad_zoom_guest)
            setOnClickListener {
                zoomTakes = !zoomTakes
                contentDescription = context.getString(
                    if (zoomTakes) R.string.pad_zoom_guest else R.string.pad_zoom_panel
                )
                invalidate()
            }
        }

        override fun drawableStateChanged() {
            super.drawableStateChanged()
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val d = resources.displayMetrics.density
            val x = width / 2f
            val y = height / 2f
            val r = min(x, y)
            paint.style = Paint.Style.FILL
            paint.color = if (isPressed) 0xCC3A3A3C.toInt() else 0xAA1C1C1E.toInt()
            c.drawCircle(x, y, r, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.8f * d
            paint.strokeCap = Paint.Cap.ROUND
            paint.color = if (zoomTakes) 0xFFFFFFFF.toInt() else 0xFF8E8E93.toInt()
            val lens = r * 0.34f
            val cx = x - r * 0.08f
            val cy = y - r * 0.08f
            c.drawCircle(cx, cy, lens, paint)
            val k = 0.7071f
            c.drawLine(cx + lens * k, cy + lens * k, cx + lens * k + r * 0.3f, cy + lens * k + r * 0.3f, paint)
            c.drawLine(cx - lens * 0.5f, cy, cx + lens * 0.5f, cy, paint)
            if (zoomTakes) c.drawLine(cx, cy - lens * 0.5f, cx, cy + lens * 0.5f, paint)
        }
    }

    private fun zoomTouch(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (!zoomTakes) return false
        if (!zooming) {
            if (action != MotionEvent.ACTION_POINTER_DOWN || e.pointerCount != 2) return false
            cancelTouches()
            zooming = true
            zoomSpan = 0f
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            zooming = false
            return true
        }
        if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_POINTER_DOWN) {
            zoomSpan = 0f
            return true
        }
        if (action != MotionEvent.ACTION_MOVE || e.pointerCount < 2) return true
        val x0 = e.getX(0)
        val y0 = e.getY(0)
        val x1 = e.getX(1)
        val y1 = e.getY(1)
        val span = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
        val mx = (x0 + x1) / 2f
        val my = (y0 + y1) / 2f
        val wView = width
        val hView = height
        synchronized(lock) {
            if (zoomSpan <= 0f || screen.isEmpty) {
                zoomSpan = max(1f, span)
                zoomFrom = zoom
                zoomAtX = (mx - screen.left) / max(1f, screen.width())
                zoomAtY = (my - screen.top) / max(1f, screen.height())
                return true
            }
            val to = (zoomFrom * span / zoomSpan).coerceIn(1f, ZOOM_MOST)
            val w = screen.width() / zoom * to
            val h = screen.height() / zoom * to
            zoom = to
            zoomX = (wView / 2f - (mx - zoomAtX * w)) / w
            zoomY = (hView / 2f - (my - zoomAtY * h)) / h
        }
        layoutScreen(wView, hView)
        drawFrame()
        return true
    }

    private fun drawFailure(c: Canvas) {
        textPaint.alpha = 230
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.textSize = screen.width() * 0.045f
        c.drawText(status, screen.centerX(), screen.centerY() - screen.width() * 0.03f, textPaint)
        textPaint.textSize = screen.width() * 0.03f
        val room = screen.width() * 0.92f
        val said = statusDetail
        val line = TextPaint(textPaint).apply { textAlign = Paint.Align.LEFT }
        val detail = StaticLayout.Builder.obtain(said, 0, said.length, line, room.toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(3)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
        c.save()
        c.translate(screen.centerX() - room / 2f, screen.centerY())
        detail.draw(c)
        c.restore()
    }

    fun layoutByFrameSize() {
        val size = DisplayLink.frameSize()
        if (size == 0L || size == laidOutSize || watch) return
        val w: Int
        val h: Int
        synchronized(lock) {
            w = if (externalHolder != null && externalWidth > 0) externalWidth else width
            h = if (externalHolder != null && externalHeight > 0) externalHeight else height
        }
        if (w <= 0 || h <= 0) return
        layoutScreen(w, h)
    }

    private fun keepMoving() {
        val staticSplash = useStaticSplash
        val moving: Boolean
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            val isUp = up(now)
            val readySurface = surfaceReady || externalHolder != null
            moving = if (!readySurface) {
                false
            } else if (staticSplash) {
                splashFade != 0L || (splashStart == 0L && now - downSince < SPLASH_AFTER_MS)
            } else {
                splashStart == 0L && !isUp ||
                    splashFade != 0L ||
                    isUp ||
                    now - splashStart < (BootAnimation.INTRO * 1000f).toLong()
            }
        }
        if (moving && !ticking) {
            ticking = true
            Choreographer.getInstance().postFrameCallback(tick)
        }
        if (staticSplash && splashStart == 0L) {
            postDelayed({
                drawFrame()
                keepMoving()
            }, SPLASH_AFTER_MS)
        }
    }

    private fun splashTime(now: Long): Float {
        if (useStaticSplash) return BootAnimation.INTRO
        return min(BootAnimation.INTRO, (now - splashStart) / 1000f)
    }

    private fun iosShown(now: Long): Float {
        val staticSplash = useStaticSplash
        if (!up(now)) {
            splashFade = 0L
            if (splashStart == 0L && now - downSince >= SPLASH_AFTER_MS) splashStart = now
        } else if (splashStart != 0L) {
            val introDone = staticSplash || now - splashStart >= (BootAnimation.INTRO * 1000f).toLong()
            if (splashFade == 0L && homeShown(now) && introDone) splashFade = now
            if (splashFade != 0L && now - splashFade >= SPLASH_FADE_MS) {
                splashStart = 0L
                splashFade = 0L
            }
        }
        return shown(now)
    }

    private fun homeShown(now: Long): Boolean {
        if (!ready) return true
        val frames = DisplayLink.frames() + linkFrames
        if (frames != framesSeen) {
            framesSeen = frames
            lastFrameAt = now
            if (firstFrameAt == 0L && frames != framesAtReady) firstFrameAt = now
        }
        if (firstFrameAt == 0L) return now - readyAt >= NO_FRAMES_MS
        return now - lastFrameAt >= QUIET_MS || now - firstFrameAt >= MOVING_MS
    }

    private fun up(now: Long): Boolean {
        if (mac) return connected && (DisplayLink.frames() + linkFrames > 0 || now - connectedAt >= readyAtLatest)
        return connected && (ready || now - connectedAt >= readyAtLatest)
    }

    private fun shown(now: Long): Float {
        if (splashStart == 0L) return if (up(now)) 1f else 0f
        return if (splashFade == 0L) 0f else min(1f, (now - splashFade).toFloat() / SPLASH_FADE_MS)
    }

    private fun drawSplash(c: Canvas, t: Float, opacity: Float) {
        val saved = if (opacity < 1f) c.saveLayerAlpha(screen, (255f * opacity).toInt()) else c.save()
        c.drawColor(Color.BLACK)
        val unit = screen.width() * SPLASH_WIDTH / BootAnimation.WIDTH
        val cy = screen.centerY() - (BootAnimation.TOP + BootAnimation.BOTTOM) / 2f * unit
        animation.draw(c, screen.centerX(), cy, unit, t)
        val told = if (useStaticSplash) 1f else ((t - BootAnimation.INTRO + 0.6f) / 0.6f).coerceIn(0f, 1f)
        if (told > 0f) {
            val y = cy + BootAnimation.BOTTOM * unit + screen.width() * 0.14f
            textPaint.alpha = (200f * told).toInt()
            textPaint.textSize = screen.width() * 0.045f
            c.drawText(status, screen.centerX(), y, textPaint)
            textPaint.textSize = screen.width() * 0.03f
            val room = screen.width() * 0.92f
            val said = statusDetail
            val line = TextPaint(textPaint).apply { textAlign = Paint.Align.LEFT }
            val detail = StaticLayout.Builder.obtain(said, 0, said.length, line, room.toInt().coerceAtLeast(1))
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(2)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
            c.save()
            c.translate(screen.centerX() - room / 2f, y + screen.width() * 0.07f - line.textSize)
            detail.draw(c)
            c.restore()
        }
        c.restoreToCount(saved)
    }

    override fun onFrame(width: Int, height: Int, pixels: ByteBuffer) {
        var resized = false
        synchronized(lock) {
            val current = frame
            if (current == null || current.width != width || current.height != height) {
                frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                resized = true
            }
            frame?.copyPixelsFromBuffer(pixels)
            ++linkFrames
        }
        if (resized) {
            val lw: Int
            val lh: Int
            synchronized(lock) {
                lw = if (externalHolder != null && externalWidth > 0) externalWidth else getWidth()
                lh = if (externalHolder != null && externalHeight > 0) externalHeight else getHeight()
            }
            if (lw > 0 && lh > 0) layoutScreen(lw, lh)
        }
        drawFrame()
    }

    override fun onPower(on: Boolean) {
        panelOnState = on
        placeLayer()
        drawFrame()
        refreshControls()
        post { keepScreenOn(on) }
    }

    fun isPanelOn(): Boolean = panelOnState

    private fun keepScreenOn(on: Boolean) {
        val a = context as? Activity ?: return
        val w = a.window
        if (on && !a.isInPictureInPictureMode) {
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onRefreshRate(hz: Int) {
        if (hz > requestedHz) requestedHz = hz
        applyRateNow()
    }

    private fun saverOnNow(): Boolean =
        context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    private fun effectiveHz(saver: Boolean): Int {
        val airCap = AirProfile.current(context).refreshCapHz
        var target = requestedHz
        if (airCap > 0) {
            target = if (target > 0) min(target, airCap) else airCap
        }
        if (!saver) return target
        var hz = Gpu.allowedRate(context, true).roundToInt()
        if (hz < 10) hz = 60
        return if (target > 0) min(hz, target) else hz
    }

    private fun applyRateNow() {
        val saver = saverOnNow()
        saverOn = saver
        applyRate(effectiveHz(saver))
    }

    private fun applyRate(hz: Int) {
        if (hz <= 0) return
        DisplayLink.frameRate(this, hz.toFloat())
        post {
            val display = display
            val activity = context as? Activity
            if (display == null || activity == null) return@post
            val now = display.mode
            var best: Display.Mode? = null
            for (m in display.supportedModes) {
                if (m.physicalWidth != now.physicalWidth || m.physicalHeight != now.physicalHeight) continue
                val enough = m.refreshRate > hz - 1
                val bestEnough = best != null && best.refreshRate > hz - 1
                if (best == null ||
                    (enough && !bestEnough) ||
                    (enough == bestEnough && if (enough) m.refreshRate < best.refreshRate else m.refreshRate > best.refreshRate)
                ) {
                    best = m
                }
            }
            val chosen = best ?: return@post
            val window = activity.window
            val attrs = window.attributes
            if (attrs.preferredDisplayModeId == chosen.modeId) return@post
            attrs.preferredDisplayModeId = chosen.modeId
            window.attributes = attrs
        }
    }

    override fun onConnection(source: PanelLink, connected: Boolean) {
        synchronized(lock) {
            if (link !== source) return
            val now = SystemClock.uptimeMillis()
            val wasUp = up(now)
            if (connected) stats?.connection(SystemClock.elapsedRealtime())
            this.connected = connected
            connectedAt = now
            if (wasUp) downSince = now
        }
        if (connected) {
            postDelayed({
                drawFrame()
                keepMoving()
            }, readyAtLatest)
        } else {
            pointerOfFinger.fill(-1)
            mouseHasLast = false
            mouseButtons = 0
            mouseSplashPress = false
        }
        drawFrame()
        post { keepMoving() }
        refreshControls()
    }

    fun onReady(isReady: Boolean) {
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            val wasUp = up(now)
            if (isReady) stats?.home(SystemClock.elapsedRealtime())
            if (isReady && !ready) {
                readyAt = now
                framesSeen = DisplayLink.frames() + linkFrames
                framesAtReady = framesSeen
                firstFrameAt = 0L
            }
            ready = isReady
            if (wasUp && !up(now)) downSince = now
        }
        drawFrame()
        post { keepMoving() }
        refreshControls()
    }

    private fun endFling() {
        DisplayLink.fling(this, false)
        velocity?.recycle()
        velocity = null
    }

    private fun trackFling(e: MotionEvent) {
        if (mac || watch || !DisplayLink.LOADED || Build.VERSION.SDK_INT < 31) return
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            endFling()
            velocity = VelocityTracker.obtain()
            startX = e.x
            startY = e.y
            lastMoveAt = -1L
        } else if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
            endFling()
        }
        val vt = velocity ?: return
        vt.addMovement(e)
        if (action == MotionEvent.ACTION_MOVE) {
            lastMoveAt = e.eventTime
        } else if (action == MotionEvent.ACTION_UP) {
            val config = ViewConfiguration.get(context)
            vt.computeCurrentVelocity(1000)
            val speed = hypot(vt.xVelocity.toDouble(), vt.yVelocity.toDouble())
            if (lastMoveAt >= 0 &&
                e.eventTime - lastMoveAt <= POINTER_STOPPED_MS &&
                speed >= config.scaledMinimumFlingVelocity &&
                hypot((e.x - startX).toDouble(), (e.y - startY).toDouble()) > config.scaledTouchSlop
            ) {
                DisplayLink.fling(this, true)
            }
            vt.recycle()
            velocity = null
        }
    }

    private fun fingerOf(pointerId: Int, assign: Boolean): Int {
        for (f in 0 until MAX_FINGERS) if (pointerOfFinger[f] == pointerId) return f
        if (assign) {
            for (f in 0 until MAX_FINGERS) {
                if (pointerOfFinger[f] < 0) {
                    pointerOfFinger[f] = pointerId
                    return f
                }
            }
        }
        return -1
    }

    private fun atRim(py: Float): Float {
        if (mac) return py
        val m = resources.displayMetrics
        val dpi = if (m.ydpi in 100f..1000f) m.ydpi else m.densityDpi.toFloat()
        val band = RIM_MM / 25.4f * dpi
        synchronized(lock) {
            val bottomRim = zoomButton == null || screen.bottom >= height - band
            val topRim = zoomButton == null || screen.top <= band
            if (bottomRim && py >= screen.bottom - band) return screen.bottom
            if (topRim && py <= screen.top + band) return screen.top
            return py
        }
    }

    private fun send(nanos: Long, finger: Int, phase: Int, px: Float, py: Float) {
        val x: Float
        val y: Float
        synchronized(lock) {
            if (mac && externalHolder != null) {
                val vw = width
                val vh = height
                if (vw <= 0 || vh <= 0) return
                x = px / vw
                y = py / vh
            } else {
                x = (px - screen.left) / screen.width()
                y = (py - screen.top) / screen.height()
            }
        }
        fingerX[finger] = x.coerceIn(0f, 1f)
        fingerY[finger] = y.coerceIn(0f, 1f)
        link?.touch(nanos, finger, phase, fingerX[finger], fingerY[finger])
    }

    fun backStart(touchX: Float, touchY: Float): Boolean {
        if (!showsIos()) return false
        if (backFinger >= 0) return true
        endFling()
        val f = fingerOf(SYNTHETIC, true)
        if (f < 0) return true
        backFinger = f
        backEnding = false
        backX = 0f
        backY = panelY(touchY)
        link?.touch(0L, f, PanelLink.DOWN, 0f, backY)
        backMove(touchX, touchY)
        return true
    }

    fun backMove(touchX: Float, touchY: Float) {
        if (!backHeld() || backEnding) return
        val x: Float
        synchronized(lock) {
            x = (touchX - screen.left) / screen.width()
        }
        backX = x.coerceIn(0f, 1f)
        backY = panelY(touchY)
        link?.touch(0L, backFinger, PanelLink.MOVE, backX, backY)
    }

    fun backEnd(commit: Boolean) {
        if (!backHeld() || backEnding) return
        backEnding = true
        val f = backFinger
        val from = backX
        val to = if (commit) max(backX, BACK_COMMIT_X) else 0f
        for (s in 1..BACK_END_STEPS) {
            postDelayed({
                if (backFinger != f || !backHeld()) return@postDelayed
                backX = from + (to - from) * s / BACK_END_STEPS
                link?.touch(0L, f, PanelLink.MOVE, backX, backY)
                if (s == BACK_END_STEPS) {
                    link?.touch(0L, f, PanelLink.UP, backX, backY)
                    pointerOfFinger[f] = -1
                    backFinger = -1
                }
            }, s * BACK_END_STEP_MS)
        }
    }

    fun showsIos(): Boolean {
        if (link == null || !panelOnState || waking) return false
        synchronized(lock) { return connected && splashStart == 0L }
    }

    private fun backHeld(): Boolean {
        if (backFinger >= 0 && pointerOfFinger[backFinger] != SYNTHETIC) backFinger = -1
        return backFinger >= 0
    }

    private fun panelY(py: Float): Float = synchronized(lock) {
        ((py - screen.top) / screen.height()).coerceIn(0f, 1f)
    }

    private fun noteEdge(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                notedEdge = EDGE_NONE
            }
            MotionEvent.ACTION_UP -> downX = -1f
            MotionEvent.ACTION_CANCEL -> if (downX >= 0f) {
                val edge = min(width / 4f, BACK_EDGE_DP * resources.displayMetrics.density)
                notedEdge = when {
                    downX <= edge -> EDGE_LEFT
                    downX >= width - edge -> EDGE_RIGHT
                    else -> EDGE_NONE
                }
                downX = -1f
            }
        }
    }

    fun takenEdge(): Int {
        val edge = notedEdge
        notedEdge = EDGE_NONE
        return edge
    }

    fun handleMouseEvent(e: MotionEvent, viewW: Int, viewH: Int): Boolean {
        val l = link ?: return false
        if (!mac || !isMouseEvent(e)) return false
        val action = e.actionMasked
        synchronized(lock) {
            if (splashStart != 0L) {
                if (up(SystemClock.uptimeMillis()) && splashFade == 0L && action == MotionEvent.ACTION_DOWN) {
                    splashFade = SystemClock.uptimeMillis()
                    post { keepMoving() }
                }
                if (action == MotionEvent.ACTION_DOWN) mouseSplashPress = true
                else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mouseSplashPress = false
                return true
            }
        }
        if (mouseSplashPress) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mouseSplashPress = false
                return true
            }
            if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE || action == MotionEvent.ACTION_HOVER_EXIT) {
                mouseSplashPress = false
            } else if (action != MotionEvent.ACTION_SCROLL) {
                return true
            }
        }
        if (action == MotionEvent.ACTION_SCROLL) {
            val vy = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            val hx = e.getAxisValue(MotionEvent.AXIS_HSCROLL)
            if (vy != 0f || hx != 0f) l.wheel(vy * 3f, -hx * 3f)
            return true
        }
        if (action == MotionEvent.ACTION_HOVER_EXIT) {
            mouseHasLast = false
            return true
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            mouseHasLast = false
            if (mouseButtons != 0) {
                mouseButtons = 0
                l.pointer(timeOf(e), 0, 0, 0f, 0f)
            }
            return true
        }
        val x = e.x
        val y = e.y
        val buttons = mouseButtonMask(e)
        var nx: Float
        var ny: Float
        synchronized(lock) {
            if (!screen.isEmpty && screen.width() > 0f && screen.height() > 0f) {
                nx = (x - screen.left) / screen.width()
                ny = (y - screen.top) / screen.height()
            } else if (viewW > 0 && viewH > 0) {
                nx = x / viewW
                ny = y / viewH
            } else {
                return true
            }
        }
        nx = nx.coerceIn(0f, 1f)
        ny = ny.coerceIn(0f, 1f)
        if (!mouseHasLast || nx != mouseLastX || ny != mouseLastY || buttons != mouseButtons) {
            mouseLastX = nx
            mouseLastY = ny
            mouseHasLast = true
            mouseButtons = buttons
            l.pointer(timeOf(e), buttons, PanelLink.POINTER_ABSOLUTE, nx, ny)
        }
        return true
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        val action = e.actionMasked
        if (action == MotionEvent.ACTION_SCROLL ||
            action == MotionEvent.ACTION_HOVER_ENTER ||
            action == MotionEvent.ACTION_HOVER_MOVE ||
            action == MotionEvent.ACTION_HOVER_EXIT
        ) {
            if (handleMouseEvent(e, width, height)) return true
        }
        return super.onGenericMotionEvent(e)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (mac && handleMouseEvent(e, width, height)) return true
        noteEdge(e)
        var back: Matrix? = null
        if (canPose()) {
            synchronized(lock) {
                if (away) return true
                if (posed) back = Matrix(poseBack)
            }
        }
        val transform = back ?: return touch(e)
        val on = MotionEvent.obtain(e)
        on.transform(transform)
        return try {
            touch(on)
        } finally {
            on.recycle()
        }
    }

    private fun touch(e: MotionEvent): Boolean {
        val l = link ?: return false
        val action = e.actionMasked
        synchronized(lock) {
            if (splashStart != 0L) {
                if (up(SystemClock.uptimeMillis()) && splashFade == 0L && action == MotionEvent.ACTION_DOWN) {
                    splashFade = SystemClock.uptimeMillis()
                    post { keepMoving() }
                }
                return true
            }
        }
        if (action == MotionEvent.ACTION_DOWN && !panelOnState) {
            waking = true
            refreshControls()
            l.key(PanelLink.USAGE_POWER, true)
        }
        if (waking) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                waking = false
                refreshControls()
                l.key(PanelLink.USAGE_POWER, false)
            }
            return true
        }
        if (zoomButton != null && zoomTouch(e)) return true
        trackFling(e)
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                val f = fingerOf(e.getPointerId(i), true)
                if (f >= 0) send(timeOf(e), f, PanelLink.DOWN, e.getX(i), atRim(e.getY(i)))
            }
            MotionEvent.ACTION_MOVE -> {
                for (h in 0..e.historySize) {
                    val last = h == e.historySize
                    val at = if (last) timeOf(e) else timeOf(e, h)
                    for (i in 0 until e.pointerCount) {
                        val f = fingerOf(e.getPointerId(i), false)
                        if (f < 0) continue
                        if (last) send(at, f, PanelLink.MOVE, e.getX(i), e.getY(i))
                        else send(at, f, PanelLink.MOVE, e.getHistoricalX(i, h), e.getHistoricalY(i, h))
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                val f = fingerOf(e.getPointerId(i), false)
                if (f >= 0) {
                    send(timeOf(e), f, PanelLink.UP, e.getX(i), e.getY(i))
                    pointerOfFinger[f] = -1
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                for (i in 0 until e.pointerCount) {
                    val f = fingerOf(e.getPointerId(i), false)
                    if (f >= 0) {
                        send(timeOf(e), f, PanelLink.CANCEL, e.getX(i), e.getY(i))
                        pointerOfFinger[f] = -1
                    }
                }
            }
        }
        return true
    }

    companion object {
        private const val WATCH_FILL = 0.70f
        const val WATCH_CORNER = 0.2f
        private const val ZOOM_MOST = 4f
        private const val ZOOM_BUTTON_DP = 48f
        private const val ZOOM_BUTTON_MARGIN_DP = 14f
        private const val MAX_FINGERS = 5
        private const val RIM_MM = 5f
        private const val GESTURE_EXCLUSION_HEIGHT_DP = 200f
        private const val GESTURE_EXCLUSION_WIDTH_DP = 48f
        private const val SPLASH_AFTER_MS = 300L
        private const val SPLASH_FADE_MS = 500L
        private const val SPLASH_WIDTH = 0.22f
        private const val READY_AT_LATEST_MS = 120_000L
        private const val WATCH_READY_MS = 45_000L
        private const val MAC_READY_MS = 12_000L
        private const val QUIET_MS = 300L
        private const val MOVING_MS = 1500L
        private const val NO_FRAMES_MS = 3000L
        private const val POINTER_STOPPED_MS = 40L
        private const val SYNTHETIC = -2
        private const val BACK_COMMIT_X = 0.6f
        private const val BACK_END_STEPS = 4
        private const val BACK_END_STEP_MS = 12L
        const val EDGE_NONE = 0
        const val EDGE_LEFT = 1
        const val EDGE_RIGHT = 2
        private const val BACK_EDGE_DP = 64f

        @Volatile
        private var layerFramesAtBoot = 0L

        private fun timeOf(e: MotionEvent): Long =
            if (Build.VERSION.SDK_INT >= 34) e.eventTimeNanos else e.eventTime * 1_000_000L

        private fun timeOf(e: MotionEvent, h: Int): Long =
            if (Build.VERSION.SDK_INT >= 34) e.getHistoricalEventTimeNanos(h) else e.getHistoricalEventTime(h) * 1_000_000L

        fun isMouseEvent(e: MotionEvent): Boolean {
            if (e.isFromSource(InputDevice.SOURCE_MOUSE)) return true
            return e.pointerCount > 0 && e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE
        }

        private fun mouseButtonMask(e: MotionEvent): Int {
            val s = e.buttonState
            var mask = 0
            if ((s and MotionEvent.BUTTON_PRIMARY) != 0) mask = mask or 1
            if ((s and MotionEvent.BUTTON_SECONDARY) != 0) mask = mask or 2
            if ((s and MotionEvent.BUTTON_TERTIARY) != 0) mask = mask or 4
            return mask
        }
    }
}
