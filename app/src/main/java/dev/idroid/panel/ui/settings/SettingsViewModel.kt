// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel.ui.settings

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.idroid.panel.AirProfile
import dev.idroid.panel.AirSettings
import dev.idroid.panel.AppCrashes
import dev.idroid.panel.BatteryLink
import dev.idroid.panel.Device
import dev.idroid.panel.ExitReport
import dev.idroid.panel.Gpu
import dev.idroid.panel.Kernel
import dev.idroid.panel.LogShare
import dev.idroid.panel.MainActivity
import dev.idroid.panel.PanelLink
import dev.idroid.panel.PhoneDisplay
import dev.idroid.panel.QuickButton
import dev.idroid.panel.R
import dev.idroid.panel.RamTier
import dev.idroid.panel.StorageBreakdown
import dev.idroid.panel.StorageCleaner
import dev.idroid.panel.UpdateCheck
import dev.idroid.panel.WindowBrightness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

sealed interface CrashesDialogState {
    data object Hidden : CrashesDialogState
    data object Loading : CrashesDialogState
    data class Loaded(val entries: List<AppCrashes.Entry>) : CrashesDialogState
    data object Error : CrashesDialogState
}

sealed interface ExitDialogState {
    data object Hidden : ExitDialogState
    data object Empty : ExitDialogState
    data class Loaded(val saved: ExitReport.SavedExit) : ExitDialogState
}

data class SettingsUiState(
    val air: AirSettings,
    val storage: StorageBreakdown,
    val totalRamMiB: Long,
    val freeRamMiB: Long,
    val currentDevice: Device,
    val refreshMode: Gpu.RefreshMode,
    val turnipMode: Gpu.TurnipMode,
    val carriesTurnip: Boolean,
    val pipEnabled: Boolean,
    val hasPip: Boolean,
    val navBarKept: Boolean,
    val watchOnCharger: Boolean,
    val quickButtonEnabled: Boolean,
    val followSystemBrightness: Boolean,
    val brightnessPercent: Int,
    val displayHint: String? = null,
    val checkingUpdate: Boolean = false,
    val updateStatusText: String? = null,
    val updateStatusIsError: Boolean = false,
    val updateStatusIsOk: Boolean = false,
    val manualUpdateOffer: UpdateCheck.Release? = null,
    val collectingLogs: Boolean = false,
    val logsErrorText: String? = null,
    val switchingDevice: Boolean = false,
    val crashesState: CrashesDialogState = CrashesDialogState.Hidden,
    val exitState: ExitDialogState = ExitDialogState.Hidden
)

class SettingsViewModel(application: Application) : AndroidViewModel(application) {
    private val app: Context = application.applicationContext

    private val _uiState = MutableStateFlow(buildInitialState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        refreshStorageAndRam()
    }

    private fun buildInitialState(): SettingsUiState {
        val air = AirProfile.current(app)
        val panelPrefs = app.getSharedPreferences("panel", Context.MODE_PRIVATE)
        val (freeMiB, totalMiB) = readRamMiB()
        val dev = Device.current(app)
        return SettingsUiState(
            air = air,
            storage = StorageBreakdown(0L, 0L, 0L, 0L),
            totalRamMiB = totalMiB,
            freeRamMiB = freeMiB,
            currentDevice = dev,
            refreshMode = Gpu.RefreshMode.current(app),
            turnipMode = Gpu.TurnipMode.current(app),
            carriesTurnip = Gpu.carriesTurnip(app),
            pipEnabled = panelPrefs.getBoolean(MainActivity.PIP, false),
            hasPip = MainActivity.hasPip(app),
            navBarKept = Build.VERSION.SDK_INT >= 30 && panelPrefs.getBoolean(MainActivity.NAV_BAR, false),
            watchOnCharger = BatteryLink.watchOnCharger(app),
            quickButtonEnabled = panelPrefs.getBoolean(QuickButton.ENABLED, false),
            followSystemBrightness = WindowBrightness.isFollowingSystem(app),
            brightnessPercent = WindowBrightness.brightnessPercent(app)
        )
    }

    private fun readRamMiB(): Pair<Long, Long> {
        val am = app.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        return (info.availMem shr 20) to (info.totalMem shr 20)
    }

    fun refreshStorageAndRam() {
        viewModelScope.launch {
            val storage = withContext(Dispatchers.IO) { StorageCleaner.inspect(app) }
            val (freeMiB, totalMiB) = readRamMiB()
            _uiState.update {
                it.copy(
                    air = AirProfile.current(app),
                    refreshMode = Gpu.RefreshMode.current(app),
                    turnipMode = Gpu.TurnipMode.current(app),
                    currentDevice = Device.current(app),
                    storage = storage,
                    freeRamMiB = freeMiB,
                    totalRamMiB = totalMiB
                )
            }
        }
    }

    fun applyTier(tier: RamTier) {
        AirProfile.applyTierPreset(app, tier)
        val updated = AirProfile.current(app)
        val refresh = when (updated.refreshCapHz) {
            30 -> Gpu.RefreshMode.HZ30
            60 -> Gpu.RefreshMode.HZ60
            else -> Gpu.RefreshMode.AUTO
        }
        _uiState.update {
            it.copy(
                air = updated,
                refreshMode = refresh,
                displayHint = app.getString(R.string.phone_next_boot)
            )
        }
    }

    fun updateAir(showRebootHint: Boolean = false, transform: (AirSettings) -> AirSettings) {
        val updated = AirProfile.update(app, transform)
        val refresh = when (updated.refreshCapHz) {
            30 -> Gpu.RefreshMode.HZ30
            60 -> Gpu.RefreshMode.HZ60
            else -> Gpu.RefreshMode.AUTO
        }
        _uiState.update {
            it.copy(
                air = updated,
                refreshMode = refresh,
                displayHint = if (showRebootHint) app.getString(R.string.phone_next_boot) else it.displayHint
            )
        }
    }

    fun resetToRecommended() {
        val def = AirProfile.resetToRecommended(app)
        val refresh = when (def.refreshCapHz) {
            30 -> Gpu.RefreshMode.HZ30
            60 -> Gpu.RefreshMode.HZ60
            else -> Gpu.RefreshMode.AUTO
        }
        _uiState.update {
            it.copy(
                air = def,
                refreshMode = refresh,
                displayHint = app.getString(R.string.phone_next_boot)
            )
        }
    }

    fun setRefreshMode(mode: Gpu.RefreshMode) {
        mode.save(app)
        updateAir(showRebootHint = true) { it.copy(refreshCapHz = mode.hz) }
    }

    fun setTurnipMode(mode: Gpu.TurnipMode) {
        mode.save(app)
        _uiState.update { it.copy(turnipMode = mode) }
    }

    fun setPhoneDisplay(points: Int?, scale: Int?) {
        val p = app.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE)
        val nextPoints = points ?: p.getInt(PhoneDisplay.WIDTH, _uiState.value.air.displayWidthPt)
        val nextScale = scale ?: p.getInt(PhoneDisplay.SCALE, _uiState.value.air.displayScale)
        updateAir(showRebootHint = true) {
            it.copy(displayWidthPt = nextPoints, displayScale = nextScale)
        }
    }

    fun setPipEnabled(enabled: Boolean) {
        app.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
            .putBoolean(MainActivity.PIP, enabled).apply()
        _uiState.update { it.copy(pipEnabled = enabled) }
    }

    fun setNavBarKept(kept: Boolean) {
        app.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
            .putBoolean(MainActivity.NAV_BAR, kept).apply()
        _uiState.update { it.copy(navBarKept = kept) }
    }

    fun setWatchOnCharger(onCharger: Boolean) {
        BatteryLink.setWatchOnCharger(app, onCharger)
        _uiState.update { it.copy(watchOnCharger = onCharger) }
    }

    fun setQuickButtonEnabled(enabled: Boolean) {
        app.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
            .putBoolean(QuickButton.ENABLED, enabled).apply()
        _uiState.update { it.copy(quickButtonEnabled = enabled) }
    }

    fun setFollowBrightness(follow: Boolean) {
        WindowBrightness.setFollowSystem(app, follow)
        _uiState.update { it.copy(followSystemBrightness = follow) }
    }

    fun setBrightnessPercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        WindowBrightness.setBrightness(app, clamped)
        _uiState.update { it.copy(brightnessPercent = clamped) }
    }

    fun cleanStorageNow(onResult: (Long) -> Unit) {
        viewModelScope.launch {
            val freed = withContext(Dispatchers.IO) { StorageCleaner.cleanNow(app) }
            val storage = withContext(Dispatchers.IO) { StorageCleaner.inspect(app) }
            _uiState.update { it.copy(storage = storage) }
            onResult(freed)
        }
    }

    fun trimMemoryNow(onDone: () -> Unit) {
        PanelLink.requestMemoryTrim()
        val (freeMiB, totalMiB) = readRamMiB()
        _uiState.update { it.copy(freeRamMiB = freeMiB, totalRamMiB = totalMiB) }
        onDone()
    }

    fun checkUpdate() {
        if (_uiState.value.checkingUpdate) return
        _uiState.update {
            it.copy(
                checkingUpdate = true,
                updateStatusText = app.getString(R.string.update_checking),
                updateStatusIsError = false,
                updateStatusIsOk = false
            )
        }
        UpdateCheck.check(app) { newer, error ->
            val currentVer = UpdateCheck.currentVersion(app)
            when {
                error != null -> _uiState.update {
                    it.copy(
                        checkingUpdate = false,
                        updateStatusText = app.getString(R.string.update_failed, error),
                        updateStatusIsError = true,
                        updateStatusIsOk = false
                    )
                }
                newer == null -> _uiState.update {
                    it.copy(
                        checkingUpdate = false,
                        updateStatusText = app.getString(R.string.update_latest, currentVer),
                        updateStatusIsError = false,
                        updateStatusIsOk = true
                    )
                }
                else -> _uiState.update {
                    it.copy(
                        checkingUpdate = false,
                        updateStatusText = app.getString(R.string.update_available, newer.version),
                        updateStatusIsError = false,
                        updateStatusIsOk = true,
                        manualUpdateOffer = newer
                    )
                }
            }
        }
    }

    fun dismissManualUpdateOffer() {
        _uiState.update { it.copy(manualUpdateOffer = null) }
    }

    fun switchDevice(target: Device, onSwitched: () -> Unit) {
        if (_uiState.value.switchingDevice) return
        _uiState.update { it.copy(switchingDevice = true) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { Kernel.switchTo(app, target) }
            _uiState.update { it.copy(switchingDevice = false, currentDevice = Device.current(app)) }
            onSwitched()
        }
    }

    fun collectLogs(onCollected: (File) -> Unit) {
        if (_uiState.value.collectingLogs) return
        _uiState.update { it.copy(collectingLogs = true, logsErrorText = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { LogShare.collect(app) }
            }
            result.onSuccess { zip ->
                _uiState.update { it.copy(collectingLogs = false, logsErrorText = null) }
                onCollected(zip)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        collectingLogs = false,
                        logsErrorText = app.getString(R.string.logs_failed, err.message ?: "")
                    )
                }
            }
        }
    }

    fun openCrashes() {
        val dev = Device.current(app)
        if (!dev.ios()) return
        _uiState.update { it.copy(crashesState = CrashesDialogState.Loading) }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                try {
                    val entries = AppCrashes.read(File(dev.home(app), "ikernel.log"))
                    CrashesDialogState.Loaded(entries)
                } catch (_: Exception) {
                    CrashesDialogState.Error
                }
            }
            if (_uiState.value.crashesState !is CrashesDialogState.Hidden) {
                _uiState.update { it.copy(crashesState = res) }
            }
        }
    }

    fun dismissCrashes() {
        _uiState.update { it.copy(crashesState = CrashesDialogState.Hidden) }
    }

    fun openExitReport() {
        val saved = ExitReport.read(app)
        _uiState.update {
            it.copy(
                exitState = if (saved == null) ExitDialogState.Empty else ExitDialogState.Loaded(saved)
            )
        }
    }

    fun clearExitReport(id: String) {
        ExitReport.clear(app, id)
        _uiState.update { it.copy(exitState = ExitDialogState.Hidden) }
    }

    fun dismissExitReport() {
        _uiState.update { it.copy(exitState = ExitDialogState.Hidden) }
    }

    fun hasAsset(name: String): Boolean {
        return try {
            app.assets.open(name).use { true }
        } catch (_: IOException) {
            false
        }
    }

    fun readReflowedAsset(name: String): String {
        val raw = try {
            app.assets.open(name).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.toString("UTF-8")
            }
        } catch (_: IOException) {
            return app.getString(R.string.licenses_missing, name)
        }
        return reflow(raw)
    }

    private fun reflow(text: String): String {
        val out = StringBuilder()
        var before = ""
        for (line in text.replace("\r\n", "\n").split("\n")) {
            val joins = before.trim().isNotEmpty() &&
                line.trim().isNotEmpty() &&
                !line.startsWith(" ") &&
                !line.startsWith("\t") &&
                !line.startsWith("==") &&
                !before.startsWith("==")
            if (joins) {
                out.append(' ').append(line.trim())
            } else {
                if (out.isNotEmpty()) out.append('\n')
                out.append(line.trim())
            }
            before = line
        }
        return out.toString()
    }
}
