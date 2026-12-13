// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.Toast
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates the optional draggable floating QuickButton on the guest panel
 * and the Compose GuestQuickActionsDialog state.
 */
class GuestQuickActions(private val activity: MainActivity) {
    private val prefs: SharedPreferences = activity.getSharedPreferences("panel", Context.MODE_PRIVATE)
    private val changed = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == QuickButton.ENABLED) updateButton()
    }

    private var floating: QuickButton? = null
    private var active = false
    private var restarting = false

    private val _dialogOpen = MutableStateFlow(false)
    val dialogOpen: StateFlow<Boolean> = _dialogOpen.asStateFlow()

    fun setActive(active: Boolean) {
        this.active = active
        if (active) {
            prefs.registerOnSharedPreferenceChangeListener(changed)
        } else {
            prefs.unregisterOnSharedPreferenceChangeListener(changed)
            dismiss()
        }
        updateButton()
    }

    fun show() {
        if (restarting || _dialogOpen.value) return
        _dialogOpen.value = true
        updateButton()
    }

    fun dismiss() {
        if (!_dialogOpen.value) return
        _dialogOpen.value = false
        updateButton()
    }

    fun sendGuestCommand(command: Char) {
        dismiss()
        if (!Installer.quickAction(activity, command.code.toByte())) {
            Toast.makeText(activity, R.string.nav_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    fun openSettings() {
        dismiss()
        activity.startActivity(
            Intent(activity, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun restartGuest() {
        if (restarting) return
        restarting = true
        dismiss()
        val app = activity.applicationContext
        Thread({
            Kernel.restartPhone(app)
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) activity.recreate()
            }
        }, "restart-guest").start()
    }

    private fun updateButton() {
        val show = active && !restarting && !_dialogOpen.value && prefs.getBoolean(QuickButton.ENABLED, false)
        if (show && floating == null) {
            val container = activity.panelRootContainer() ?: return
            val density = activity.resources.displayMetrics.density
            val bg = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xBC586273.toInt(), 0xCC19212D.toInt())
            ).apply {
                cornerRadius = 24f * density
                setStroke((1f * density).toInt().coerceAtLeast(1), 0x88FFFFFF.toInt())
            }
            floating = QuickButton(activity, prefs, bg) { show() }.also {
                it.attach(container)
            }
        }
        floating?.visibility = if (show) View.VISIBLE else View.GONE
    }

    companion object {
        const val ACTION = "dev.idroid.panel.GUEST_QUICK_ACTIONS"
    }
}
