// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel.ui.setup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DesktopMac
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.TabletMac
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.idroid.panel.Device
import dev.idroid.panel.FirmwareDownload
import dev.idroid.panel.FirmwareInstall
import dev.idroid.panel.Gpu
import dev.idroid.panel.R
import dev.idroid.panel.Setup
import dev.idroid.panel.UpdateCheck
import dev.idroid.panel.ui.components.AirCard
import dev.idroid.panel.ui.components.AirStatusRow
import dev.idroid.panel.ui.components.AirTerminalBlock
import dev.idroid.panel.ui.components.CheckState
import dev.idroid.panel.ui.theme.StatusError
import dev.idroid.panel.ui.theme.StatusOk
import dev.idroid.panel.ui.theme.StatusWarn

@Composable
fun SetupScreen(
    viewModel: SetupViewModel,
    onOpenMain: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val pendingUpdate by UpdateCheck.pendingLaunchRelease.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scrollState = rememberScrollState()

    val pickLocalIpsw = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            viewModel.startLocalIpsw(uri)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        viewModel.startFirmwareDownloadOrInstall()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.refresh()
                    viewModel.startPolling()
                }
                Lifecycle.Event.ON_PAUSE -> viewModel.stopPolling()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(state.step) {
        scrollState.scrollTo(0)
        if (state.step == SetupStep.GPU || (state.step == SetupStep.NOTICE && state.gpuOutcome == null)) {
            viewModel.askGpu()
        }
    }

    val stepIdx = state.steps.indexOf(state.step)
    val totalSteps = (state.steps.size - 1).coerceAtLeast(1)

    BackHandler(enabled = stepIdx > 0) {
        viewModel.previousStep()
    }

    val nextEnabled = when (state.step) {
        SetupStep.WELCOME -> !state.switchingDevice
        SetupStep.DEVICE -> state.hardwareOk
        SetupStep.GPU -> !state.gpuSupportsHost || (state.gpuOutcome != null && state.gpuOutcomeDevice == state.currentDevice)
        SetupStep.BACKGROUND -> state.phantom != Setup.Phantom.ON
        SetupStep.FIRMWARE -> state.hasFirmware
        SetupStep.NOTICE -> !state.currentDevice.ios() || !state.gpuSupportsHost || state.gpuOutcome != null
        SetupStep.FIRST_BOOT -> state.hasFirmware
    }

    val nextLabel = when (state.step) {
        SetupStep.WELCOME -> stringResource(R.string.welcome_start)
        SetupStep.NOTICE -> stringResource(R.string.notice_continue)
        SetupStep.FIRST_BOOT -> state.currentDevice.words(stringResource(R.string.first_boot_start)).toString()
        else -> stringResource(R.string.next)
    }

    val stepTitle = when (state.step) {
        SetupStep.WELCOME -> stringResource(R.string.welcome_title)
        SetupStep.DEVICE -> stringResource(R.string.device_title)
        SetupStep.GPU -> stringResource(R.string.gpu_title)
        SetupStep.BACKGROUND -> stringResource(R.string.background_title)
        SetupStep.FIRMWARE -> stringResource(R.string.firmware_title)
        SetupStep.NOTICE -> stringResource(R.string.notice_title)
        SetupStep.FIRST_BOOT -> stringResource(R.string.first_boot_title)
    }.let { state.currentDevice.words(it).toString() }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.safeDrawing),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp)
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (stepIdx > 0) {
                            TextButton(
                                onClick = { viewModel.previousStep() },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("setup_back_button")
                            ) {
                                Text(stringResource(R.string.back))
                            }
                        } else {
                            Spacer(Modifier.width(4.dp))
                        }

                        Button(
                            onClick = {
                                if (state.step == SetupStep.FIRST_BOOT) {
                                    viewModel.completeFirstBoot()
                                    onOpenMain()
                                } else {
                                    viewModel.nextStep()
                                }
                            },
                            enabled = nextEnabled,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("setup_next_button")
                        ) {
                            if (state.step == SetupStep.FIRST_BOOT) {
                                Icon(
                                    imageVector = Icons.Rounded.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(nextLabel)
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .verticalScroll(scrollState)
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (stepIdx > 0) {
                    Text(
                        text = stringResource(R.string.setup_step, stepIdx, totalSteps).uppercase(),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = stepTitle,
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground
                )

                when (state.step) {
                    SetupStep.WELCOME -> WelcomeStep(state, viewModel, onOpenMain)
                    SetupStep.DEVICE -> DeviceStep(state, viewModel)
                    SetupStep.GPU -> GpuStep(state, viewModel)
                    SetupStep.BACKGROUND -> BackgroundStep(state, viewModel)
                    SetupStep.FIRMWARE -> FirmwareStep(
                        state = state,
                        onPickLocalIpsw = { pickLocalIpsw.launch(arrayOf("*/*")) },
                        onRequestStartDownload = {
                            if (Build.VERSION.SDK_INT >= 33 &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                viewModel.startFirmwareDownloadOrInstall()
                            }
                        },
                        viewModel = viewModel
                    )
                    SetupStep.NOTICE -> NoticeStep(state)
                    SetupStep.FIRST_BOOT -> FirstBootStep(state)
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (state.confirmCancelDownload) {
        AlertDialog(
            onDismissRequest = { viewModel.requestCancelDownloadDialog(false) },
            title = { Text(stringResource(R.string.firmware_cancel)) },
            text = {
                Text(
                    stringResource(
                        R.string.firmware_cancel_detail,
                        Setup.bytes(state.downloadHaveBytes)
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.deleteDownloadedArchives() },
                    modifier = Modifier.testTag("confirm_delete_download_button")
                ) {
                    Text(stringResource(R.string.firmware_cancel_confirm), color = StatusError)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.requestCancelDownloadDialog(false) }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    pendingUpdate?.let { rel ->
        AlertDialog(
            onDismissRequest = { UpdateCheck.dismissLaunchOffer() },
            title = {
                Text(
                    stringResource(
                        R.string.update_title,
                        rel.version,
                        UpdateCheck.currentVersion(context)
                    )
                )
            },
            text = {
                Text(rel.notes.ifEmpty { stringResource(R.string.update_no_notes) })
            },
            confirmButton = {
                TextButton(onClick = {
                    UpdateCheck.dismissLaunchOffer()
                    UpdateCheck.open(context, rel.download)
                }) {
                    Text(stringResource(R.string.update_download))
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { UpdateCheck.skipVersion(context, rel) }) {
                        Text(stringResource(R.string.update_skip))
                    }
                    TextButton(onClick = { UpdateCheck.markLater(context, rel) }) {
                        Text(stringResource(R.string.update_later))
                    }
                }
            }
        )
    }
}

@Composable
private fun WelcomeStep(
    state: SetupUiState,
    viewModel: SetupViewModel,
    onOpenMain: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Image(
            painter = painterResource(R.drawable.ic_launcher_art_1797167935388),
            contentDescription = stringResource(R.string.app_name),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(56.dp)
                .clip(MaterialTheme.shapes.medium)
        )
        Text(
            text = state.currentDevice.words(stringResource(R.string.welcome_body)).toString(),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f)
        )
    }

    Text(
        text = stringResource(R.string.welcome_choose),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (device in Device.listed()) {
            val selected = device == state.currentDevice
            val installed = state.deviceInstalled[device] == true
            val icon = when (device) {
                Device.PHONE -> Icons.Rounded.PhoneIphone
                Device.WATCH -> Icons.Rounded.Watch
                Device.PAD -> Icons.Rounded.TabletMac
                Device.MAC -> Icons.Rounded.DesktopMac
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 64.dp)
                    .clip(MaterialTheme.shapes.large)
                    .clickable(enabled = !selected && !state.switchingDevice) {
                        viewModel.chooseDevice(device, onAlreadyReady = onOpenMain)
                    }
                    .testTag("setup_device_${device.name.lowercase()}"),
                shape = MaterialTheme.shapes.large,
                color = if (selected) {
                    MaterialTheme.colorScheme.surfaceContainerHigh
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                },
                border = BorderStroke(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                )
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${device.system} ${device.version}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(2.dp))
                        val sizePart = if (installed) {
                            stringResource(R.string.welcome_installed)
                        } else {
                            stringResource(R.string.welcome_download, Setup.bytes(device.downloadTotal()))
                        }
                        Text(
                            text = "${device.name} · $sizePart",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (selected) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = StatusOk
                        )
                    }
                }
            }
        }
    }

    Text(
        text = stringResource(R.string.welcome_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun DeviceStep(state: SetupUiState, viewModel: SetupViewModel) {
    Text(
        text = state.currentDevice.words(stringResource(R.string.device_body)).toString(),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onBackground
    )

    AirCard {
        AirStatusRow(
            title = stringResource(R.string.device_cpu),
            detail = state.cpuDetail,
            state = state.cpuState
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AirStatusRow(
            title = stringResource(R.string.device_kernel),
            detail = state.kernelDetail,
            state = state.kernelState
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AirStatusRow(
            title = stringResource(R.string.device_memory),
            detail = state.memoryDetail,
            state = state.memoryState
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AirStatusRow(
            title = stringResource(R.string.device_storage),
            detail = state.storageDetail,
            state = state.storageState
        )
    }

    if (!state.hardwareOk) {
        if (state.canRetryStorage) {
            OutlinedButton(
                onClick = { viewModel.refresh() },
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("setup_retry_storage")
            ) {
                Text(stringResource(R.string.retry))
            }
            if (state.canCancelDownloadOnStorage) {
                OutlinedButton(
                    onClick = { viewModel.requestCancelDownloadDialog(true) },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(R.string.firmware_cancel), color = StatusError)
                }
            }
        } else {
            Text(
                text = state.currentDevice.words(stringResource(R.string.device_unsupported)).toString(),
                style = MaterialTheme.typography.bodyLarge,
                color = StatusError
            )
        }
    }
}

@Composable
private fun GpuStep(state: SetupUiState, viewModel: SetupViewModel) {
    Text(
        text = state.currentDevice.words(stringResource(R.string.gpu_body)).toString(),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onBackground
    )

    if (!state.gpuSupportsHost) {
        AirCard {
            AirStatusRow(
                title = stringResource(R.string.gpu_title),
                detail = stringResource(R.string.gpu_old_android),
                state = CheckState.WARN
            )
        }
        return
    }

    if (state.gpuProbing || state.gpuOutcome == null || state.gpuOutcomeDevice != state.currentDevice) {
        AirCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 3.dp)
                Text(
                    text = stringResource(R.string.gpu_checking),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    val outcome = state.gpuOutcome
    val gpuState = if (outcome == Gpu.Probe.YES || outcome == Gpu.Probe.APPS) CheckState.OK else CheckState.WARN
    val labelRes = when (outcome) {
        Gpu.Probe.YES -> R.string.gpu_ok
        Gpu.Probe.APPS -> R.string.gpu_apps
        Gpu.Probe.NO_HOST -> R.string.gpu_no_host
        Gpu.Probe.REFUSED -> R.string.gpu_refused
    }

    AirCard {
        AirStatusRow(
            title = stringResource(R.string.gpu_title),
            detail = state.currentDevice.words(stringResource(labelRes)).toString(),
            state = gpuState
        )
    }

    if (outcome != Gpu.Probe.YES && outcome != Gpu.Probe.APPS && state.gpuDetailText.isNotEmpty()) {
        AirTerminalBlock(state.gpuDetailText)
        OutlinedButton(
            onClick = { viewModel.copyGpuDetail() },
            modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("gpu_copy_detail")
        ) {
            Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(if (state.gpuCopied) R.string.phantom_copied else R.string.gpu_copy))
        }
    }
}

@Composable
private fun BackgroundStep(state: SetupUiState, viewModel: SetupViewModel) {
    val context = LocalContext.current
    Text(
        text = state.currentDevice.words(stringResource(R.string.background_body)).toString(),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onBackground
    )

    val (phantomState, phantomText) = when (state.phantom) {
        Setup.Phantom.NONE -> CheckState.OK to stringResource(R.string.phantom_not_needed)
        Setup.Phantom.OFF -> CheckState.OK to stringResource(R.string.phantom_off)
        Setup.Phantom.ADB -> CheckState.OK to stringResource(R.string.phantom_adb_confirmed)
        Setup.Phantom.ON -> CheckState.BAD to state.currentDevice.words(stringResource(R.string.phantom_on)).toString()
    }

    AirCard {
        AirStatusRow(
            title = stringResource(R.string.phantom_item),
            detail = phantomText,
            state = phantomState
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        AirStatusRow(
            title = stringResource(R.string.battery_item),
            detail = stringResource(if (state.batteryUnrestricted) R.string.battery_off else R.string.battery_on),
            state = if (state.batteryUnrestricted) CheckState.OK else CheckState.WARN
        )
    }

    if (state.phantom == Setup.Phantom.ON) {
        if (Build.VERSION.SDK_INT >= 33) {
            if (!state.developerOptionsEnabled) {
                Text(stringResource(R.string.phantom_how_devoptions), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(
                    onClick = { openSettingsAction(context, Settings.ACTION_DEVICE_INFO_SETTINGS) },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(R.string.phantom_open_about))
                }
            } else {
                Text(stringResource(R.string.phantom_how_settings), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(
                    onClick = { openSettingsAction(context, Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS) },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(R.string.phantom_open_devoptions))
                }
            }
            Text(
                stringResource(R.string.phantom_how_adb_fallback),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Text(stringResource(R.string.phantom_how_adb), style = MaterialTheme.typography.bodyMedium)
        }

        if (state.isXiaomiFamily) {
            Text(
                text = stringResource(R.string.phantom_adb_xiaomi),
                style = MaterialTheme.typography.bodyMedium,
                color = StatusWarn
            )
        }

        AirTerminalBlock(Setup.PHANTOM_ADB_COMMANDS)

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = { viewModel.copyAdbCommands() },
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("phantom_copy_button")
            ) {
                Text(stringResource(if (state.adbCopied) R.string.phantom_copied else R.string.phantom_copy))
            }
            Button(
                onClick = { viewModel.markPhantomAdbDone() },
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("phantom_done_button")
            ) {
                Text(stringResource(R.string.phantom_did_adb))
            }
        }

        Text(
            text = state.currentDevice.words(stringResource(R.string.phantom_adb_note)).toString(),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (!state.batteryUnrestricted) {
        OutlinedButton(
            onClick = {
                try {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                } catch (_: RuntimeException) {
                    openSettingsAction(context, Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                }
            },
            modifier = Modifier
                .defaultMinSize(minHeight = 48.dp)
                .testTag("battery_allow_button")
        ) {
            Text(stringResource(R.string.battery_allow))
        }
    }

    if (state.showVendorHint) {
        Text(
            text = stringResource(R.string.vendor_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FirmwareStep(
    state: SetupUiState,
    onPickLocalIpsw: () -> Unit,
    onRequestStartDownload: () -> Unit,
    viewModel: SetupViewModel
) {
    if (state.hasFirmware) {
        AirCard {
            AirStatusRow(
                title = stringResource(R.string.firmware_title),
                detail = stringResource(R.string.firmware_installed),
                state = CheckState.OK
            )
        }
        return
    }

    val totalFormatted = Setup.bytes(state.downloadTotalBytes)
    Text(
        text = stringResource(
            R.string.firmware_body,
            state.currentDevice.version,
            state.currentDevice.build,
            state.currentDevice.name,
            totalFormatted,
            state.currentDevice.system
        ),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onBackground
    )

    if (state.localRunning) {
        val permille = if (state.installingRunning) {
            ((state.installDoneBytes * 1000L) / state.installTotalBytes).toInt().coerceIn(0, 1000)
        } else 0
        AirCard(title = stringResource(R.string.local_install)) {
            LinearProgressIndicator(
                progress = { permille / 1000f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(CircleShape)
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (state.installingRunning) "${state.installStepText} · ${permille / 10} %" else "",
                style = MaterialTheme.typography.titleMedium
            )
            if (state.installingRunning && state.installDetailText.isNotEmpty()) {
                Text(
                    text = state.installDetailText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = { viewModel.pauseDownloadOrLocal() },
                modifier = Modifier.defaultMinSize(minHeight = 48.dp)
            ) {
                Text(stringResource(R.string.local_cancel))
            }
        }
        return
    }

    if (!state.downloadRunning && state.installPhase == FirmwareInstall.Phase.FAILED && !state.installError.isNullOrEmpty()) {
        AirCard {
            Text(
                text = state.installError,
                style = MaterialTheme.typography.bodyMedium,
                color = StatusError
            )
        }
    }

    if (!state.downloadRunning && !state.downloaded && state.downloadHaveBytes == 0L && state.storageOkForLocal) {
        AirCard {
            OutlinedButton(
                onClick = onPickLocalIpsw,
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("open_local_ipsw_button")
            ) {
                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.local_open))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.local_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    if (state.downloaded) {
        AirCard {
            AirStatusRow(
                title = stringResource(R.string.firmware_title),
                detail = stringResource(R.string.firmware_downloaded),
                state = CheckState.OK
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.install_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            if (state.installingRunning || state.downloadRunning) {
                val permille = if (state.installingRunning) {
                    ((state.installDoneBytes * 1000L) / state.installTotalBytes).toInt().coerceIn(0, 1000)
                } else 0
                LinearProgressIndicator(
                    progress = { permille / 1000f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(CircleShape)
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (state.installingRunning) "${state.installStepText} · ${permille / 10} %" else "",
                    style = MaterialTheme.typography.titleMedium
                )
                if (state.installingRunning) {
                    Text(
                        text = state.installDetailText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onRequestStartDownload,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("install_firmware_button")
                    ) {
                        Text(stringResource(R.string.install_start))
                    }
                    OutlinedButton(
                        onClick = { viewModel.deleteDownloadedArchives() },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(stringResource(R.string.firmware_delete))
                    }
                }
            }
        }
        return
    }

    if (!state.downloadRunning && state.meteredNetwork) {
        Text(
            text = stringResource(R.string.firmware_metered, totalFormatted),
            style = MaterialTheme.typography.bodyMedium,
            color = StatusWarn
        )
    }

    val done = if (state.downloadRunning) state.downloadDoneBytes else state.downloadHaveBytes
    val fraction = (done.toFloat() / state.downloadTotalBytes.toFloat()).coerceIn(0f, 1f)
    val detailAndColor: Pair<String, androidx.compose.ui.graphics.Color> = when (state.downloadPhase) {
        FirmwareDownload.Phase.CONNECTING ->
            stringResource(R.string.firmware_connecting) to MaterialTheme.colorScheme.onSurfaceVariant
        FirmwareDownload.Phase.DOWNLOADING -> {
            val txt = if (state.downloadSpeed > 0.0) {
                val eta = Setup.duration(
                    LocalContext.current,
                    ((state.downloadTotalBytes - done) / state.downloadSpeed).toLong()
                )
                stringResource(R.string.firmware_speed, Setup.bytes(state.downloadSpeed.toLong()), eta)
            } else {
                ""
            }
            txt to MaterialTheme.colorScheme.onSurfaceVariant
        }
        FirmwareDownload.Phase.WAITING ->
            stringResource(R.string.firmware_waiting, state.downloadRetryIn) to StatusWarn
        FirmwareDownload.Phase.VERIFYING ->
            stringResource(R.string.firmware_verifying) to MaterialTheme.colorScheme.onSurfaceVariant
        FirmwareDownload.Phase.PAUSED ->
            stringResource(R.string.firmware_paused) to MaterialTheme.colorScheme.onSurfaceVariant
        FirmwareDownload.Phase.FAILED -> {
            val errMsg = if (state.downloadNoSpace) {
                stringResource(R.string.firmware_no_space)
            } else {
                state.downloadError ?: ""
            }
            stringResource(R.string.firmware_error, errMsg) to StatusError
        }
        else -> "" to MaterialTheme.colorScheme.onSurfaceVariant
    }

    AirCard {
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape)
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = stringResource(R.string.firmware_progress, Setup.bytes(done), totalFormatted),
            style = MaterialTheme.typography.titleMedium
        )
        if (detailAndColor.first.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = detailAndColor.first,
                style = MaterialTheme.typography.bodySmall,
                color = detailAndColor.second
            )
        }
        Spacer(Modifier.height(12.dp))
        if (state.downloadRunning) {
            OutlinedButton(
                onClick = { viewModel.pauseDownloadOrLocal() },
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("firmware_pause_button")
            ) {
                Text(stringResource(R.string.firmware_pause))
            }
        } else {
            val started = state.downloadHaveBytes > 0L
            if (!state.storageOkForDownload) {
                Text(
                    text = stringResource(R.string.device_storage_low, state.freeStorageStr, state.neededStorageStr),
                    style = MaterialTheme.typography.bodyMedium,
                    color = StatusError
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { viewModel.refresh() },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(R.string.retry))
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onRequestStartDownload,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("firmware_download_button")
                    ) {
                        Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(if (started) R.string.firmware_resume else R.string.firmware_download))
                    }
                    if (started) {
                        OutlinedButton(
                            onClick = { viewModel.requestCancelDownloadDialog(true) },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text(stringResource(R.string.firmware_cancel), color = StatusError)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeStep(state: SetupUiState) {
    val cpu = state.gpuOutcome == Gpu.Probe.NO_HOST || state.gpuOutcome == Gpu.Probe.REFUSED || !state.gpuSupportsHost
    AirCard(highlighted = true) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bolt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    text = state.currentDevice.words(stringResource(R.string.notice_banner_title)).toString(),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = state.currentDevice.words(stringResource(R.string.notice_banner_body)).toString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (state.soldMemoryGb < 8) {
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(10.dp))
            AirStatusRow(
                title = stringResource(R.string.device_memory),
                detail = state.currentDevice.words(
                    stringResource(R.string.notice_memory, "${state.soldMemoryGb} GB")
                ).toString(),
                state = CheckState.OK
            )
        }
        if (cpu) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(6.dp))
            AirStatusRow(
                title = stringResource(R.string.gpu_title),
                detail = state.currentDevice.words(stringResource(R.string.notice_cpu)).toString(),
                state = CheckState.WARN
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.notice_expected),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (state.gpuSupportsHost && state.gpuOutcome == null && state.currentDevice.ios()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
            Text(
                text = stringResource(R.string.gpu_checking),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FirstBootStep(state: SetupUiState) {
    val isMac = state.currentDevice == Device.MAC
    Text(
        text = state.currentDevice.words(
            stringResource(if (isMac) R.string.first_boot_body_mac else R.string.first_boot_body)
        ).toString(),
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onBackground
    )

    state.airSettings?.let { air ->
        AirCard(
            title = stringResource(R.string.air_section_title),
            icon = Icons.Rounded.Memory
        ) {
            Text(
                text = stringResource(R.string.air_section_subtitle, "${state.soldMemoryGb} GB"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "${if (air.refreshCapHz == 0) "Auto Hz" else "${air.refreshCapHz} Hz"} · " +
                    "${if (air.displayScale < 0) "Auto scale" else "${air.displayScale}×"} · " +
                    "${air.downloadConnections} streams" +
                    if (air.autoCleanArchives) " · Auto-purge enabled" else "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }

    if (!state.hasFirmware) {
        Text(
            text = state.currentDevice.words(stringResource(R.string.first_boot_no_firmware)).toString(),
            style = MaterialTheme.typography.bodyMedium,
            color = StatusError
        )
    }
}

private fun openSettingsAction(context: android.content.Context, action: String) {
    try {
        context.startActivity(Intent(action))
    } catch (_: RuntimeException) {
        context.startActivity(Intent(Settings.ACTION_SETTINGS))
    }
}
