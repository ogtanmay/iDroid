// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * macOS desktop keyboard, modifier strip, external-display toggle, and USB/Bluetooth HID forwarder.
 */
@SuppressLint("ViewConstructor")
class MacControls(
    context: Context,
    private val linkSupplier: () -> PanelLink?
) : FrameLayout(context) {

    private val inputSink: InputSink
    private val keyBar: View
    private val toggleBtn: TextView
    private val externalBtn: TextView
    private var ctrlBtn: TextView
    private var altBtn: TextView
    private var cmdBtn: TextView
    private var swapAltCmdBtn: TextView
    private var ctrlLatched = false
    private var altLatched = false
    private var cmdLatched = false
    private var swapAltCmd: Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getBoolean(PREF_SWAP_ALT_CMD, false)
    var isKeyboardOpen: Boolean = false
        private set
    private var onExternalToggle: (() -> Unit)? = null

    init {
        inputSink = InputSink(context)
        addView(inputSink, LayoutParams(1, 1, Gravity.TOP or Gravity.START))

        val barScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = pill(0xCC1C1C1E.toInt(), dp(16))
        }

        bar.addView(keyChip("Esc") { tapHid(HID_ESCAPE, false) })
        bar.addView(keyChip("Tab") { tapHid(HID_TAB, false) })
        ctrlBtn = keyChip("⌃") { toggleModifier(HID_LCTRL) }
        altBtn = keyChip("⌥") { toggleModifier(HID_LALT) }
        cmdBtn = keyChip("⌘") { toggleModifier(HID_LGUI) }
        bar.addView(ctrlBtn)
        bar.addView(altBtn)
        bar.addView(cmdBtn)
        bar.addView(keyChip("←") { tapHid(HID_LEFT, false) })
        bar.addView(keyChip("↑") { tapHid(HID_UP, false) })
        bar.addView(keyChip("↓") { tapHid(HID_DOWN, false) })
        bar.addView(keyChip("→") { tapHid(HID_RIGHT, false) })
        bar.addView(keyChip("⌘Space") {
            sendHid(HID_LGUI, true)
            tapHid(HID_SPACE, false)
            sendHid(HID_LGUI, false)
        })
        swapAltCmdBtn = keyChip("⌥↔⌘") { toggleSwapAltCmd() }
        styleChip(swapAltCmdBtn, swapAltCmd)
        bar.addView(swapAltCmdBtn)
        bar.addView(keyChip("✕") { setKeyboardOpen(false) })
        barScroll.addView(bar)

        val barLp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(8)
        }
        keyBar = barScroll
        keyBar.visibility = GONE
        addView(keyBar, barLp)

        toggleBtn = TextView(context).apply {
            text = "⌨"
            contentDescription = "Keyboard"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(0xFFF5F5F7.toInt())
            gravity = Gravity.CENTER
            background = pill(0x991C1C1E.toInt(), dp(24))
            setOnClickListener { setKeyboardOpen(!isKeyboardOpen) }
        }
        val btnLp = LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(14)
            bottomMargin = dp(14)
        }
        addView(toggleBtn, btnLp)

        externalBtn = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(240)
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = GONE
            setOnClickListener { onExternalToggle?.invoke() }
        }
        val extLp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(14)
            bottomMargin = dp(14)
        }
        addView(externalBtn, extLp)
    }

    fun setOnExternalToggle(r: (() -> Unit)?) {
        onExternalToggle = r
    }

    fun setExternalDisplay(available: Boolean, active: Boolean, label: String?) {
        if (!available) {
            externalBtn.visibility = GONE
            return
        }
        externalBtn.visibility = VISIBLE
        if (active) {
            externalBtn.text = if (!label.isNullOrEmpty()) label else "External"
            externalBtn.setTextColor(0xFFF5F5F7.toInt())
            externalBtn.background = pill(0x991C1C1E.toInt(), dp(18))
        } else {
            externalBtn.text = "Use external"
            externalBtn.setTextColor(0xFFAEAEB2.toInt())
            externalBtn.background = pill(0x992C2C2E.toInt(), dp(18))
        }
    }

    fun setKeyboardOpen(open: Boolean) {
        isKeyboardOpen = open
        keyBar.visibility = if (open) VISIBLE else GONE
        toggleBtn.visibility = if (open) GONE else VISIBLE
        val imm = context.getSystemService(InputMethodManager::class.java)
        if (open) {
            inputSink.requestFocus()
            imm?.showSoftInput(inputSink, InputMethodManager.SHOW_IMPLICIT)
        } else {
            releaseLatchedModifiers()
            imm?.hideSoftInputFromWindow(inputSink.windowToken, 0)
            inputSink.clearFocus()
        }
    }

    fun handleKeyEvent(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN ||
            code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_HOME
        ) {
            return false
        }
        val action = e.action
        @Suppress("DEPRECATION")
        if (action == KeyEvent.ACTION_MULTIPLE) {
            @Suppress("DEPRECATION")
            val chars = e.characters
            if (chars != null) {
                typeText(chars)
                return true
            }
            return false
        }
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false
        val down = action == KeyEvent.ACTION_DOWN
        var usage = androidKeyToHid(code)
        if (usage != 0) {
            if (swapAltCmd) usage = swapAltCmdUsage(usage)
            if (down && e.repeatCount > 0 && isModifier(usage)) return true
            sendHid(usage, down)
            if (!down && !isModifier(usage)) releaseLatchedModifiers()
            return true
        }
        if (down) {
            val ch = e.unicodeChar
            if (ch in 0x20..0x7E) {
                typeChar(ch.toChar())
                return true
            }
        }
        return false
    }

    private fun toggleModifier(usage: Int) {
        when (usage) {
            HID_LCTRL -> {
                ctrlLatched = !ctrlLatched
                sendHid(HID_LCTRL, ctrlLatched)
                styleChip(ctrlBtn, ctrlLatched)
            }
            HID_LALT -> {
                altLatched = !altLatched
                sendHid(HID_LALT, altLatched)
                styleChip(altBtn, altLatched)
            }
            HID_LGUI -> {
                cmdLatched = !cmdLatched
                sendHid(HID_LGUI, cmdLatched)
                styleChip(cmdBtn, cmdLatched)
            }
        }
    }

    private fun toggleSwapAltCmd() {
        releaseLatchedModifiers()
        sendHid(HID_LALT, false)
        sendHid(HID_LGUI, false)
        sendHid(HID_RALT, false)
        sendHid(HID_RGUI, false)
        swapAltCmd = !swapAltCmd
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(PREF_SWAP_ALT_CMD, swapAltCmd).apply()
        styleChip(swapAltCmdBtn, swapAltCmd)
    }

    private fun releaseLatchedModifiers() {
        if (ctrlLatched) {
            ctrlLatched = false
            sendHid(HID_LCTRL, false)
            styleChip(ctrlBtn, false)
        }
        if (altLatched) {
            altLatched = false
            sendHid(HID_LALT, false)
            styleChip(altBtn, false)
        }
        if (cmdLatched) {
            cmdLatched = false
            sendHid(HID_LGUI, false)
            styleChip(cmdBtn, false)
        }
    }

    private fun sendHid(usage: Int, down: Boolean) {
        if (usage != 0) linkSupplier()?.hidKey(PanelLink.PAGE_KEYBOARD, usage, down)
    }

    private fun tapHid(usage: Int, shift: Boolean) {
        if (shift) sendHid(HID_LSHIFT, true)
        sendHid(usage, true)
        sendHid(usage, false)
        if (shift) sendHid(HID_LSHIFT, false)
        if (!isModifier(usage)) releaseLatchedModifiers()
    }

    private fun typeText(text: CharSequence) {
        for (i in 0 until text.length) typeChar(text[i])
    }

    private fun typeChar(c: Char) {
        when (c) {
            '\n', '\r' -> tapHid(HID_RETURN, false)
            '\t' -> tapHid(HID_TAB, false)
            ' ' -> tapHid(HID_SPACE, false)
            in 'a'..'z' -> tapHid(0x04 + (c - 'a'), false)
            in 'A'..'Z' -> tapHid(0x04 + (c - 'A'), true)
            in '1'..'9' -> tapHid(0x1E + (c - '1'), false)
            '0' -> tapHid(0x27, false)
            '!' -> tapHid(0x1E, true)
            '@' -> tapHid(0x1F, true)
            '#' -> tapHid(0x20, true)
            '$' -> tapHid(0x21, true)
            '%' -> tapHid(0x22, true)
            '^' -> tapHid(0x23, true)
            '&' -> tapHid(0x24, true)
            '*' -> tapHid(0x25, true)
            '(' -> tapHid(0x26, true)
            ')' -> tapHid(0x27, true)
            '-' -> tapHid(0x2D, false)
            '_' -> tapHid(0x2D, true)
            '=' -> tapHid(0x2E, false)
            '+' -> tapHid(0x2E, true)
            '[' -> tapHid(0x2F, false)
            '{' -> tapHid(0x2F, true)
            ']' -> tapHid(0x30, false)
            '}' -> tapHid(0x30, true)
            '\\' -> tapHid(0x31, false)
            '|' -> tapHid(0x31, true)
            ';' -> tapHid(0x33, false)
            ':' -> tapHid(0x33, true)
            '\'' -> tapHid(0x34, false)
            '"' -> tapHid(0x34, true)
            '`' -> tapHid(0x35, false)
            '~' -> tapHid(0x35, true)
            ',' -> tapHid(0x36, false)
            '<' -> tapHid(0x36, true)
            '.' -> tapHid(0x37, false)
            '>' -> tapHid(0x37, true)
            '/' -> tapHid(0x38, false)
            '?' -> tapHid(0x38, true)
        }
    }

    private fun keyChip(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        gravity = Gravity.CENTER
        minHeight = dp(38)
        setPadding(dp(10), dp(6), dp(10), dp(6))
        styleChip(this, false)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = dp(3)
            rightMargin = dp(3)
        }
        setOnClickListener { onClick() }
    }

    private fun styleChip(tv: TextView, active: Boolean) {
        tv.setTextColor(if (active) Color.BLACK else 0xFFF5F5F7.toInt())
        tv.background = pill(if (active) 0xFF3DDC84.toInt() else 0xFF2C2C2E.toInt(), dp(10))
    }

    private fun pill(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius.toFloat()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        v.toFloat(),
        resources.displayMetrics
    ).roundToInt()

    private inner class InputSink(context: Context) : View(context) {
        init {
            isFocusable = true
            isFocusableInTouchMode = true
        }

        override fun onCheckIsTextEditor(): Boolean = true

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_ACTION_NONE
            return object : BaseInputConnection(this, false) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    if (!text.isNullOrEmpty()) typeText(text)
                    return true
                }

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    repeat(beforeLength) { tapHid(HID_BACKSPACE, false) }
                    repeat(afterLength) { tapHid(HID_DELETE, false) }
                    return true
                }

                override fun sendKeyEvent(event: KeyEvent): Boolean =
                    handleKeyEvent(event) || super.sendKeyEvent(event)
            }
        }
    }

    companion object {
        private const val HID_RETURN = 0x28
        private const val HID_ESCAPE = 0x29
        private const val HID_BACKSPACE = 0x2A
        private const val HID_TAB = 0x2B
        private const val HID_SPACE = 0x2C
        private const val HID_DELETE = 0x4C
        private const val HID_RIGHT = 0x4F
        private const val HID_LEFT = 0x50
        private const val HID_DOWN = 0x51
        private const val HID_UP = 0x52
        private const val HID_HOME = 0x4A
        private const val HID_PGUP = 0x4B
        private const val HID_END = 0x4D
        private const val HID_PGDN = 0x4E
        private const val HID_LCTRL = 0xE0
        private const val HID_LSHIFT = 0xE1
        private const val HID_LALT = 0xE2
        private const val HID_LGUI = 0xE3
        private const val HID_RALT = 0xE6
        private const val HID_RGUI = 0xE7
        private const val PREFS = "mac-controls"
        private const val PREF_SWAP_ALT_CMD = "swap-alt-cmd"

        private fun swapAltCmdUsage(usage: Int): Int = when (usage) {
            HID_LALT -> HID_LGUI
            HID_LGUI -> HID_LALT
            HID_RALT -> HID_RGUI
            HID_RGUI -> HID_RALT
            else -> usage
        }

        private fun isModifier(usage: Int): Boolean = usage in 0xE0..0xE7

        private fun androidKeyToHid(code: Int): Int {
            if (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) return 0x04 + (code - KeyEvent.KEYCODE_A)
            if (code in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9) return 0x1E + (code - KeyEvent.KEYCODE_1)
            if (code in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12) return 0x3A + (code - KeyEvent.KEYCODE_F1)
            return when (code) {
                KeyEvent.KEYCODE_0 -> 0x27
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> HID_RETURN
                KeyEvent.KEYCODE_ESCAPE -> HID_ESCAPE
                KeyEvent.KEYCODE_DEL -> HID_BACKSPACE
                KeyEvent.KEYCODE_FORWARD_DEL -> HID_DELETE
                KeyEvent.KEYCODE_TAB -> HID_TAB
                KeyEvent.KEYCODE_SPACE -> HID_SPACE
                KeyEvent.KEYCODE_MINUS -> 0x2D
                KeyEvent.KEYCODE_EQUALS -> 0x2E
                KeyEvent.KEYCODE_LEFT_BRACKET -> 0x2F
                KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x30
                KeyEvent.KEYCODE_BACKSLASH -> 0x31
                KeyEvent.KEYCODE_SEMICOLON -> 0x33
                KeyEvent.KEYCODE_APOSTROPHE -> 0x34
                KeyEvent.KEYCODE_GRAVE -> 0x35
                KeyEvent.KEYCODE_COMMA -> 0x36
                KeyEvent.KEYCODE_PERIOD -> 0x37
                KeyEvent.KEYCODE_SLASH -> 0x38
                KeyEvent.KEYCODE_CAPS_LOCK -> 0x39
                KeyEvent.KEYCODE_DPAD_RIGHT -> HID_RIGHT
                KeyEvent.KEYCODE_DPAD_LEFT -> HID_LEFT
                KeyEvent.KEYCODE_DPAD_DOWN -> HID_DOWN
                KeyEvent.KEYCODE_DPAD_UP -> HID_UP
                KeyEvent.KEYCODE_MOVE_HOME -> HID_HOME
                KeyEvent.KEYCODE_PAGE_UP -> HID_PGUP
                KeyEvent.KEYCODE_MOVE_END -> HID_END
                KeyEvent.KEYCODE_PAGE_DOWN -> HID_PGDN
                KeyEvent.KEYCODE_CTRL_LEFT -> HID_LCTRL
                KeyEvent.KEYCODE_SHIFT_LEFT -> HID_LSHIFT
                KeyEvent.KEYCODE_ALT_LEFT -> HID_LALT
                KeyEvent.KEYCODE_META_LEFT -> HID_LGUI
                KeyEvent.KEYCODE_CTRL_RIGHT -> 0xE4
                KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xE5
                KeyEvent.KEYCODE_ALT_RIGHT -> HID_RALT
                KeyEvent.KEYCODE_META_RIGHT -> HID_RGUI
                KeyEvent.KEYCODE_RO -> 0x87
                KeyEvent.KEYCODE_KATAKANA_HIRAGANA -> 0x88
                KeyEvent.KEYCODE_YEN -> 0x89
                KeyEvent.KEYCODE_HENKAN, KeyEvent.KEYCODE_KANA -> 0x90
                KeyEvent.KEYCODE_MUHENKAN, KeyEvent.KEYCODE_EISU -> 0x91
                KeyEvent.KEYCODE_ZENKAKU_HANKAKU -> 0x35
                else -> 0
            }
        }
    }
}
