// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.idroid.panel.ui.settings.SettingsScreen
import dev.idroid.panel.ui.settings.SettingsViewModel
import dev.idroid.panel.ui.theme.IDroidAirTheme

/**
 * Jetpack Compose Settings host for Air performance presets, storage cleanup, device switching,
 * diagnostics, and open-source licenses.
 */
class SettingsActivity : ComponentActivity() {
    private val viewModel: SettingsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        WindowBrightness.apply(this)
        setContent {
            IDroidAirTheme(darkTheme = true) {
                SettingsScreen(
                    viewModel = viewModel,
                    onFinishActivity = { finish() }
                )
            }
        }
    }
}
