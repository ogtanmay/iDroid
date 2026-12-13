// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.idroid.panel.ui.setup.SetupScreen
import dev.idroid.panel.ui.setup.SetupViewModel
import dev.idroid.panel.ui.theme.IDroidAirTheme

/**
 * First-run setup wizard guiding hardware checks, GPU probing, background limits,
 * and firmware preparation for iDroid Air.
 */
class SetupActivity : ComponentActivity() {
    private val viewModel: SetupViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        UpdateCheck.onLaunch(this)
        setContent {
            IDroidAirTheme(darkTheme = true) {
                SetupScreen(
                    viewModel = viewModel,
                    onOpenMain = {
                        startActivity(
                            Intent(this, MainActivity::class.java).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                            )
                        )
                        finish()
                    }
                )
            }
        }
    }
}
