// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel.ui.panel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.LocationOn
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.idroid.panel.Device
import dev.idroid.panel.InstallJobs
import dev.idroid.panel.R
import dev.idroid.panel.Setup
import dev.idroid.panel.UpdateCheck
import dev.idroid.panel.ui.theme.JetBrainsMono
import dev.idroid.panel.ui.theme.StatusError
import dev.idroid.panel.ui.theme.StatusOk
import dev.idroid.panel.ui.theme.StatusWarn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
fun GuestQuickActionsDialog(
    onAssistiveTouch: () -> Unit,
    onControlCenter: () -> Unit,
    onNotificationCenter: () -> Unit,
    onWifi: () -> Unit,
    onLocation: () -> Unit,
    onSwitchSystem: () -> Unit,
    onRestartGuest: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var networkLabel by remember { mutableStateOf(readAndroidNetwork(context)) }
    var confirmRestart by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        while (true) {
            networkLabel = readAndroidNetwork(context)
            delay(2000)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.nav_title),
                    style = MaterialTheme.typography.titleLarge
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Android · $networkLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    QuickActionTile(
                        icon = Icons.Rounded.AccessibilityNew,
                        label = stringResource(R.string.nav_enable_assist),
                        tag = "quick_action_assist",
                        modifier = Modifier.weight(1f),
                        onClick = onAssistiveTouch
                    )
                    QuickActionTile(
                        icon = Icons.Rounded.Tune,
                        label = stringResource(R.string.nav_control),
                        tag = "quick_action_control",
                        modifier = Modifier.weight(1f),
                        onClick = onControlCenter,
                        onLongClick = onNotificationCenter
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    QuickActionTile(
                        icon = Icons.Rounded.Wifi,
                        label = stringResource(R.string.nav_wifi),
                        tag = "quick_action_wifi",
                        modifier = Modifier.weight(1f),
                        onClick = onWifi
                    )
                    QuickActionTile(
                        icon = Icons.Rounded.LocationOn,
                        label = stringResource(R.string.nav_location),
                        tag = "quick_action_location",
                        modifier = Modifier.weight(1f),
                        onClick = onLocation
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    QuickActionTile(
                        icon = Icons.Rounded.Settings,
                        label = stringResource(R.string.nav_switch),
                        tag = "quick_action_switch",
                        modifier = Modifier.weight(1f),
                        onClick = onSwitchSystem
                    )
                    QuickActionTile(
                        icon = Icons.Rounded.PowerSettingsNew,
                        label = stringResource(R.string.nav_confirm_restart),
                        tag = "quick_action_restart",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                        onClick = { confirmRestart = true }
                    )
                }
                Text(
                    text = stringResource(R.string.nav_control_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("quick_actions_close")
            ) {
                Text(stringResource(android.R.string.ok))
            }
        }
    )

    if (confirmRestart) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.RestartAlt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text(stringResource(R.string.nav_confirm_restart)) },
            confirmButton = {
                Button(
                    onClick = {
                        confirmRestart = false
                        onRestartGuest()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("confirm_restart_guest")
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRestart = false },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuickActionTile(
    icon: ImageVector,
    label: String,
    tag: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        modifier = modifier
            .defaultMinSize(minHeight = 64.dp)
            .testTag(tag)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick
            )
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(22.dp)
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = tint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
fun InstallHistoryDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val device = remember(context) { Device.current(context) }
    val store = remember(device) { InstallJobs(device.home(context)) }
    var jobs by remember { mutableStateOf<List<InstallJobs.Job>>(emptyList()) }

    LaunchedEffect(store) {
        while (true) {
            jobs = withContext(Dispatchers.IO) { store.list() }
            delay(450)
        }
    }

    val active = jobs.any { !it.finished() && it.stage != "recovery" }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.ipa_history),
                    style = MaterialTheme.typography.titleLarge
                )
                if (active) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (jobs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.ipa_none),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(jobs, key = { it.id }) { job ->
                            val running = !job.finished() && job.stage != "recovery"
                            val stageColor = if (running) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                when (job.stage) {
                                    "installed" -> StatusOk
                                    "failed", "invalid", "unpack_failed" -> StatusError
                                    else -> StatusWarn
                                }
                            }
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = job.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.MiddleEllipsis
                                )
                                Text(
                                    text = device.words(stringResource(stageStringRes(job.stage))).toString(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = stageColor
                                )
                                val stamp = if (job.id.length >= 15) {
                                    "${job.id.substring(4, 6)}/${job.id.substring(6, 8)}  " +
                                        "${job.id.substring(9, 11)}:${job.id.substring(11, 13)}:${job.id.substring(13, 15)}"
                                } else {
                                    job.id
                                }
                                val meta = if (job.bytes > 0) {
                                    "$stamp  ·  ${stringResource(R.string.ipa_unpacked, Setup.bytes(job.bytes))}"
                                } else {
                                    stamp
                                }
                                Text(
                                    text = meta,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMono),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (job.detail.isNotEmpty()) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = localizeIpaDetail(context, device, job.detail),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = StatusWarn
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.ipa_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("ipa_history_close")
            ) {
                Text(stringResource(android.R.string.ok))
            }
        }
    )
}

@Composable
fun UpdateOfferDialog(
    release: UpdateCheck.Release,
    onDownload: () -> Unit,
    onOpenPage: () -> Unit,
    onLater: () -> Unit,
    onSkip: (() -> Unit)? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val currentVer = remember(context) { UpdateCheck.currentVersion(context) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.update_title, release.version, currentVer),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Text(
                text = release.notes.ifEmpty { stringResource(R.string.update_no_notes) },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            Button(
                onClick = onDownload,
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("update_download_button")
            ) {
                Text(stringResource(R.string.update_download))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onOpenPage,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(R.string.update_page))
                }
                if (onSkip != null) {
                    TextButton(
                        onClick = onSkip,
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(stringResource(R.string.update_skip))
                    }
                }
                TextButton(
                    onClick = onLater,
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(R.string.update_later))
                }
            }
        }
    )
}

private fun stageStringRes(stage: String): Int = when (stage) {
    "queued" -> R.string.ipa_queued_job
    "unpacking" -> R.string.ipa_unpacking
    "waiting" -> R.string.ipa_waiting
    "checking" -> R.string.ipa_checking
    "moving" -> R.string.ipa_moving
    "registering" -> R.string.ipa_registering
    "installed" -> R.string.ipa_installed
    "restoring" -> R.string.ipa_restoring
    "restored" -> R.string.ipa_restored
    "recovery" -> R.string.ipa_recovery
    "invalid" -> R.string.ipa_invalid
    "failed" -> R.string.ipa_failed
    "unpack_failed" -> R.string.ipa_unpack_failed
    "interrupted" -> R.string.ipa_interrupted
    "unknown" -> R.string.ipa_no_receipt
    else -> R.string.ipa_result_unknown
}

private fun localizeIpaDetail(context: Context, device: Device, raw: String): String = when {
    raw.startsWith("Its executable is missing") -> context.getString(R.string.ipa_bad_executable)
    raw.startsWith("Its Info.plist") -> context.getString(R.string.ipa_bad_info)
    raw.startsWith("The IPA file does not have one app") -> context.getString(R.string.ipa_bad_payload)
    raw.startsWith("LaunchServices did not") -> device.words(context.getString(R.string.ipa_register_reason)).toString()
    raw.startsWith("Cannot move") || raw.startsWith("Cannot preserve") -> context.getString(R.string.ipa_move_reason)
    raw.startsWith("Installation was interrupted") -> context.getString(R.string.ipa_interrupted_reason)
    else -> raw
}

private fun readAndroidNetwork(context: Context): String {
    val cm = context.getSystemService(ConnectivityManager::class.java)
        ?: return context.getString(R.string.nav_offline)
    val n = cm.getNetworkCapabilities(cm.activeNetwork)
        ?: return context.getString(R.string.nav_offline)
    var transport = when {
        n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        n.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> context.getString(R.string.nav_mobile)
        n.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> context.getString(R.string.nav_ethernet)
        else -> context.getString(R.string.nav_network)
    }
    if (n.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transport += " · VPN"
    val state = context.getString(
        if (n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) R.string.nav_online
        else R.string.nav_limited
    )
    return "$transport · $state"
}
