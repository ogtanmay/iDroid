// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/**
 * Watch bezel, Digital Crown, and side button around [PanelView].
 * Supports iDroid Air's zero-mesh flat bezel mode on 2 GB RAM devices as well as full 3D case tilt.
 */
@SuppressLint("ViewConstructor")
class WatchCase(
    context: Context,
    private val panel: PanelView,
    private val link: () -> PanelLink?
) : View(context) {

    private val screen = RectF()
    private val body = RectF()
    private val crown = RectF()
    private val button = RectF()
    private val crownTouch = RectF()
    private val buttonTouch = RectF()
    private val ring = Path()
    private val crownShape = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val kept: SharedPreferences = context.getSharedPreferences("watch-look", Context.MODE_PRIVATE)
    private val dp = context.resources.displayMetrics.density

    private var yaw = 0f
    private var pitch = 0f
    private val face = Matrix()
    private val faceBack = Matrix()
    private val middle = Matrix()
    private val layer = Matrix()
    private val glass = Path()
    private val piece = Path()
    private val screenShape = Path()
    private val from = FloatArray(8)
    private val to = FloatArray(8)
    private val at = FloatArray(3)
    private val spot = FloatArray(2)
    private val bandButton = RectF()
    private val colourButton = RectF()
    private val mesh = FloatArray((BAND_ALONG + 1) * (BAND_ACROSS + 1) * 2)
    private val meshColours = IntArray((BAND_ALONG + 1) * (BAND_ACROSS + 1))
    private var band = kept.getBoolean("band", true)
    private var colour = Math.floorMod(kept.getInt("colour", 0), BANDS.size)
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var tappedAt = 0L
    private var straighten: ValueAnimator? = null

    private var turned = 0f
    private var detent = 8f
    private var touching = 0
    private var lastY = 0f
    private var moved = 0f
    private var turning = false
    private var held = false
    private var buttonDown = false
    private var crownDown = false
    private var velocity: VelocityTracker? = null
    private var coast = 0f
    private var coastAt = 0L

    private val flatMode: Boolean
        get() = AirProfile.current(context).flatWatchCase

    private val hold = Runnable {
        if (touching == 1 && !turning && !held) {
            held = true
            press(true)
        }
    }

    private val coasting = Choreographer.FrameCallback { coastFrame() }

    private val flat = Runnable { flatCheck() }

    init {
        if (!flatMode) {
            yaw = kept.getFloat("yaw", 0f)
            pitch = kept.getFloat("pitch", 0f)
        }
        panel.onLayout { place() }
    }

    private fun place() {
        panel.screen(screen)
        val w = screen.width()
        val h = screen.height()
        val b = w * BEZEL
        body.set(screen.left - b, screen.top - b, screen.right + b, screen.bottom + b)
        val crownTop = screen.top + h * (CROWN_AT - CROWN_LONG / 2f)
        val buttonTop = screen.top + h * (BUTTON_AT - BUTTON_LONG / 2f)
        crown.set(body.right, crownTop, body.right + w * CROWN_OUT, crownTop + h * CROWN_LONG)
        button.set(body.right, buttonTop, body.right + w * BUTTON_OUT, buttonTop + h * BUTTON_LONG)
        crownTouch.set(body.right - b, crown.top - h * 0.06f, width.toFloat(), crown.bottom + h * 0.05f)
        buttonTouch.set(body.right - b, crownTouch.bottom, width.toFloat(), button.bottom + h * 0.08f)
        detent = max(8f, h * 0.035f)
        ring.rewind()
        ring.fillType = Path.FillType.EVEN_ODD
        val outer = w * (PanelView.WATCH_CORNER + BEZEL)
        val inner = w * PanelView.WATCH_CORNER
        ring.addRoundRect(body, outer, outer, Path.Direction.CW)
        ring.addRoundRect(screen, inner, inner, Path.Direction.CW)
        crownShape.rewind()
        val r = crown.width() * 0.35f
        crownShape.addRoundRect(crown, floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f), Path.Direction.CW)
        screenShape.rewind()
        screenShape.addRoundRect(screen, inner, inner, Path.Direction.CW)
        val size = 48f * dp
        val gap = 12f * dp
        val left = 20f * dp
        val bottom = height - 96f * dp
        bandButton.set(left, bottom - size, left + size, bottom)
        colourButton.set(left + size + gap, bottom - size, left + 2 * size + gap, bottom)
        see()
    }

    private fun project(x: Float, y: Float, z: Float) {
        val a = Math.toRadians(yaw.toDouble())
        val b = Math.toRadians(pitch.toDouble())
        val x1 = x * cos(a) + z * sin(a)
        val z1 = -x * sin(a) + z * cos(a)
        val y2 = y * cos(b) - z1 * sin(b)
        val z2 = y * sin(b) + z1 * cos(b)
        val eye = EYE * screen.height().toDouble()
        val front = screen.width() * DEPTH / 2.0
        val near = (eye - front) / max(eye * 0.2, eye + z2)
        spot[0] = screen.centerX() + (x1 * near).toFloat()
        spot[1] = screen.centerY() + (y2 * near).toFloat()
    }

    private fun plane(z: Float, m: Matrix) {
        val corners = floatArrayOf(
            body.left, body.top,
            body.right, body.top,
            body.right, body.bottom,
            body.left, body.bottom
        )
        for (i in 0 until 4) {
            from[2 * i] = corners[2 * i]
            from[2 * i + 1] = corners[2 * i + 1]
            project(corners[2 * i] - screen.centerX(), corners[2 * i + 1] - screen.centerY(), z)
            to[2 * i] = spot[0]
            to[2 * i + 1] = spot[1]
        }
        m.setPolyToPoly(from, 0, to, 0, 4)
    }

    private fun straight(): Boolean = yaw == 0f && pitch == 0f

    private fun see() {
        if (screen.isEmpty) return
        if (flatMode || !panel.canPose()) {
            yaw = 0f
            pitch = 0f
        }
        val depth = screen.width() * DEPTH
        plane(-depth / 2f, face)
        plane(0f, middle)
        if (!face.invert(faceBack)) faceBack.reset()
        screenShape.transform(face, glass)
        panel.pose(if (straight()) null else face, !frontSeen())
        postInvalidateOnAnimation()
        removeCallbacks(flat)
        if (!straight()) postDelayed(flat, FLAT_CHECK_MS)
    }

    private fun flatCheck() {
        if (straight()) return
        if (panel.canPose() && !flatMode) {
            postDelayed(flat, FLAT_CHECK_MS)
        } else {
            straighten?.cancel()
            see()
            keep()
        }
    }

    private fun frontSeen(): Boolean =
        cos(Math.toRadians(yaw.toDouble())) * cos(Math.toRadians(pitch.toDouble())) > 0.03

    private fun backSeen(): Boolean =
        cos(Math.toRadians(yaw.toDouble())) * cos(Math.toRadians(pitch.toDouble())) < -0.03

    private fun turnTo(newYaw: Float, newPitch: Float) {
        if (flatMode) return
        val w = newYaw % 360f
        yaw = when {
            w > 180f -> w - 360f
            w <= -180f -> w + 360f
            else -> w
        }
        pitch = newPitch.coerceIn(-TILT_MOST, TILT_MOST)
        see()
    }

    private fun straightenWatch() {
        straighten?.cancel()
        val fromYaw = yaw
        val fromPitch = pitch
        straighten = ValueAnimator.ofFloat(1f, 0f).setDuration(320).apply {
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { a ->
                val left = a.animatedValue as Float
                turnTo(fromYaw * left, fromPitch * left)
                if (left == 0f) keep()
            }
            start()
        }
    }

    private fun keep() {
        kept.edit()
            .putBoolean("band", band)
            .putInt("colour", colour)
            .putFloat("yaw", yaw)
            .putFloat("pitch", pitch)
            .apply()
    }

    private fun drawFlatBandStubs(c: Canvas) {
        if (!band) return
        val w = screen.width()
        val stubW = w * 0.68f
        val stubH = w * 0.24f
        val left = body.centerX() - stubW / 2f
        val right = body.centerX() + stubW / 2f
        val base = BANDS[colour]
        fill.shader = null
        fill.color = lit(base, 0.78f)
        c.drawRoundRect(left, body.top - stubH, right, body.top + 4f * dp, 8f * dp, 8f * dp, fill)
        c.drawRoundRect(left, body.bottom - 4f * dp, right, body.bottom + stubH, 8f * dp, 8f * dp, fill)
    }

    private fun band(c: Canvas, up: Boolean) {
        val w = screen.width()
        val h = screen.height()
        val depth = w * DEPTH
        val radius = h * BAND_RADIUS
        val edge = (if (up) body.top else body.bottom) - screen.centerY()
        val sign = if (up) -1f else 1f
        val z0 = depth * 0.12f
        val tuck = h * 0.04f
        val base = BANDS[colour]
        val a = Math.toRadians(yaw.toDouble())
        val b = Math.toRadians(pitch.toDouble())
        fill.shader = null
        if (Build.VERSION.SDK_INT >= 29) {
            val rows = BAND_ALONG + 1
            val columns = BAND_ACROSS + 1
            for (i in 0 until rows) {
                val t = Math.toRadians((BAND_ARC * i / BAND_ALONG).toDouble())
                val y = edge - sign * tuck + sign * (radius * sin(t)).toFloat()
                val z = z0 + (radius * (1.0 - cos(t))).toFloat()
                val wide = w * (BAND_WIDE + (BAND_NARROW - BAND_WIDE) * i / BAND_ALONG) * (1f + 2f * BEZEL) / 2f
                val ny = sign * sin(t)
                val nz = -cos(t)
                val nx1 = nz * sin(a)
                val nz1 = nz * cos(a)
                val ny2 = ny * cos(b) - nz1 * sin(b)
                val nz2 = ny * sin(b) + nz1 * cos(b)
                val facing = -(nx1 * 0.35 + ny2 * 0.45 + nz2 * 0.82)
                val light = if (nz2 > 0) 0.5f + 0.2f * max(0f, -facing.toFloat()) else 0.62f + 0.5f * max(0f, facing.toFloat())
                for (k in 0 until columns) {
                    val u = -1f + 2f * k / BAND_ACROSS
                    val sheen = (u + 0.38f) / 0.3f
                    val across = 1f - 0.36f * u * u * u * u - 0.05f * u + 0.1f * kotlin.math.exp((-sheen * sheen).toDouble()).toFloat()
                    project(u * wide, y, z)
                    mesh[2 * (i * columns + k)] = spot[0]
                    mesh[2 * (i * columns + k) + 1] = spot[1]
                    meshColours[i * columns + k] = lit(base, light * across)
                }
            }
            val order = if (backSeen()) MESH_ORDER_BEHIND else MESH_ORDER
            c.drawVertices(Canvas.VertexMode.TRIANGLES, mesh.size, mesh, 0, null, 0, meshColours, 0, order, 0, order.size, fill)
        }
        fill.style = Paint.Style.FILL
        line.strokeWidth = max(1f, w * 0.006f)
        for (side in intArrayOf(-1, 1)) {
            piece.rewind()
            for (i in 0..BAND_ALONG) {
                val t = Math.toRadians((BAND_ARC * i / BAND_ALONG).toDouble())
                val wide = w * (BAND_WIDE + (BAND_NARROW - BAND_WIDE) * i / BAND_ALONG) * (1f + 2f * BEZEL) / 2f
                project(
                    side * wide,
                    edge - sign * tuck + sign * (radius * sin(t)).toFloat(),
                    z0 + (radius * (1.0 - cos(t))).toFloat()
                )
                if (i == 0) piece.moveTo(spot[0], spot[1]) else piece.lineTo(spot[0], spot[1])
            }
            line.color = lit(base, if (side < 0) 1.45f else 0.5f)
            line.alpha = 150
            c.drawPath(piece, line)
        }
        line.alpha = 255
        if (up) return
        for (n in 0 until 7) {
            val t = Math.toRadians(13.0 + 7.5 * n)
            val rx = w * 0.034f
            val ry = w * 0.05f
            piece.rewind()
            for (v in 0 until 14) {
                val around = 2.0 * PI * v / 14.0
                val along = t + ry * sin(around) / radius
                project(
                    (rx * cos(around)).toFloat(),
                    edge - tuck + (radius * sin(along)).toFloat(),
                    z0 + (radius * (1.0 - cos(along))).toFloat()
                )
                if (v == 0) piece.moveTo(spot[0], spot[1]) else piece.lineTo(spot[0], spot[1])
            }
            piece.close()
            fill.color = lit(base, 0.3f)
            c.drawPath(piece, fill)
        }
    }

    private fun back(c: Canvas) {
        val w = screen.width()
        val outer = w * (PanelView.WATCH_CORNER + BEZEL)
        val x = body.centerX()
        val y = body.centerY()
        plane(w * DEPTH / 2f, layer)
        c.save()
        c.concat(layer)
        fill.shader = LinearGradient(
            body.right, body.top, body.left, body.bottom,
            intArrayOf(0xFF3C3C40.toInt(), 0xFF26262A.toInt(), 0xFF18181A.toInt()),
            null, Shader.TileMode.CLAMP
        )
        c.drawRoundRect(body, outer, outer, fill)
        fill.shader = null
        line.color = 0xFF55555A.toInt()
        line.strokeWidth = max(1f, w * 0.004f)
        c.drawRoundRect(body, outer, outer, line)
        fill.color = 0xFF0C0C0E.toInt()
        c.drawCircle(x, y, w * 0.37f, fill)
        line.color = 0xFF3A3A3F.toInt()
        line.strokeWidth = max(1f, w * 0.012f)
        c.drawCircle(x, y, w * 0.37f, line)
        line.color = 0xFF232327.toInt()
        line.strokeWidth = max(1f, w * 0.006f)
        c.drawCircle(x, y, w * 0.2f, line)
        for (n in 0 until 4) {
            val around = PI / 4.0 + n * PI / 2.0
            fill.color = if (n % 2 == 0) 0xFF1C2A22.toInt() else 0xFF2B1C1C.toInt()
            c.drawCircle(x + (w * 0.2f * cos(around)).toFloat(), y + (w * 0.2f * sin(around)).toFloat(), w * 0.045f, fill)
        }
        fill.color = 0xFF15151A.toInt()
        c.drawCircle(x, y, w * 0.07f, fill)
        c.restore()
    }

    private fun side(c: Canvas) {
        c.save()
        c.concat(middle)
        fill.shader = LinearGradient(
            button.left, 0f, button.right, 0f,
            0xFF2E2E31.toInt(), if (buttonDown) 0xFF2E2E31.toInt() else 0xFF57575C.toInt(),
            Shader.TileMode.CLAMP
        )
        val inset = if (buttonDown) button.width() * 0.5f else 0f
        val br = button.width() * 0.6f
        c.drawRoundRect(button.left, button.top, button.right - inset, button.bottom, br, br, fill)
        if (crownDown) c.translate(-crown.width() * 0.25f, 0f)
        fill.shader = LinearGradient(
            0f, crown.top, 0f, crown.bottom,
            intArrayOf(0xFF1E1E20.toInt(), 0xFF6A6A70.toInt(), 0xFF8A8A90.toInt(), 0xFF6A6A70.toInt(), 0xFF1E1E20.toInt()),
            floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f), Shader.TileMode.CLAMP
        )
        c.drawPath(crownShape, fill)
        c.clipPath(crownShape)
        val gap = crown.height() / 9f
        val shift = ((turned % gap) + gap) % gap
        line.strokeWidth = max(1f, gap * 0.22f)
        var y = crown.top - gap + shift
        while (y < crown.bottom + gap) {
            val edge = abs((y - crown.centerY()) / (crown.height() / 2f))
            line.color = if (edge > 0.75f) 0xFF101012.toInt() else 0xFF2A2A2D.toInt()
            c.drawLine(crown.left + crown.width() * 0.18f, y, crown.right, y, line)
            y += gap
        }
        c.restore()
        fill.shader = null
    }

    private fun buttons(c: Canvas) {
        val r = bandButton.width() / 2f
        var x = bandButton.centerX()
        val y = bandButton.centerY()
        fill.shader = null
        fill.color = 0xFF1C1C1E.toInt()
        c.drawCircle(x, y, r, fill)
        line.color = 0xFF3A3A3C.toInt()
        line.strokeWidth = dp
        c.drawCircle(x, y, r, line)
        val ink = if (band) 0xFFE5E5EA.toInt() else 0xFF8E8E93.toInt()
        fill.color = ink
        val bw = 5f * dp
        val cw = 7.5f * dp
        val ch = 8.5f * dp
        if (band) {
            c.drawRoundRect(x - bw, y - 15f * dp, x + bw, y - ch + dp, 2f * dp, 2f * dp, fill)
            c.drawRoundRect(x - bw, y + ch - dp, x + bw, y + 15f * dp, 2f * dp, 2f * dp, fill)
        }
        line.color = ink
        line.strokeWidth = 1.8f * dp
        c.drawRoundRect(x - cw, y - ch, x + cw, y + ch, 3.5f * dp, 3.5f * dp, line)
        if (!band) {
            line.strokeCap = Paint.Cap.ROUND
            c.drawLine(x - 12f * dp, y + 12f * dp, x + 12f * dp, y - 12f * dp, line)
            line.strokeCap = Paint.Cap.BUTT
            return
        }
        x = colourButton.centerX()
        fill.color = 0xFF1C1C1E.toInt()
        c.drawCircle(x, y, r, fill)
        line.color = 0xFF3A3A3C.toInt()
        line.strokeWidth = dp
        c.drawCircle(x, y, r, line)
        fill.color = BANDS[colour]
        c.drawCircle(x, y, 11f * dp, fill)
        line.color = 0x66FFFFFF
        c.drawCircle(x, y, 11f * dp, line)
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        place()
    }

    override fun onDraw(c: Canvas) {
        if (screen.isEmpty) return
        val w = screen.width()
        val depth = w * DEPTH
        val outer = w * (PanelView.WATCH_CORNER + BEZEL)

        if (flatMode) {
            c.save()
            c.clipOutPath(glass)
            drawFlatBandStubs(c)
            side(c)
            c.restore()
            fill.shader = null
            fill.color = 0xFF262629.toInt()
            c.drawPath(ring, fill)
            line.color = 0xFF525258.toInt()
            line.strokeWidth = max(1f, w * 0.004f)
            c.drawRoundRect(body, outer, outer, line)
            buttons(c)
            return
        }

        val front = frontSeen()
        val back = backSeen()
        c.save()
        if (front) c.clipOutPath(glass)
        if (band && !back) {
            band(c, true)
            band(c, false)
        }
        val rightNear = sin(Math.toRadians(yaw.toDouble())) > 0
        if (!rightNear) side(c)
        if (!straight()) {
            val layers = 14
            for (k in 0 until layers) {
                val z = depth / 2f - depth * k / layers
                plane(if (back) -z else z, layer)
                c.save()
                c.concat(layer)
                fill.color = lit(0x2C2C30, 0.55f + 0.75f * k / layers)
                c.drawRoundRect(body, outer, outer, fill)
                c.restore()
            }
        }
        if (rightNear) side(c)
        c.restore()
        if (back) {
            back(c)
            if (band) {
                band(c, true)
                band(c, false)
            }
        }
        if (!front) {
            buttons(c)
            return
        }

        c.save()
        c.concat(face)
        fill.shader = LinearGradient(
            body.left, body.top, body.right, body.bottom,
            intArrayOf(0xFF4A4A4F.toInt(), 0xFF2A2A2D.toInt(), 0xFF1B1B1D.toInt()),
            null, Shader.TileMode.CLAMP
        )
        c.drawPath(ring, fill)
        fill.shader = null
        line.color = 0xFF5E5E63.toInt()
        line.strokeWidth = max(1f, w * 0.004f)
        c.drawRoundRect(body, outer, outer, line)
        c.restore()
        buttons(c)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = where(e.x, e.y)
                if (touching == 0) return false
                parent.requestDisallowInterceptTouchEvent(true)
                downX = e.x
                lastX = e.x
                downY = e.y
                lastY = e.y
                moved = 0f
                if (touching >= 3) {
                    straighten?.cancel()
                    turning = false
                    return true
                }
                stopCoasting()
                if (touching == 2) {
                    buttonDown = true
                    sendKey(PanelLink.USAGE_POWER, true)
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                } else {
                    turning = false
                    held = false
                    velocity = VelocityTracker.obtain()?.also { it.addMovement(e) }
                    postDelayed(hold, HOLD_MS)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (touching == 3) {
                    if (flatMode) return true
                    if (!turning && hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > slop) turning = true
                    val scale = max(1f, panel.pixelScale()) / 2f
                    if (turning && panel.canPose()) {
                        turnTo(yaw - (e.x - lastX) * DEGREES_PER_PIXEL / scale, pitch + (e.y - lastY) * DEGREES_PER_PIXEL / scale)
                    }
                    lastX = e.x
                    lastY = e.y
                    return true
                }
                if (touching != 1) return touching != 0
                velocity?.addMovement(e)
                var dy = e.y - lastY
                lastY = e.y
                moved += dy
                if (!turning && !held && abs(moved) > slop) {
                    turning = true
                    removeCallbacks(hold)
                    dy = moved
                }
                if (turning) turn(dy)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (touching >= 3) {
                    val tap = e.actionMasked == MotionEvent.ACTION_UP && !turning &&
                        hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) <= slop
                    val now = SystemClock.uptimeMillis()
                    if (tap && touching == 4) {
                        band = !band
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    } else if (tap && touching == 5) {
                        colour = (colour + 1) % BANDS.size
                        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    } else if (tap && touching == 3 && !flatMode) {
                        if (now - tappedAt < TWO_TAPS_MS && !straight()) straightenWatch()
                        tappedAt = now
                    }
                    keep()
                    touching = 0
                    turning = false
                    invalidate()
                    return true
                }
                if (touching == 2) {
                    buttonDown = false
                    sendKey(PanelLink.USAGE_POWER, false)
                } else if (touching == 1) {
                    removeCallbacks(hold)
                    if (held) {
                        press(false)
                    } else if (turning) {
                        velocity?.computeCurrentVelocity(1000)
                        coast = velocity?.yVelocity ?: 0f
                        if (abs(coast) > COAST_ENDS * 4f && e.actionMasked == MotionEvent.ACTION_UP) {
                            coastAt = SystemClock.uptimeMillis()
                            Choreographer.getInstance().postFrameCallback(coasting)
                        } else {
                            coast = 0f
                        }
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        press(true)
                        postDelayed({ press(false) }, 90)
                    }
                    velocity?.recycle()
                    velocity = null
                }
                val was = touching != 0
                touching = 0
                invalidate()
                return was
            }

            else -> return touching != 0
        }
    }

    private fun where(x: Float, y: Float): Int {
        if (bandButton.contains(x, y)) return 4
        if (band && colourButton.contains(x, y)) return 5
        at[0] = x
        at[1] = y
        faceBack.mapPoints(at, 0, at, 0, 1)
        if (crownTouch.contains(at[0], at[1])) return 1
        if (buttonTouch.contains(at[0], at[1])) return 2
        return if (frontSeen() && body.contains(at[0], at[1])) 0 else 3
    }

    fun spin(up: Boolean, repeats: Int) {
        val scale = max(1f, panel.pixelScale())
        val speed = min(KEY_SPEED_MOST, KEY_SPEED * (1f + repeats * 0.35f)) * scale * if (up) 1f else -1f
        val going = coast != 0f
        coast = if (abs(coast) > abs(speed) && sign(coast) == sign(speed)) coast else speed
        if (!going) {
            coastAt = SystemClock.uptimeMillis()
            Choreographer.getInstance().postFrameCallback(coasting)
        }
    }

    private fun turn(pixels: Float) {
        val before = turned
        turned += pixels
        if (floor(before / detent) != floor(turned / detent)) {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        val l = link()
        val scale = panel.pixelScale()
        if (l != null && scale > 0f) l.wheel(-pixels / scale * TURN_PER_PIXEL)
        invalidate()
    }

    private fun coastFrame() {
        val now = SystemClock.uptimeMillis()
        val seconds = min(0.05f, (now - coastAt) / 1000f)
        coastAt = now
        turn(coast * seconds)
        coast *= COAST_KEEPS.toDouble().pow((seconds * 60f).toDouble()).toFloat()
        if (abs(coast) > COAST_ENDS) Choreographer.getInstance().postFrameCallback(coasting)
        else coast = 0f
    }

    private fun stopCoasting() {
        coast = 0f
        Choreographer.getInstance().removeFrameCallback(coasting)
    }

    private fun press(down: Boolean) {
        crownDown = down
        sendKey(PanelLink.USAGE_HOME, down)
        if (down) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        invalidate()
    }

    private fun sendKey(usage: Int, down: Boolean) {
        link()?.key(usage, down)
    }

    override fun onDetachedFromWindow() {
        stopCoasting()
        removeCallbacks(hold)
        removeCallbacks(flat)
        straighten?.cancel()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val BEZEL = 0.075f
        private const val CROWN_OUT = 0.085f
        private const val BUTTON_OUT = 0.03f
        private const val CROWN_AT = 0.30f
        private const val CROWN_LONG = 0.20f
        private const val BUTTON_AT = 0.60f
        private const val BUTTON_LONG = 0.20f
        private const val TURN_PER_PIXEL = 0.9f
        private const val COAST_KEEPS = 0.94f
        private const val COAST_ENDS = 40f
        private const val HOLD_MS = 350L
        private const val DEPTH = 0.24f
        private const val BAND_WIDE = 0.86f
        private const val BAND_NARROW = 0.74f
        private const val EYE = 3.4f
        private const val TILT_MOST = 55f
        private const val DEGREES_PER_PIXEL = 0.2f
        private const val BAND_RADIUS = 1.5f
        private const val BAND_ARC = 72f
        private const val BAND_ALONG = 24
        private const val BAND_ACROSS = 12
        private const val KEY_SPEED = 130f
        private const val KEY_SPEED_MOST = 900f
        private const val TWO_TAPS_MS = 320L
        private const val FLAT_CHECK_MS = 150L
        private val BANDS = intArrayOf(
            0xFF20242E.toInt(),
            0xFF19191B.toInt(),
            0xFF21355A.toInt(),
            0xFF2E3B30.toInt(),
            0xFF4A2632.toInt(),
            0xFFE4DDCD.toInt(),
            0xFFE2632B.toInt()
        )
        private val MESH_ORDER = meshOrder(false)
        private val MESH_ORDER_BEHIND = meshOrder(true)

        private fun meshOrder(behind: Boolean): ShortArray {
            val order = ShortArray(BAND_ALONG * BAND_ACROSS * 6)
            var n = 0
            val columns = BAND_ACROSS + 1
            for (j in BAND_ALONG - 1 downTo 0) {
                val i = if (behind) BAND_ALONG - 1 - j else j
                for (k in 0 until BAND_ACROSS) {
                    val a = (i * columns + k).toShort()
                    val b = (a + 1).toShort()
                    val c = (a + columns).toShort()
                    val d = (c + 1).toShort()
                    order[n++] = a
                    order[n++] = b
                    order[n++] = c
                    order[n++] = b
                    order[n++] = d
                    order[n++] = c
                }
            }
            return order
        }

        private fun lit(rgb: Int, by: Float): Int {
            val sheen = max(0f, by - 0.9f) * 46f
            val r = min(255, (((rgb ushr 16) and 255) * by + sheen).roundToInt())
            val g = min(255, (((rgb ushr 8) and 255) * by + sheen).roundToInt())
            val b = min(255, ((rgb and 255) * by + sheen).roundToInt())
            return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
