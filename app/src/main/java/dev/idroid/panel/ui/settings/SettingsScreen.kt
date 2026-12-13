// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel.ui.settings

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.DisplaySettings
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Feedback
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import dev.idroid.panel.AppCrashes
import dev.idroid.panel.BootDiagnostics
import dev.idroid.panel.Device
import dev.idroid.panel.DownloadService
import dev.idroid.panel.Gpu
import dev.idroid.panel.GuestClipboard
import dev.idroid.panel.GuestQuickActions
import dev.idroid.panel.InstallActivity
import dev.idroid.panel.Installer
import dev.idroid.panel.LogShare
import dev.idroid.panel.MainActivity
import dev.idroid.panel.NetworkCheck
import dev.idroid.panel.NetworkCheckDialogState
import dev.idroid.panel.PhoneDisplay
import dev.idroid.panel.R
import dev.idroid.panel.RamTier
import dev.idroid.panel.Setup
import dev.idroid.panel.UpdateCheck
import dev.idroid.panel.WindowBrightness
import dev.idroid.panel.ui.components.AirCard
import dev.idroid.panel.ui.components.AirChoiceDialog
import dev.idroid.panel.ui.components.AirMetricBar
import dev.idroid.panel.ui.components.AirNavRow
import dev.idroid.panel.ui.components.AirSwitchRow
import dev.idroid.panel.ui.components.AirTerminalBlock
import dev.idroid.panel.ui.panel.InstallHistoryDialog
import dev.idroid.panel.ui.panel.UpdateOfferDialog
import dev.idroid.panel.ui.theme.JetBrainsMono
import dev.idroid.panel.ui.theme.StatusError
import dev.idroid.panel.ui.theme.StatusOk
import dev.idroid.panel.ui.theme.StatusWarn
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

private const val SITE_URL = "https://idroid.run"
private const val SOURCE_URL = "https://github.com/${UpdateCheck.REPO}"

@Serializable
sealed interface SettingsRoute {
    @Serializable
    data object Main : SettingsRoute

    @Serializable
    data object About : SettingsRoute

    @Serializable
    data object Licenses : SettingsRoute

    @Serializable
    data class LicenseText(val asset: String) : SettingsRoute
}

private enum class ActiveChoiceDialog {
    PHONE_POINTS, PHONE_SCALE, REFRESH_MODE, TURNIP_MODE, CLIPBOARD_MENU
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onFinishActivity: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()

    val networkState by NetworkCheck.state.collectAsStateWithLifecycle()
    val historyOpen by Installer.historyVisible.collectAsStateWithLifecycle()

    var switchConfirmTarget by remember { mutableStateOf<Device?>(null) }
    var activeChoice by remember { mutableStateOf<ActiveChoiceDialog?>(null) }
    var diagnosticsOpen by remember { mutableStateOf(false) }

    val pickIpaLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            InstallActivity.launchSelected(context, uris)
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshStorageAndRam()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val routeName = backStackEntry?.destination?.route ?: ""
    val topTitle = when {
        routeName.contains("About") -> stringResource(R.string.settings_about)
        routeName.contains("LicenseText") -> {
            val asset = backStackEntry?.arguments?.getString("asset") ?: "LICENSE"
            stringResource(if (asset == "LICENSE") R.string.licenses_gpl else R.string.licenses_notices)
        }
        routeName.contains("Licenses") -> stringResource(R.string.settings_licenses)
        else -> stringResource(R.string.settings_title)
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (!navController.popBackStack()) {
                                onFinishActivity()
                            }
                        },
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .testTag("settings_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                title = {
                    Text(
                        text = topTitle,
                        style = MaterialTheme.typography.headlineMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            NavHost(
                navController = navController,
                startDestination = SettingsRoute.Main,
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
            ) {
                composable<SettingsRoute.Main> {
                    SettingsMainPage(
                        state = state,
                        onCheckUpdate = { viewModel.checkUpdate() },
                        onApplyTier = { viewModel.applyTier(it) },
                        onSetConnections = { count ->
                            viewModel.updateAir { it.copy(downloadConnections = count) }
                        },
                        onToggleAutoClean = { enabled ->
                            viewModel.updateAir { it.copy(autoCleanArchives = enabled) }
                        },
                        onToggleStaticSplash = { enabled ->
                            viewModel.updateAir { it.copy(staticBootSplash = enabled) }
                        },
                        onToggleFlatWatch = { enabled ->
                            viewModel.updateAir { it.copy(flatWatchCase = enabled) }
                        },
                        onToggleLowMemCam = { enabled ->
                            viewModel.updateAir { it.copy(cameraLowMemReuse = enabled) }
                        },
                        onTrimMemory = {
                            viewModel.trimMemoryNow {
                                Toast.makeText(context, R.string.air_trimmed_toast, Toast.LENGTH_SHORT).show()
                            }
                        },
                        onResetAir = { viewModel.resetToRecommended() },
                        onCleanStorage = {
                            viewModel.cleanStorageNow { freed ->
                                val msg = if (freed > 0L) {
                                    context.getString(R.string.storage_clean_done, Setup.bytes(freed))
                                } else {
                                    context.getString(R.string.storage_nothing_to_clean)
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                            }
                        },
                        onRequestSwitchDevice = { target ->
                            if (DownloadService.running()) {
                                Toast.makeText(context, R.string.settings_device_busy, Toast.LENGTH_LONG).show()
                            } else {
                                switchConfirmTarget = target
                            }
                        },
                        onPickIpa = {
                            try {
                                pickIpaLauncher.launch(arrayOf("*/*"))
                            } catch (_: Exception) {
                                Toast.makeText(context, R.string.ipa_no_picker, Toast.LENGTH_LONG).show()
                            }
                        },
                        onOpenIpaHistory = {
                            Installer.recover(context)
                            Installer.showHistory()
                        },
                        onOpenNetworkCheck = { NetworkCheck.openDialog(context, state.currentDevice) },
                        onTogglePip = { viewModel.setPipEnabled(it) },
                        onToggleNavBar = { viewModel.setNavBarKept(it) },
                        onToggleWatchCharger = { viewModel.setWatchOnCharger(it) },
                        onOpenPhoneWidth = { activeChoice = ActiveChoiceDialog.PHONE_POINTS },
                        onOpenPhoneQuality = { activeChoice = ActiveChoiceDialog.PHONE_SCALE },
                        onToggleFollowBrightness = { follow ->
                            viewModel.setFollowBrightness(follow)
                            activity?.window?.let {
                                WindowBrightness.apply(it, follow, state.brightnessPercent)
                            }
                        },
                        onBrightnessChange = { pct ->
                            viewModel.setBrightnessPercent(pct)
                            activity?.window?.let {
                                WindowBrightness.apply(it, false, pct)
                            }
                        },
                        onOpenRefreshMode = { activeChoice = ActiveChoiceDialog.REFRESH_MODE },
                        onOpenTurnipMode = { activeChoice = ActiveChoiceDialog.TURNIP_MODE },
                        onOpenGuestQuickActions = {
                            context.startActivity(
                                Intent(context, MainActivity::class.java)
                                    .setAction(GuestQuickActions.ACTION)
                                    .addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                                    )
                            )
                        },
                        onToggleQuickButton = { viewModel.setQuickButtonEnabled(it) },
                        onOpenClipboardMenu = { activeChoice = ActiveChoiceDialog.CLIPBOARD_MENU },
                        onOpenFeedback = { UpdateCheck.open(context, "$SOURCE_URL/issues/new/choose") },
                        onShareLogs = {
                            viewModel.collectLogs { zip ->
                                activity?.let { LogShare.share(it, zip) }
                            }
                        },
                        onOpenDiagnostics = { diagnosticsOpen = true },
                        onOpenExitReport = { viewModel.openExitReport() },
                        onOpenCrashes = { viewModel.openCrashes() },
                        onOpenAbout = { navController.navigate(SettingsRoute.About) },
                        onOpenLicenses = { navController.navigate(SettingsRoute.Licenses) }
                    )
                }

                composable<SettingsRoute.About> {
                    SettingsAboutPage(version = UpdateCheck.currentVersion(context))
                }

                composable<SettingsRoute.Licenses> {
                    SettingsLicensesPage(
                        hasNotices = viewModel.hasAsset("NOTICES.txt"),
                        onOpenAsset = { asset -> navController.navigate(SettingsRoute.LicenseText(asset)) }
                    )
                }

                composable<SettingsRoute.LicenseText> { entry ->
                    val route = entry.toRoute<SettingsRoute.LicenseText>()
                    val text = remember(route.asset) { viewModel.readReflowedAsset(route.asset) }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMono),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }

    // ---- Dialogs & Overlays ----

    state.manualUpdateOffer?.let { release ->
        UpdateOfferDialog(
            release = release,
            onDownload = {
                viewModel.dismissManualUpdateOffer()
                UpdateCheck.open(context, release.download)
            },
            onOpenPage = {
                viewModel.dismissManualUpdateOffer()
                UpdateCheck.open(context, release.page)
            },
            onLater = { viewModel.dismissManualUpdateOffer() },
            onSkip = null,
            onDismiss = { viewModel.dismissManualUpdateOffer() }
        )
    }

    switchConfirmTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { switchConfirmTarget = null },
            title = { Text(stringResource(R.string.settings_device_switch, target.displayName)) },
            text = { Text(stringResource(R.string.settings_device_switch_detail, state.currentDevice.displayName)) },
            confirmButton = {
                Button(
                    onClick = {
                        switchConfirmTarget = null
                        viewModel.switchDevice(target) {
                            context.startActivity(
                                Intent(context, MainActivity::class.java).addFlags(
                                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                                )
                            )
                            onFinishActivity()
                        }
                    },
                    modifier = Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("confirm_switch_device")
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { switchConfirmTarget = null },
                    modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }

    when (activeChoice) {
        ActiveChoiceDialog.PHONE_POINTS -> {
            val widths = PhoneDisplay.WIDTHS.toList()
            val selectedIdx = widths.indexOf(state.air.displayWidthPt).coerceAtLeast(0)
            AirChoiceDialog(
                title = stringResource(R.string.phone_zoom),
                options = widths.map { w -> stringResource(R.string.phone_points, w) to "" },
                selectedIndex = selectedIdx,
                onSelect = { idx -> viewModel.setPhoneDisplay(points = widths[idx], scale = null) },
                onDismiss = { activeChoice = null }
            )
        }
        ActiveChoiceDialog.PHONE_SCALE -> {
            val scales = listOf(2, 3, PhoneDisplay.AUTO)
            val selectedIdx = scales.indexOf(state.air.displayScale).coerceAtLeast(0)
            AirChoiceDialog(
                title = stringResource(R.string.phone_quality),
                options = scales.map { sc ->
                    val disp = PhoneDisplay(state.air.displayWidthPt, sc)
                    val label = if (sc == PhoneDisplay.AUTO) {
                        stringResource(R.string.phone_quality_auto)
                    } else {
                        "${disp.scale}× · ${disp.mode()}"
                    }
                    label to ""
                },
                selectedIndex = selectedIdx,
                onSelect = { idx -> viewModel.setPhoneDisplay(points = null, scale = scales[idx]) },
                onDismiss = { activeChoice = null }
            )
        }
        ActiveChoiceDialog.REFRESH_MODE -> {
            val modes = Gpu.RefreshMode.entries
            val selectedIdx = modes.indexOf(state.refreshMode).coerceAtLeast(0)
            AirChoiceDialog(
                title = stringResource(R.string.settings_refresh),
                options = modes.map { m -> stringResource(m.label) to stringResource(m.detail) },
                selectedIndex = selectedIdx,
                onSelect = { idx -> viewModel.setRefreshMode(modes[idx]) },
                onDismiss = { activeChoice = null }
            )
        }
        ActiveChoiceDialog.TURNIP_MODE -> {
            val modes = Gpu.TurnipMode.entries
            val selectedIdx = modes.indexOf(state.turnipMode).coerceAtLeast(0)
            AirChoiceDialog(
                title = stringResource(R.string.settings_turnip_mode),
                options = modes.map { m -> stringResource(m.label) to "" },
                selectedIndex = selectedIdx,
                onSelect = { idx -> viewModel.setTurnipMode(modes[idx]) },
                onDismiss = { activeChoice = null }
            )
        }
        ActiveChoiceDialog.CLIPBOARD_MENU -> {
            val hasClipHelper = remember(context) { GuestClipboard.hasHelper(context) }
            val items = buildList {
                add(stringResource(R.string.clip_send) to "")
                add(stringResource(R.string.clip_get) to "")
                if (hasClipHelper) add(stringResource(R.string.clip_install) to "")
            }
            AirChoiceDialog(
                title = stringResource(R.string.clip_title),
                options = items,
                selectedIndex = -1,
                onSelect = { idx ->
                    when (idx) {
                        0 -> activity?.let { GuestClipboard.copy(it, toGuest = true) }
                        1 -> activity?.let { GuestClipboard.copy(it, toGuest = false) }
                        2 -> Installer.installClip(context)
                    }
                },
                onDismiss = { activeChoice = null }
            )
        }
        null -> {}
    }

    when (val ns = networkState) {
        NetworkCheckDialogState.Hidden -> {}
        is NetworkCheckDialogState.ConfirmRun -> {
            AlertDialog(
                onDismissRequest = { NetworkCheck.dismiss() },
                title = { Text(stringResource(R.string.net_check)) },
                text = { Text(ns.message) },
                confirmButton = {
                    Button(
                        onClick = { NetworkCheck.startCheck(context, ns.device) },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(stringResource(R.string.net_run))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { NetworkCheck.dismiss() },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            )
        }
        is NetworkCheckDialogState.InProgress -> {
            AlertDialog(
                onDismissRequest = { NetworkCheck.dismiss() },
                title = { Text(stringResource(R.string.net_check)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(ns.message, style = MaterialTheme.typography.bodyMedium)
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { NetworkCheck.dismiss() },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(stringResource(android.R.string.cancel))
                    }
                }
            )
        }
        is NetworkCheckDialogState.Info -> {
            AlertDialog(
                onDismissRequest = { NetworkCheck.dismiss() },
                title = { Text(stringResource(R.string.net_check)) },
                text = { Text(ns.message) },
                confirmButton = {
                    TextButton(
                        onClick = { NetworkCheck.dismiss() },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }
    }

    if (historyOpen) {
        InstallHistoryDialog(onDismiss = { Installer.hideHistory() })
    }

    if (diagnosticsOpen) {
        DiagnosticsDialog(onDismiss = { diagnosticsOpen = false })
    }

    when (val es = state.exitState) {
        ExitDialogState.Hidden -> {}
        ExitDialogState.Empty -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissExitReport() },
                title = { Text(stringResource(R.string.exit_title)) },
                text = { Text(stringResource(R.string.exit_empty)) },
                confirmButton = {
                    TextButton(onClick = { viewModel.dismissExitReport() }) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }
        is ExitDialogState.Loaded -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissExitReport() },
                title = { Text(stringResource(R.string.exit_title)) },
                text = { Text(es.saved.summary, style = MaterialTheme.typography.bodyMedium) },
                confirmButton = {
                    Button(
                        onClick = {
                            activity?.let { LogShare.shareSummary(it, es.saved.summary) }
                            viewModel.dismissExitReport()
                        },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(stringResource(R.string.exit_share))
                    }
                },
                dismissButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = { viewModel.clearExitReport(es.saved.id) },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text(stringResource(R.string.exit_clear))
                        }
                        TextButton(
                            onClick = { viewModel.dismissExitReport() },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text(stringResource(android.R.string.ok))
                        }
                    }
                }
            )
        }
    }

    when (val cs = state.crashesState) {
        CrashesDialogState.Hidden -> {}
        CrashesDialogState.Loading -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissCrashes() },
                title = { Text(stringResource(R.string.crashes_title)) },
                text = { Text(stringResource(R.string.crashes_reading)) },
                confirmButton = {
                    TextButton(onClick = { viewModel.dismissCrashes() }) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }
        CrashesDialogState.Error -> {
            AlertDialog(
                onDismissRequest = { viewModel.dismissCrashes() },
                title = { Text(stringResource(R.string.crashes_title)) },
                text = { Text(stringResource(R.string.crashes_failed)) },
                confirmButton = {
                    TextButton(onClick = { viewModel.dismissCrashes() }) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }
        is CrashesDialogState.Loaded -> {
            val body = remember(cs.entries) {
                val sb = StringBuilder(
                    context.getString(R.string.crashes_scope, AppCrashes.GROUPS, AppCrashes.LIMIT / 1024)
                )
                if (cs.entries.isEmpty()) {
                    sb.append("\n\n").append(context.getString(R.string.crashes_empty))
                } else {
                    for (entry in cs.entries) {
                        sb.append("\n\n").append(
                            context.getString(
                                if (entry.extension) R.string.crashes_extension else R.string.crashes_app,
                                entry.process,
                                entry.signal,
                                entry.count
                            )
                        )
                    }
                }
                sb.toString()
            }
            AlertDialog(
                onDismissRequest = { viewModel.dismissCrashes() },
                title = { Text(stringResource(R.string.crashes_title)) },
                text = {
                    Box(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        Text(body, style = MaterialTheme.typography.bodyMedium)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { viewModel.dismissCrashes() }) {
                        Text(stringResource(android.R.string.ok))
                    }
                }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsMainPage(
    state: SettingsUiState,
    onCheckUpdate: () -> Unit,
    onApplyTier: (RamTier) -> Unit,
    onSetConnections: (Int) -> Unit,
    onToggleAutoClean: (Boolean) -> Unit,
    onToggleStaticSplash: (Boolean) -> Unit,
    onToggleFlatWatch: (Boolean) -> Unit,
    onToggleLowMemCam: (Boolean) -> Unit,
    onTrimMemory: () -> Unit,
    onResetAir: () -> Unit,
    onCleanStorage: () -> Unit,
    onRequestSwitchDevice: (Device) -> Unit,
    onPickIpa: () -> Unit,
    onOpenIpaHistory: () -> Unit,
    onOpenNetworkCheck: () -> Unit,
    onTogglePip: (Boolean) -> Unit,
    onToggleNavBar: (Boolean) -> Unit,
    onToggleWatchCharger: (Boolean) -> Unit,
    onOpenPhoneWidth: () -> Unit,
    onOpenPhoneQuality: () -> Unit,
    onToggleFollowBrightness: (Boolean) -> Unit,
    onBrightnessChange: (Int) -> Unit,
    onOpenRefreshMode: () -> Unit,
    onOpenTurnipMode: () -> Unit,
    onOpenGuestQuickActions: () -> Unit,
    onToggleQuickButton: (Boolean) -> Unit,
    onOpenClipboardMenu: () -> Unit,
    onOpenFeedback: () -> Unit,
    onShareLogs: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenExitReport: () -> Unit,
    onOpenCrashes: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenLicenses: () -> Unit
) {
    val context = LocalContext.current
    val version = remember(context) { UpdateCheck.currentVersion(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. Update Card
        AirCard {
            val updateSubtitle = state.updateStatusText ?: stringResource(R.string.settings_version, version)
            AirNavRow(
                title = stringResource(R.string.settings_update),
                subtitle = updateSubtitle,
                icon = Icons.Rounded.SystemUpdate,
                tag = "settings_update_row",
                onClick = onCheckUpdate
            )
            if (state.updateStatusIsError || state.updateStatusIsOk) {
                Text(
                    text = updateSubtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (state.updateStatusIsError) StatusError else StatusOk,
                    modifier = Modifier.padding(start = 44.dp, bottom = 4.dp)
                )
            }
        }

        // 2. Air Performance & Memory (highlighted signature feature)
        val detectedBytes = Setup.bytes(state.totalRamMiB shl 20)
        AirCard(
            title = stringResource(R.string.air_section_title),
            subtitle = stringResource(R.string.air_section_subtitle, detectedBytes),
            icon = Icons.Rounded.Speed,
            highlighted = true
        ) {
            Text(
                text = stringResource(R.string.air_tier_label),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                TierChip(
                    label = stringResource(R.string.air_tier_2gb),
                    selected = state.air.activeTier == RamTier.ULTRA_LOW_2GB,
                    tag = "tier_chip_2gb",
                    onClick = { onApplyTier(RamTier.ULTRA_LOW_2GB) }
                )
                TierChip(
                    label = stringResource(R.string.air_tier_4gb),
                    selected = state.air.activeTier == RamTier.LOW_4GB,
                    tag = "tier_chip_4gb",
                    onClick = { onApplyTier(RamTier.LOW_4GB) }
                )
                TierChip(
                    label = stringResource(R.string.air_tier_standard),
                    selected = state.air.activeTier == RamTier.STANDARD,
                    tag = "tier_chip_standard",
                    onClick = { onApplyTier(RamTier.STANDARD) }
                )
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(Modifier.height(10.dp))

            Text(
                text = stringResource(R.string.air_download_streams),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.air_download_streams_detail, state.air.downloadConnections),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Slider(
                value = state.air.downloadConnections.toFloat(),
                onValueChange = { onSetConnections(it.roundToInt().coerceIn(1, 6)) },
                valueRange = 1f..6f,
                steps = 4,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("air_connections_slider")
            )

            AirSwitchRow(
                title = stringResource(R.string.air_auto_clean),
                subtitle = stringResource(R.string.air_auto_clean_detail),
                checked = state.air.autoCleanArchives,
                icon = Icons.Rounded.DeleteSweep,
                tag = "switch_auto_clean",
                onCheckedChange = onToggleAutoClean
            )
            AirSwitchRow(
                title = stringResource(R.string.air_static_splash),
                subtitle = stringResource(R.string.air_static_splash_detail),
                checked = state.air.staticBootSplash,
                icon = Icons.Rounded.Bolt,
                tag = "switch_static_splash",
                onCheckedChange = onToggleStaticSplash
            )
            AirSwitchRow(
                title = stringResource(R.string.air_flat_watch_case),
                subtitle = stringResource(R.string.air_flat_watch_case_detail),
                checked = state.air.flatWatchCase,
                tag = "switch_flat_watch",
                onCheckedChange = onToggleFlatWatch
            )
            AirSwitchRow(
                title = stringResource(R.string.air_low_mem_camera),
                subtitle = stringResource(R.string.air_low_mem_camera_detail),
                checked = state.air.cameraLowMemReuse,
                tag = "switch_low_mem_camera",
                onCheckedChange = onToggleLowMemCam
            )

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            AirNavRow(
                title = stringResource(R.string.air_trim_memory),
                subtitle = stringResource(R.string.air_trim_memory_detail, state.freeRamMiB),
                icon = Icons.Rounded.Memory,
                tag = "trim_memory_row",
                onClick = onTrimMemory
            )
            if (state.air.hasManualOverrides || state.air.activeTier != state.air.detectedTier) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = onResetAir,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("reset_air_defaults_button")
                ) {
                    Icon(Icons.Rounded.RestartAlt, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.air_reset_auto))
                }
            }
        }

        // 3. Storage & Cache Cleaner
        AirCard(
            title = stringResource(R.string.storage_section_title),
            subtitle = stringResource(
                R.string.storage_total_used,
                Setup.bytes(state.storage.totalAppBytes),
                Setup.bytes(state.storage.freeDeviceBytes)
            ),
            icon = Icons.Rounded.Storage
        ) {
            val denom = maxOf(1L, state.storage.totalAppBytes).toFloat()
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AirMetricBar(
                    label = stringResource(R.string.storage_archives),
                    valueText = Setup.bytes(state.storage.archivesBytes),
                    fraction = state.storage.archivesBytes / denom,
                    color = StatusWarn
                )
                AirMetricBar(
                    label = stringResource(R.string.storage_rootfs),
                    valueText = Setup.bytes(state.storage.rootfsBytes),
                    fraction = state.storage.rootfsBytes / denom,
                    color = MaterialTheme.colorScheme.primary
                )
                AirMetricBar(
                    label = stringResource(R.string.storage_caches),
                    valueText = Setup.bytes(state.storage.cachesAndLogsBytes),
                    fraction = state.storage.cachesAndLogsBytes / denom,
                    color = MaterialTheme.colorScheme.secondary
                )
                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = onCleanStorage,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("clean_storage_button")
                ) {
                    Icon(Icons.Rounded.CleaningServices, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.storage_clean_now))
                }
            }
        }

        // 4. Guest Device Switcher
        AirCard(
            title = stringResource(R.string.settings_device),
            icon = Icons.Rounded.Devices
        ) {
            Device.listed().forEach { d ->
                val isCurrent = d == state.currentDevice
                val detail = "${d.system} ${d.version}" +
                    if (isCurrent) " · ${stringResource(R.string.settings_device_current)}" else ""
                AirNavRow(
                    title = d.displayName,
                    subtitle = detail,
                    tag = "device_row_${d.name.lowercase()}",
                    onClick = { if (!isCurrent) onRequestSwitchDevice(d) }
                )
            }
        }

        // 5. Guest Apps & Network Tools
        if (state.currentDevice.ios() || state.currentDevice == Device.PHONE || state.currentDevice == Device.WATCH) {
            AirCard(
                title = state.currentDevice.displayName,
                icon = Icons.Rounded.PhoneIphone
            ) {
                if (state.currentDevice.ios()) {
                    AirNavRow(
                        title = stringResource(R.string.ipa_pick),
                        subtitle = stringResource(R.string.ipa_pick_detail, state.currentDevice.system),
                        icon = Icons.Rounded.InstallMobile,
                        tag = "ipa_pick_row",
                        onClick = onPickIpa
                    )
                    AirNavRow(
                        title = stringResource(R.string.ipa_history),
                        subtitle = stringResource(R.string.ipa_history_detail),
                        icon = Icons.Rounded.History,
                        tag = "ipa_history_row",
                        onClick = onOpenIpaHistory
                    )
                    AirNavRow(
                        title = stringResource(R.string.net_check),
                        subtitle = stringResource(R.string.net_check_detail),
                        icon = Icons.Rounded.NetworkCheck,
                        tag = "net_check_row",
                        onClick = onOpenNetworkCheck
                    )
                }
                if (state.currentDevice == Device.PHONE && state.hasPip) {
                    AirSwitchRow(
                        title = stringResource(R.string.settings_pip),
                        subtitle = stringResource(
                            if (state.pipEnabled) R.string.settings_pip_on else R.string.settings_pip_off,
                            state.currentDevice.words(state.currentDevice.kind)
                        ),
                        checked = state.pipEnabled,
                        tag = "switch_pip",
                        onCheckedChange = onTogglePip
                    )
                }
                if (state.currentDevice == Device.PHONE && Build.VERSION.SDK_INT >= 30) {
                    AirSwitchRow(
                        title = stringResource(R.string.settings_nav_bar),
                        subtitle = stringResource(
                            if (state.navBarKept) R.string.settings_nav_bar_on else R.string.settings_nav_bar_off
                        ),
                        checked = state.navBarKept,
                        tag = "switch_nav_bar",
                        onCheckedChange = onToggleNavBar
                    )
                }
                if (state.currentDevice == Device.WATCH) {
                    AirSwitchRow(
                        title = stringResource(R.string.settings_watch_charger),
                        subtitle = stringResource(
                            if (state.watchOnCharger) R.string.settings_watch_charger_on else R.string.settings_watch_charger_off
                        ),
                        checked = state.watchOnCharger,
                        tag = "switch_watch_charger",
                        onCheckedChange = onToggleWatchCharger
                    )
                }
            }
        }

        // 6. Phone Display Scale & Points
        if (state.currentDevice == Device.PHONE) {
            val disp = remember(state.air.displayWidthPt, state.air.displayScale) {
                PhoneDisplay(state.air.displayWidthPt, state.air.displayScale)
            }
            val qualityText = if (disp.quality == PhoneDisplay.AUTO) {
                stringResource(R.string.phone_quality_auto)
            } else {
                "${disp.scale}× · ${disp.mode()}"
            }
            AirCard(
                title = stringResource(R.string.phone_display),
                subtitle = state.displayHint ?: stringResource(R.string.display_next_boot),
                icon = Icons.Rounded.DisplaySettings
            ) {
                AirNavRow(
                    title = stringResource(R.string.phone_zoom),
                    subtitle = stringResource(R.string.phone_points, disp.points),
                    tag = "phone_zoom_row",
                    onClick = onOpenPhoneWidth
                )
                AirNavRow(
                    title = stringResource(R.string.phone_quality),
                    subtitle = qualityText,
                    tag = "phone_quality_row",
                    onClick = onOpenPhoneQuality
                )
            }
        }

        // 7. Brightness, Refresh Rate & Turnip GPU
        AirCard(
            title = stringResource(R.string.panel_brightness),
            icon = Icons.Rounded.Brightness6
        ) {
            AirSwitchRow(
                title = stringResource(R.string.panel_brightness_follow),
                subtitle = "${state.brightnessPercent}%",
                checked = state.followSystemBrightness,
                tag = "switch_follow_brightness",
                onCheckedChange = onToggleFollowBrightness
            )
            Slider(
                value = state.brightnessPercent.toFloat(),
                enabled = !state.followSystemBrightness,
                onValueChange = { onBrightnessChange(it.roundToInt()) },
                valueRange = 4f..100f,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("brightness_slider")
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            AirNavRow(
                title = stringResource(R.string.settings_refresh),
                subtitle = stringResource(state.refreshMode.detail),
                icon = Icons.Rounded.Refresh,
                tag = "refresh_rate_row",
                onClick = onOpenRefreshMode
            )
            if (state.carriesTurnip) {
                AirNavRow(
                    title = stringResource(R.string.settings_turnip_mode),
                    subtitle = stringResource(R.string.settings_turnip_detail, stringResource(state.turnipMode.label)),
                    icon = Icons.Rounded.Tune,
                    tag = "turnip_mode_row",
                    onClick = onOpenTurnipMode
                )
            }
        }

        // 8. Phone Guest Quick Actions & Clipboard
        if (state.currentDevice == Device.PHONE) {
            AirCard {
                AirNavRow(
                    title = stringResource(R.string.nav_title),
                    subtitle = stringResource(R.string.nav_detail),
                    icon = Icons.Rounded.Tune,
                    tag = "guest_quick_actions_row",
                    onClick = onOpenGuestQuickActions
                )
                AirSwitchRow(
                    title = stringResource(R.string.nav_button),
                    subtitle = stringResource(R.string.nav_button_detail),
                    checked = state.quickButtonEnabled,
                    tag = "switch_quick_button",
                    onCheckedChange = onToggleQuickButton
                )
                AirNavRow(
                    title = stringResource(R.string.clip_title),
                    subtitle = stringResource(R.string.clip_detail),
                    icon = Icons.Rounded.ContentPaste,
                    tag = "clipboard_menu_row",
                    onClick = onOpenClipboardMenu
                )
            }
        }

        // 9. Diagnostics, Crashes & Logs
        AirCard {
            AirNavRow(
                title = stringResource(R.string.settings_feedback),
                subtitle = stringResource(R.string.settings_feedback_detail),
                icon = Icons.Rounded.Feedback,
                tag = "feedback_row",
                onClick = onOpenFeedback
            )
            AirNavRow(
                title = stringResource(R.string.settings_logs),
                subtitle = when {
                    state.collectingLogs -> stringResource(R.string.logs_collecting)
                    state.logsErrorText != null -> state.logsErrorText
                    else -> stringResource(R.string.settings_logs_detail)
                },
                icon = Icons.Rounded.Share,
                tag = "share_logs_row",
                onClick = onShareLogs
            )
            AirNavRow(
                title = stringResource(R.string.diag_title),
                icon = Icons.Rounded.BugReport,
                tag = "diagnostics_row",
                onClick = onOpenDiagnostics
            )
            AirNavRow(
                title = stringResource(R.string.exit_title),
                subtitle = stringResource(R.string.exit_detail),
                icon = Icons.Rounded.Description,
                tag = "exit_report_row",
                onClick = onOpenExitReport
            )
            if (state.currentDevice.ios()) {
                AirNavRow(
                    title = stringResource(R.string.crashes_title),
                    subtitle = stringResource(R.string.crashes_detail),
                    icon = Icons.Rounded.BugReport,
                    tag = "crashes_row",
                    onClick = onOpenCrashes
                )
            }
        }

        // 10. About & Licenses
        AirCard {
            AirNavRow(
                title = stringResource(R.string.settings_about),
                icon = Icons.Rounded.Info,
                tag = "about_row",
                onClick = onOpenAbout
            )
            AirNavRow(
                title = stringResource(R.string.settings_licenses),
                icon = Icons.Rounded.Description,
                tag = "licenses_row",
                onClick = onOpenLicenses
            )
        }

        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun TierChip(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        modifier = Modifier
            .defaultMinSize(minHeight = 40.dp)
            .testTag(tag)
    )
}

@Composable
private fun SettingsAboutPage(version: String) {
    val context = LocalContext.current
    val appIconBitmap = remember(context) {
        try {
            context.applicationInfo.loadIcon(context.packageManager).toBitmap().asImageBitmap()
        } catch (_: Exception) {
            null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
        ) {
            if (appIconBitmap != null) {
                Image(
                    bitmap = appIconBitmap,
                    contentDescription = stringResource(R.string.app_name),
                    modifier = Modifier
                        .size(84.dp)
                        .clip(CircleShape)
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.settings_version, version),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        Text(
            text = stringResource(R.string.about_body),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground
        )

        AirCard {
            AirNavRow(
                title = stringResource(R.string.about_site),
                subtitle = "idroid.run",
                onClick = { UpdateCheck.open(context, SITE_URL) }
            )
            AirNavRow(
                title = stringResource(R.string.about_source),
                subtitle = "github.com/${UpdateCheck.REPO}",
                onClick = { UpdateCheck.open(context, SOURCE_URL) }
            )
            AirNavRow(
                title = stringResource(R.string.about_releases),
                onClick = { UpdateCheck.open(context, "$SOURCE_URL/releases") }
            )
        }

        Text(
            text = stringResource(R.string.about_firmware),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = stringResource(R.string.about_trademark),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingsLicensesPage(
    hasNotices: Boolean,
    onOpenAsset: (String) -> Unit
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = stringResource(R.string.licenses_body),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground
        )

        AirCard {
            AirNavRow(
                title = stringResource(R.string.licenses_gpl),
                subtitle = "GPL-3.0-or-later",
                tag = "license_gpl_row",
                onClick = { onOpenAsset("LICENSE") }
            )
            if (hasNotices) {
                AirNavRow(
                    title = stringResource(R.string.licenses_notices),
                    tag = "license_notices_row",
                    onClick = { onOpenAsset("NOTICES.txt") }
                )
            }
        }

        AirCard(title = stringResource(R.string.licenses_components)) {
            val components = listOf(
                Triple("reims-vgpu", "GPL-2.0-or-later OR LGPL-3.0-or-later", "https://github.com/steelbrain/reims-vgpu"),
                Triple("metal2vulkan", "GPL-2.0-or-later OR LGPL-3.0-or-later", "https://github.com/steelbrain/metal2vulkan"),
                Triple("go-apfs", "Apache-2.0", "https://github.com/blacktop/go-apfs"),
                Triple("lzfse-cgo (LZFSE)", "MIT, BSD-3-Clause", "https://github.com/blacktop/lzfse-cgo"),
                Triple("go-plist", "BSD", "https://github.com/blacktop/go-plist"),
                Triple("golang-lru", "MPL-2.0", "https://github.com/hashicorp/golang-lru"),
                Triple("Go", "BSD-3-Clause", "https://go.dev/LICENSE"),
                Triple(
                    stringResource(R.string.licenses_robot),
                    "CC BY 3.0",
                    "https://developer.android.com/distribute/marketing-tools/brand-guidelines"
                )
            )
            components.forEach { (name, lic, url) ->
                AirNavRow(
                    title = name,
                    subtitle = lic,
                    onClick = { UpdateCheck.open(context, url) }
                )
            }
        }
    }
}

@Composable
private fun DiagnosticsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var snapshot by remember { mutableStateOf(BootDiagnostics.snapshot(context)) }

    LaunchedEffect(Unit) {
        while (true) {
            snapshot = BootDiagnostics.snapshot(context)
            delay(1000)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.diag_title)) },
        text = {
            AirTerminalBlock(text = snapshot)
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.defaultMinSize(minHeight = 48.dp)
            ) {
                Text(stringResource(android.R.string.ok))
            }
        }
    )
}
