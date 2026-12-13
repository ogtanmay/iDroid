// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageButton
import kotlin.math.roundToInt

/** Draggable floating quick-actions trigger button keeping outside touches passed through to PanelView. */
@SuppressLint("ViewConstructor")
class QuickButton(
    context: Context,
    private val prefs: SharedPreferences,
    background: Drawable,
    show: () -> Unit
) : FrameLayout(context) {

    private val button: ImageButton
    private val margin: Int
    private val slop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private var right: Boolean = prefs.getBoolean(RIGHT, true)
    private var heightRatio: Float = prefs.getFloat(HEIGHT, 0.55f)
    private var tracking = false
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var dragX = 0
    private var dragY = 0

    init {
        val density = resources.displayMetrics.density
        margin = (12f * density).roundToInt()
        button = ImageButton(context).apply {
            this.background = background
            setImageResource(R.drawable.nav_assist)
            scaleType = android.widget.ImageView.ScaleType.CENTER
            contentDescription = context.getString(R.string.nav_title)
            setOnClickListener { show() }
            setOnTouchListener { v, event -> onButtonTouch(v, event) }
        }
        val size = (48f * density).roundToInt()
        addView(button, size, size)
    }

    fun attach(parent: ViewGroup) {
        parent.isMotionEventSplittingEnabled = false
        isMotionEventSplittingEnabled = false
        parent.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    @Suppress("DEPRECATION")
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        var l = insets.stableInsetLeft
        var t = insets.stableInsetTop
        var r = insets.stableInsetRight
        var b = insets.stableInsetBottom
        if (Build.VERSION.SDK_INT >= 28) {
            insets.displayCutout?.let { cut ->
                l = maxOf(l, cut.safeInsetLeft)
                t = maxOf(t, cut.safeInsetTop)
                r = maxOf(r, cut.safeInsetRight)
                b = maxOf(b, cut.safeInsetBottom)
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            l = maxOf(l, insets.systemGestureInsets.left)
            r = maxOf(r, insets.systemGestureInsets.right)
        }
        setPadding(l + margin, t + margin, r + margin, b + margin)
        return insets
    }

    private fun travelX(): Int = maxOf(0, width - paddingLeft - paddingRight - button.measuredWidth)
    private fun travelY(): Int = maxOf(0, height - paddingTop - paddingBottom - button.measuredHeight)

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val left = paddingLeft + if (dragging) minOf(dragX, travelX()) else if (right) travelX() else 0
        val top = paddingTop + if (dragging) minOf(dragY, travelY()) else (heightRatio * travelY()).roundToInt()
        button.layout(left, top, left + button.measuredWidth, top + button.measuredHeight)
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) requestApplyInsets()
        else {
            tracking = false
            dragging = false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun onButtonTouch(v: View, event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            tracking = true
            dragging = false
            downX = event.rawX
            downY = event.rawY
            startX = v.left - paddingLeft
            startY = v.top - paddingTop
            return true
        }
        if (!tracking) return true
        if (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_UP) {
            tracking = false
            dragging = false
            requestLayout()
            return true
        }
        val dx = event.rawX - downX
        val dy = event.rawY - downY
        if (dx * dx + dy * dy > slop * slop) dragging = true
        if (action == MotionEvent.ACTION_UP) tracking = false
        if (!dragging) {
            if (!tracking) v.performClick()
            return true
        }
        dragX = (startX + dx.roundToInt()).coerceIn(0, travelX())
        dragY = (startY + dy.roundToInt()).coerceIn(0, travelY())
        if (!tracking) {
            dragging = false
            if (travelX() > 0) right = dragX >= travelX() / 2f
            if (travelY() > 0) heightRatio = dragY.toFloat() / travelY()
            prefs.edit().putBoolean(RIGHT, right).putFloat(HEIGHT, heightRatio).apply()
        }
        requestLayout()
        return true
    }

    companion object {
        const val ENABLED = "quick-actions-button"
        private const val RIGHT = "quick-actions-right"
        private const val HEIGHT = "quick-actions-height"
    }
}
