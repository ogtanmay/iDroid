// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel.ui.setup

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.idroid.panel.AirProfile
import dev.idroid.panel.AirSettings
import dev.idroid.panel.Device
import dev.idroid.panel.DownloadService
import dev.idroid.panel.FirmwareDownload
import dev.idroid.panel.FirmwareInstall
import dev.idroid.panel.Gpu
import dev.idroid.panel.Kernel
import dev.idroid.panel.R
import dev.idroid.panel.RamTier
import dev.idroid.panel.Setup
import dev.idroid.panel.ui.components.CheckState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

enum class SetupStep { WELCOME, DEVICE, GPU, BACKGROUND, FIRMWARE, NOTICE, FIRST_BOOT }

data class SetupUiState(
    val step: SetupStep = SetupStep.WELCOME,
    val steps: List<SetupStep> = SetupStep.entries,
    val currentDevice: Device = Device.PHONE,
    val airSettings: AirSettings? = null,
    val switchingDevice: Boolean = false,
    val deviceInstalled: Map<Device, Boolean> = emptyMap(),

    // Hardware checks
    val cpuState: CheckState = CheckState.OK,
    val cpuDetail: String = "",
    val kernelState: CheckState = CheckState.OK,
    val kernelDetail: String = "",
    val soldMemoryGb: Int = 4,
    val memoryState: CheckState = CheckState.OK,
    val memoryDetail: String = "",
    val storageState: CheckState = CheckState.OK,
    val storageDetail: String = "",
    val canRetryStorage: Boolean = false,
    val canCancelDownloadOnStorage: Boolean = false,
    val hardwareOk: Boolean = true,

    // GPU
    val gpuSupportsHost: Boolean = true,
    val gpuProbing: Boolean = false,
    val gpuOutcome: Gpu.Probe? = null,
    val gpuOutcomeDevice: Device? = null,
    val gpuDetailText: String = "",
    val gpuCopied: Boolean = false,

    // Background
    val phantom: Setup.Phantom = Setup.Phantom.NONE,
    val developerOptionsEnabled: Boolean = false,
    val batteryUnrestricted: Boolean = true,
    val isXiaomiFamily: Boolean = false,
    val showVendorHint: Boolean = false,
    val adbCopied: Boolean = false,

    // Firmware
    val hasFirmware: Boolean = false,
    val downloaded: Boolean = false,
    val downloadHaveBytes: Long = 0L,
    val downloadTotalBytes: Long = 1L,
    val downloadRunning: Boolean = false,
    val installingRunning: Boolean = false,
    val localRunning: Boolean = false,
    val downloadPhase: FirmwareDownload.Phase = FirmwareDownload.Phase.IDLE,
    val downloadDoneBytes: Long = 0L,
    val downloadSpeed: Double = 0.0,
    val downloadRetryIn: Int = 0,
    val downloadError: String? = null,
    val downloadNoSpace: Boolean = false,
    val installPhase: FirmwareInstall.Phase = FirmwareInstall.Phase.IDLE,
    val installDoneBytes: Long = 0L,
    val installTotalBytes: Long = 1L,
    val installStepText: String = "",
    val installDetailText: String = "",
    val installError: String? = null,
    val meteredNetwork: Boolean = false,
    val storageOkForDownload: Boolean = true,
    val storageOkForLocal: Boolean = true,
    val freeStorageStr: String = "",
    val neededStorageStr: String = "",
    val confirmCancelDownload: Boolean = false
)

class SetupViewModel(application: Application) : AndroidViewModel(application) {
    private val app: Context = application.applicationContext

    private val _uiState = MutableStateFlow(SetupUiState())
    val uiState: StateFlow<SetupUiState> = _uiState.asStateFlow()

    private var cachedGpu: Gpu.Probe? = null
    private var cachedGpuDevice: Device? = null
    private var gpuJob: Job? = null
    private var pollingJob: Job? = null

    init {
        AirProfile.ensureInitialized(app)
        val initialStep = when {
            DownloadService.running() -> SetupStep.FIRMWARE
            Kernel.hasFirmware(app) && Setup.phantom(app) == Setup.Phantom.ON -> SetupStep.BACKGROUND
            Setup.needsMacGuide(app) -> SetupStep.FIRST_BOOT
            else -> SetupStep.WELCOME
        }
        _uiState.value = _uiState.value.copy(step = initialStep)
        refresh()
    }

    fun startPolling() {
        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            while (true) {
                delay(500)
                val step = _uiState.value.step
                if (step == SetupStep.FIRMWARE || step == SetupStep.BACKGROUND) {
                    refresh()
                }
            }
        }
    }

    fun stopPolling() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun setStep(step: SetupStep) {
        if (step == SetupStep.NOTICE && !noticeApplies()) {
            _uiState.value = _uiState.value.copy(step = SetupStep.FIRST_BOOT)
        } else {
            _uiState.value = _uiState.value.copy(step = step)
        }
        refresh()
        if (step == SetupStep.GPU || (step == SetupStep.NOTICE && cpuRendering() == null)) {
            askGpu()
        }
    }

    fun nextStep() {
        val list = _uiState.value.steps
        val idx = list.indexOf(_uiState.value.step)
        if (idx >= 0 && idx + 1 < list.size) {
            setStep(list[idx + 1])
        }
    }

    fun previousStep(): Boolean {
        val list = _uiState.value.steps
        val idx = list.indexOf(_uiState.value.step)
        if (idx > 0) {
            setStep(list[idx - 1])
            return true
        }
        return false
    }

    fun chooseDevice(device: Device, onAlreadyReady: () -> Unit) {
        if (DownloadService.running()) {
            Toast.makeText(app, R.string.settings_device_busy, Toast.LENGTH_LONG).show()
            return
        }
        if (_uiState.value.switchingDevice || device == Device.current(app)) return
        _uiState.value = _uiState.value.copy(switchingDevice = true)
        viewModelScope.launch(Dispatchers.IO) {
            Kernel.switchTo(app, device)
            val ready = !Setup.needed(app)
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(switchingDevice = false)
                if (ready) {
                    onAlreadyReady()
                } else {
                    cachedGpu = null
                    cachedGpuDevice = null
                    refresh()
                }
            }
        }
    }

    fun askGpu() {
        val current = Device.current(app)
        if (cachedGpuDevice != current) {
            cachedGpu = null
        }
        if (cachedGpu != null || gpuJob?.isActive == true || !Gpu.supportsHost()) return
        _uiState.value = _uiState.value.copy(gpuProbing = true)
        gpuJob = viewModelScope.launch(Dispatchers.IO) {
            val probe = Gpu.probe(app)
            val detail = if (probe != Gpu.Probe.YES && probe != Gpu.Probe.APPS) {
                Gpu.probeDetail(app, probe)
            } else {
                ""
            }
            withContext(Dispatchers.Main) {
                cachedGpu = probe
                cachedGpuDevice = current
                _uiState.value = _uiState.value.copy(
                    gpuProbing = false,
                    gpuOutcome = probe,
                    gpuOutcomeDevice = current,
                    gpuDetailText = detail
                )
                refresh()
            }
        }
    }

    fun copyGpuDetail() {
        val detail = _uiState.value.gpuDetailText
        if (detail.isEmpty()) return
        app.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(app.getString(R.string.gpu_title), detail))
        _uiState.value = _uiState.value.copy(gpuCopied = true)
    }

    fun copyAdbCommands() {
        app.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("adb", Setup.PHANTOM_ADB_COMMANDS))
        _uiState.value = _uiState.value.copy(adbCopied = true)
    }

    fun markPhantomAdbDone() {
        Setup.phantomLiftedWithAdb(app)
        refresh()
    }

    fun startFirmwareDownloadOrInstall() {
        if (FirmwareDownload.downloaded(app)) {
            DownloadService.start(app)
            FirmwareInstall.status.phase = FirmwareInstall.Phase.RUNNING
        } else {
            DownloadService.start(app)
            FirmwareDownload.status.phase = FirmwareDownload.Phase.CONNECTING
            FirmwareInstall.status.phase = FirmwareInstall.Phase.IDLE
        }
        refresh()
    }

    fun pauseDownloadOrLocal() {
        DownloadService.pause(app)
        refresh()
    }

    fun startLocalIpsw(uri: Uri) {
        if (!DownloadService.running() && !Kernel.hasFirmware(app) &&
            !FirmwareDownload.downloaded(app) && FirmwareDownload.have(app) == 0L &&
            Setup.storageOkLocal(app)
        ) {
            DownloadService.startLocal(app, uri)
            refresh()
        }
    }

    fun deleteDownloadedArchives() {
        if (!DownloadService.running()) {
            FirmwareDownload.delete(app)
        }
        _uiState.value = _uiState.value.copy(confirmCancelDownload = false)
        refresh()
    }

    fun requestCancelDownloadDialog(show: Boolean) {
        _uiState.value = _uiState.value.copy(confirmCancelDownload = show)
    }

    fun completeFirstBoot() {
        Setup.markDone(app)
    }

    fun refresh() {
        val device = Device.current(app)
        val air = AirProfile.ensureInitialized(app)
        val installedMap = Device.listed().associateWith { it.installed(app) }

        // CPU
        val cpu = Setup.checkCpu()
        val missing = cpu.missingRequired
        val cpuOk = missing == null
        val (cpuState, cpuText) = when {
            missing != null -> CheckState.BAD to if (missing.isEmpty()) {
                app.getString(R.string.device_cpu_not64)
            } else {
                app.getString(R.string.device_cpu_bad, missing)
            }
            cpu.emulated != null -> CheckState.WARN to app.getString(R.string.device_cpu_emulated, cpu.emulated)
            else -> CheckState.OK to app.getString(R.string.device_cpu_ok)
        }

        // Kernel
        val kernelOk = Setup.kernelOk(cpu.pauth)
        val shortRelease = Setup.kernelRelease().split("-")[0]
        val kernelText = when {
            kernelOk -> app.getString(R.string.device_kernel_ok, shortRelease)
            cpu.pauth == true -> app.getString(R.string.device_kernel_bad_pac)
            else -> app.getString(R.string.device_kernel_bad, shortRelease, Setup.kernelMinVersion(cpu.pauth))
        }

        // Memory (Air makes 2 GB and 4 GB supported with green Air safeguards)
        val soldGb = soldMemoryGb()
        val sizeLabel = "$soldGb GB"
        val memText = when {
            soldGb >= 6 -> app.getString(R.string.device_memory_supported, sizeLabel)
            air.activeTier == RamTier.ULTRA_LOW_2GB || soldGb <= 2 ->
                app.getString(R.string.device_memory_experimental, sizeLabel)
            else -> app.getString(R.string.device_memory_low, sizeLabel)
        }

        // Storage
        val hasFw = Kernel.hasFirmware(app)
        val storageOk = Setup.storageOk(app)
        val storageLocalOk = Setup.storageOkLocal(app)
        val freeBytes = Setup.freeStorage(app)
        val freeStr = Setup.bytes(freeBytes)
        val neededWholeStr = Setup.bytes(Setup.storageNeeded(app))
        val neededLocalStr = Setup.bytes(Setup.storageNeededLocal(app))
        val storageState = when {
            hasFw || storageOk -> CheckState.OK
            storageLocalOk -> CheckState.WARN
            else -> CheckState.BAD
        }
        val storageText = when {
            hasFw -> app.getString(R.string.device_storage_installed, freeStr)
            storageOk -> app.getString(R.string.device_storage_ok, freeStr)
            storageLocalOk -> app.getString(R.string.device_storage_local, freeStr, neededWholeStr)
            else -> app.getString(R.string.device_storage_low, freeStr, neededLocalStr)
        }
        val hardwareOk = cpuOk && kernelOk && storageLocalOk

        // Background
        val maker = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val isXiaomi = maker.contains("xiaomi") || maker.contains("redmi") || maker.contains("poco")
        val showVendor = arrayOf(
            "xiaomi", "redmi", "huawei", "honor", "oppo", "vivo", "realme", "oneplus", "meizu"
        ).any { maker.contains(it) }

        // Firmware
        val dlStatus = FirmwareDownload.status
        val instStatus = FirmwareInstall.status
        val metered = app.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true

        val visibleSteps = buildList {
            SetupStep.entries.forEach { s ->
                if (s != SetupStep.NOTICE || noticeApplies(device, soldGb)) add(s)
            }
        }

        _uiState.value = _uiState.value.copy(
            steps = visibleSteps,
            currentDevice = device,
            airSettings = air,
            deviceInstalled = installedMap,
            cpuState = cpuState,
            cpuDetail = cpuText,
            kernelState = if (kernelOk) CheckState.OK else CheckState.BAD,
            kernelDetail = kernelText,
            soldMemoryGb = soldGb,
            memoryState = CheckState.OK,
            memoryDetail = memText,
            storageState = storageState,
            storageDetail = storageText,
            canRetryStorage = !hardwareOk && cpuOk && kernelOk,
            canCancelDownloadOnStorage = !hardwareOk && cpuOk && kernelOk &&
                !DownloadService.running() && !hasFw && FirmwareDownload.have(app) > 0L,
            hardwareOk = hardwareOk,
            gpuSupportsHost = Gpu.supportsHost(),
            gpuOutcome = if (cachedGpuDevice == device) cachedGpu else null,
            gpuOutcomeDevice = cachedGpuDevice,
            phantom = Setup.phantom(app),
            developerOptionsEnabled = Setup.developerOptions(app),
            batteryUnrestricted = Setup.batteryUnrestricted(app),
            isXiaomiFamily = isXiaomi,
            showVendorHint = showVendor,
            hasFirmware = hasFw,
            downloaded = FirmwareDownload.downloaded(app),
            downloadHaveBytes = FirmwareDownload.have(app),
            downloadTotalBytes = FirmwareDownload.total(app).coerceAtLeast(1L),
            downloadRunning = DownloadService.running(),
            installingRunning = DownloadService.installing(),
            localRunning = DownloadService.localRunning(),
            downloadPhase = dlStatus.phase,
            downloadDoneBytes = dlStatus.done,
            downloadSpeed = dlStatus.speed,
            downloadRetryIn = dlStatus.retryIn,
            downloadError = dlStatus.error,
            downloadNoSpace = dlStatus.noSpace,
            installPhase = instStatus.phase,
            installDoneBytes = instStatus.done,
            installTotalBytes = FirmwareInstall.total().coerceAtLeast(1L),
            installStepText = FirmwareInstall.installStep(app),
            installDetailText = FirmwareInstall.progressDetail(app),
            installError = instStatus.error,
            meteredNetwork = metered,
            storageOkForDownload = storageOk,
            storageOkForLocal = storageLocalOk,
            freeStorageStr = freeStr,
            neededStorageStr = neededWholeStr
        )
    }

    private fun soldMemoryGb(): Int {
        val total = Setup.totalMemory(app)
        for (gb in intArrayOf(2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24)) {
            if (total <= (gb.toLong() shl 30)) return gb
        }
        return 32
    }

    private fun cpuRendering(): Boolean? {
        if (cachedGpu == null || cachedGpuDevice != Device.current(app)) return null
        return cachedGpu == Gpu.Probe.NO_HOST || cachedGpu == Gpu.Probe.REFUSED
    }

    private fun noticeApplies(
        device: Device = Device.current(app),
        soldGb: Int = soldMemoryGb()
    ): Boolean {
        if (!device.ios()) return false
        val cpu = cpuRendering()
        return soldGb < 8 || cpu == null || cpu
    }
}
