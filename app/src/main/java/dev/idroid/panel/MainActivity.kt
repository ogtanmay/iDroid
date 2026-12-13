// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.Manifest
import android.annotation.SuppressLint
import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.RectF
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Rational
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.idroid.panel.ui.panel.GuestQuickActionsDialog
import dev.idroid.panel.ui.panel.InstallHistoryDialog
import dev.idroid.panel.ui.panel.UpdateOfferDialog
import dev.idroid.panel.ui.theme.IDroidAirTheme
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Primary display panel host for iPhone, iPad, Mac, and Apple Watch guests.
 * Bridges ikernel audio, haptics, camera, volume, predictive back, PiP, and Compose overlays.
 */
class MainActivity : ComponentActivity() {
    companion object {
        private const val IMMERSIVE_REHIDE_DELAY_MS = 2000L
        const val NAV_BAR = "navigation-bar"
        const val PIP = "picture-in-picture"

        fun hasPip(c: Context): Boolean =
            c.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    private lateinit var link: PanelLink
    private var sound: AudioLink? = null
    private var camera: CameraLink? = null
    private var haptics: HapticLink? = null
    private var volume: VolumeLink? = null
    private lateinit var audio: AudioManager
    private var maxVolume = 1

    @Volatile
    private var guestVolume = -1f

    @Volatile
    private var sentVolume = -1f

    @Volatile
    private var guestAt = 0L

    private lateinit var panel: PanelView
    private var rootFrame: FrameLayout? = null
    private var quickActions: GuestQuickActions? = null
    private var homeReady: HomeReady? = null
    private var endListener: Kernel.EndListener? = null
    private var watch = false
    private var mac = false
    private var watchCase: WatchCase? = null
    private var macControls: MacControls? = null
    private var macExternal: MacExternalDisplay? = null
    private var bootWatch: Thread? = null
    private var bootWatched = -1
    private var pendingQuickActions = false
    private var resumed = false
    private var shownBarsApplied = 0

    // Volume chord for iPhone screenshot (side power + volume up)
    private var volUpHeld = false
    private var volDownHeld = false
    private var chord = false
    private var iosVolUp = false
    private var iosVolDown = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            camera?.permissionResult(granted)
        }

    private val reapplyImmersive = Runnable {
        if (!hasWindowFocus() || isFinishing || isInMultiWindowMode) return@Runnable
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return@Runnable
        applyImmersiveMode()
    }

    fun panelRootContainer(): FrameLayout? = rootFrame

    @SuppressLint("SourceLockedOrientationActivity")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Setup.needed(this)) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        BatteryLink.start(this)
        TorchLink.start(this)

        endListener = Kernel.EndListener { restart ->
            if (!restart) {
                runOnUiThread { finishAndRemoveTask() }
                return@EndListener
            }
            val app = applicationContext
            Kernel.boot(app)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) recreate()
            }
        }
        Kernel.onEnd = endListener

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout()
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)

        audio = getSystemService(AudioManager::class.java)
        maxVolume = maxOf(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        val device = Device.current(this)
        watch = device == Device.WATCH
        mac = device == Device.MAC
        requestedOrientation = if (mac) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }

        panel = PanelView(this)
        link = PanelLink(panel, this)
        PanelLink.trimSurfaceListener = { panel.releaseIdleBitmap() }
        panel.setLink(link)

        if (device.ios()) {
            homeReady = HomeReady(this) { ready -> panel.onReady(ready) }
        }
        if (device == Device.PHONE) {
            quickActions = GuestQuickActions(this)
        }

        val contentView: View = when {
            watch -> withWatchCase(panel)
            mac -> withMacControls(panel)
            device == Device.PAD -> panel.withZoomButton()
            else -> {
                val base = if (Build.VERSION.SDK_INT >= 30) aboveNavigationBar(panel) else panel
                if (hasPip(this)) panel.onLayout(::updatePip)
                base
            }
        }

        val root = FrameLayout(this).apply {
            addView(contentView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            addView(buildOverlayComposeView(), FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        rootFrame = root
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener()
        applyImmersiveMode()
        if (Build.VERSION.SDK_INT >= 34) followBackGestures()
        else if (Build.VERSION.SDK_INT >= 33) takeBack()

        if (!watch) Installer.recover(this)
        if (savedInstanceState == null) Installer.handle(this, intent)
        if (savedInstanceState == null) handleQuickActions(intent)
        UpdateCheck.onLaunch(this)
    }

    private fun buildOverlayComposeView(): ComposeView = ComposeView(this).apply {
        setContent {
            IDroidAirTheme(darkTheme = true) {
                val qa = quickActions
                val quickOpen by (qa?.dialogOpen?.collectAsStateWithLifecycle()
                    ?: androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) })
                val historyOpen by Installer.historyVisible.collectAsStateWithLifecycle()
                val updateRelease by UpdateCheck.pendingLaunchRelease.collectAsStateWithLifecycle()

                if (qa != null && quickOpen) {
                    GuestQuickActionsDialog(
                        onAssistiveTouch = { qa.sendGuestCommand('E') },
                        onControlCenter = { qa.sendGuestCommand('C') },
                        onNotificationCenter = { qa.sendGuestCommand('N') },
                        onWifi = { qa.sendGuestCommand('W') },
                        onLocation = { qa.sendGuestCommand('L') },
                        onSwitchSystem = { qa.openSettings() },
                        onRestartGuest = { qa.restartGuest() },
                        onDismiss = { qa.dismiss() }
                    )
                }

                if (historyOpen) {
                    InstallHistoryDialog(onDismiss = { Installer.hideHistory() })
                }

                updateRelease?.let { release ->
                    UpdateOfferDialog(
                        release = release,
                        onDownload = {
                            UpdateCheck.dismissLaunchOffer()
                            UpdateCheck.open(this@MainActivity, release.download)
                        },
                        onOpenPage = {
                            UpdateCheck.dismissLaunchOffer()
                            UpdateCheck.open(this@MainActivity, release.page)
                        },
                        onLater = { UpdateCheck.markLater(this@MainActivity, release) },
                        onSkip = { UpdateCheck.skipVersion(this@MainActivity, release) },
                        onDismiss = { UpdateCheck.dismissLaunchOffer() }
                    )
                }
            }
        }
    }

    private fun withWatchCase(panel: PanelView): View = FrameLayout(this).apply {
        addView(panel)
        watchCase = WatchCase(this@MainActivity, panel) { link }
        addView(watchCase)
    }

    private fun withMacControls(panel: PanelView): View = FrameLayout(this).apply {
        addView(panel)
        macControls = MacControls(this@MainActivity) { link }
        macExternal = MacExternalDisplay(
            this@MainActivity,
            panel,
            listener = { avail, active, label -> macControls?.setExternalDisplay(avail, active, label) },
            keyHandler = { event -> macControls?.handleKeyEvent(event) ?: false }
        )
        macControls?.setOnExternalToggle { macExternal?.toggle() }
        addView(macControls)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (hasWindowFocus()) GuestClipboard.onPanelFocus(this)
        Installer.handle(this, intent)
        handleQuickActions(intent)
    }

    private fun handleQuickActions(intent: Intent?) {
        val qa = quickActions ?: return
        if (intent?.action != GuestQuickActions.ACTION) return
        if (hasWindowFocus()) qa.show() else pendingQuickActions = true
    }

    private fun backWithoutGesture() {
        val mc = macControls
        if (mc != null && mc.isKeyboardOpen) {
            mc.setKeyboardOpen(false)
            return
        }
        if (mac || !panel.showsIos()) {
            moveTaskToBack(true)
        } else {
            link.key(PanelLink.USAGE_HOME, true)
            link.key(PanelLink.USAGE_HOME, false)
        }
    }

    private fun backUnseen() {
        if (mac || !panel.showsIos()) {
            backWithoutGesture()
            return
        }
        val edge = panel.takenEdge()
        if (edge == PanelView.EDGE_RIGHT || (edge == PanelView.EDGE_NONE && hasBackButton())) {
            backWithoutGesture()
        }
    }

    private fun hasBackButton(): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        val id = resources.getIdentifier("config_navBarInteractionMode", "integer", "android")
        return id != 0 && resources.getInteger(id) != 2
    }

    @RequiresApi(34)
    private fun followBackGestures() {
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            object : OnBackAnimationCallback {
                private var following = false
                private var fromLeft = false

                override fun onBackStarted(e: BackEvent) {
                    fromLeft = !mac && e.swipeEdge == BackEvent.EDGE_LEFT
                    following = fromLeft && panel.backStart(e.touchX, e.touchY)
                }

                override fun onBackProgressed(e: BackEvent) {
                    if (following) panel.backMove(e.touchX, e.touchY)
                }

                override fun onBackCancelled() {
                    if (following) panel.backEnd(false)
                    following = false
                    fromLeft = false
                }

                override fun onBackInvoked() {
                    val wasFollowing = following
                    val wasFromLeft = fromLeft
                    following = false
                    fromLeft = false
                    if (wasFollowing) {
                        panel.backEnd(true)
                    } else if (!wasFromLeft || !panel.showsIos()) {
                        backWithoutGesture()
                    }
                }
            }
        )
    }

    @RequiresApi(33)
    private fun takeBack() {
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT
        ) { backUnseen() }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) backUnseen()
            return true
        }
        if (macControls?.handleKeyEvent(e) == true) return true
        val usage = when (e.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                if (!watch) {
                    if (e.repeatCount == 0 && (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP)) {
                        volumeKey(e.keyCode == KeyEvent.KEYCODE_VOLUME_UP, e.action == KeyEvent.ACTION_DOWN)
                    }
                    return true
                }
                0
            }
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> PanelLink.USAGE_PLAY_PAUSE
            KeyEvent.KEYCODE_MEDIA_PLAY -> PanelLink.USAGE_PLAY
            KeyEvent.KEYCODE_MEDIA_PAUSE -> PanelLink.USAGE_PAUSE
            KeyEvent.KEYCODE_MEDIA_NEXT -> PanelLink.USAGE_NEXT
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> PanelLink.USAGE_PREVIOUS
            KeyEvent.KEYCODE_VOLUME_MUTE -> PanelLink.USAGE_MUTE
            else -> return super.dispatchKeyEvent(e)
        }
        if (watch && usage == 0) {
            if (e.action == KeyEvent.ACTION_DOWN) {
                watchCase?.spin(e.keyCode == KeyEvent.KEYCODE_VOLUME_UP, e.repeatCount)
            }
            return true
        }
        if (e.repeatCount == 0 && (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP)) {
            link.key(usage, e.action == KeyEvent.ACTION_DOWN)
        }
        return true
    }

    @RequiresApi(28)
    private fun configureDisplayCutout() {
        val attrs = window.attributes
        attrs.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else {
            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.attributes = attrs
    }

    private fun keepsNavigationBar(): Boolean =
        Build.VERSION.SDK_INT >= 30 && Device.current(this) == Device.PHONE &&
            getSharedPreferences("panel", MODE_PRIVATE).getBoolean(NAV_BAR, false)

    @RequiresApi(30)
    private fun aboveNavigationBar(panel: PanelView): View = FrameLayout(this).apply {
        setBackgroundColor(android.graphics.Color.BLACK)
        addView(panel)
        setOnApplyWindowInsetsListener { v, insets ->
            val nav = if (keepsNavigationBar()) {
                insets.getInsets(WindowInsets.Type.navigationBars())
            } else {
                android.graphics.Insets.NONE
            }
            v.setPadding(nav.left, 0, nav.right, nav.bottom)
            insets
        }
    }

    @RequiresApi(30)
    private fun hiddenBars(): Int =
        if (keepsNavigationBar()) WindowInsets.Type.statusBars() else WindowInsets.Type.systemBars()

    @RequiresApi(30)
    private fun installImmersiveInsetsListener() {
        val decor = window.decorView
        decor.setOnApplyWindowInsetsListener { v, insets ->
            if (hasWindowFocus() && !isInMultiWindowMode &&
                (insets.isVisible(WindowInsets.Type.statusBars()) ||
                    (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars()))) &&
                !insets.isVisible(WindowInsets.Type.ime())
            ) {
                v.removeCallbacks(reapplyImmersive)
                v.postDelayed(reapplyImmersive, IMMERSIVE_REHIDE_DELAY_MS)
            } else {
                v.removeCallbacks(reapplyImmersive)
            }
            v.onApplyWindowInsets(insets)
        }
    }

    @RequiresApi(30)
    private fun shouldRehideSystemBarsApi30(): Boolean {
        val insets = window.peekDecorView()?.rootWindowInsets ?: return true
        if (insets.isVisible(WindowInsets.Type.ime())) return false
        return insets.isVisible(WindowInsets.Type.statusBars()) ||
            (!keepsNavigationBar() && insets.isVisible(WindowInsets.Type.navigationBars()))
    }

    private fun applyImmersiveMode() {
        if (isFinishing || isInPictureInPictureMode) return
        window.peekDecorView()?.removeCallbacks(reapplyImmersive)
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30() else applyImmersiveLegacy()
    }

    @RequiresApi(30)
    private fun applyImmersiveApi30() {
        val c = window.insetsController ?: return
        c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        val hide = hiddenBars()
        c.hide(hide)
        if (hide != WindowInsets.Type.systemBars()) c.show(WindowInsets.Type.navigationBars())
        if (hide != shownBarsApplied) {
            shownBarsApplied = hide
            window.peekDecorView()?.requestApplyInsets()
        }
    }

    @Suppress("DEPRECATION")
    private fun applyImmersiveLegacy() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            )
    }

    private fun wantsPip(): Boolean =
        Device.current(this) == Device.PHONE &&
            getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PIP, false)

    private fun pipParams(): PictureInPictureParams {
        val b = PictureInPictureParams.Builder()
        val bounds = RectF()
        panel.screen(bounds)
        if (!bounds.isEmpty) {
            val xy = IntArray(2)
            if (Build.VERSION.SDK_INT >= 33) panel.getLocationInWindow(xy) else panel.getLocationOnScreen(xy)
            bounds.offset(xy[0].toFloat(), xy[1].toFloat())
            val source = Rect()
            bounds.round(source)
            val ratio = (10000f * bounds.width() / bounds.height()).roundToInt().coerceIn(4200, 23800)
            b.setAspectRatio(Rational(ratio, 10000))
            if (!source.isEmpty) b.setSourceRectHint(source)
        }
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(wantsPip())
        return b.build()
    }

    private fun updatePip() {
        if (Build.VERSION.SDK_INT < 31 || !resumed || !this::panel.isInitialized || watch || !hasPip(this) ||
            isFinishing || isDestroyed || isInPictureInPictureMode
        ) {
            return
        }
        try {
            setPictureInPictureParams(pipParams())
        } catch (e: Exception) {
            Log.w("iDroid", "PiP unavailable", e)
        }
    }

    @Suppress("DEPRECATION")
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT >= 31 || !this::panel.isInitialized || watch || isFinishing ||
            isInPictureInPictureMode || !hasPip(this) || !wantsPip()
        ) {
            return
        }
        try {
            enterPictureInPictureMode(pipParams())
        } catch (e: Exception) {
            Log.w("iDroid", "PiP unavailable", e)
        }
    }

    private fun openCameraLink() {
        if (camera != null) return
        try {
            camera = CameraLink(this) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        } catch (e: IOException) {
            Log.w("iDroidCamera", "Cannot serve camera", e)
        }
    }

    override fun onPictureInPictureModeChanged(small: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(small, config)
        if (!this::panel.isInitialized) return
        quickActions?.setActive(resumed && !small)
        if (small) {
            panel.cancelTouches()
            camera?.close()
            camera = null
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            if (panel.isPanelOn()) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (resumed) {
                openCameraLink()
                applyImmersiveMode()
                updatePip()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        quickActions?.setActive(!isInPictureInPictureMode)
        if (this::panel.isInitialized && !isInPictureInPictureMode) openCameraLink()
        updatePip()
        WindowBrightness.apply(this)
        applyImmersiveMode()
    }

    override fun onPause() {
        resumed = false
        window.peekDecorView()?.removeCallbacks(reapplyImmersive)
        pendingQuickActions = false
        quickActions?.setActive(false)
        super.onPause()
    }

    private fun volumeKey(up: Boolean, down: Boolean) {
        if (up) volUpHeld = down else volDownHeld = down
        if (chord) {
            if (!down && iosVolUp) {
                link.key(PanelLink.USAGE_POWER, false)
                link.key(PanelLink.USAGE_VOLUME_UP, false)
                iosVolUp = false
            }
            if (!volUpHeld && !volDownHeld) chord = false
            return
        }
        if (down && volUpHeld && volDownHeld) {
            chord = true
            if (iosVolDown) link.key(PanelLink.USAGE_VOLUME_DOWN, false)
            iosVolDown = false
            if (!iosVolUp) link.key(PanelLink.USAGE_VOLUME_UP, true)
            iosVolUp = true
            link.key(PanelLink.USAGE_POWER, true)
            return
        }
        link.key(if (up) PanelLink.USAGE_VOLUME_UP else PanelLink.USAGE_VOLUME_DOWN, down)
        if (up) iosVolUp = down else iosVolDown = down
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            GuestClipboard.onPanelFocus(this)
            WindowBrightness.apply(this)
            if (pendingQuickActions) {
                pendingQuickActions = false
                quickActions?.show()
            }
            applyImmersiveMode()
        } else {
            window.peekDecorView()?.removeCallbacks(reapplyImmersive)
        }
    }

    override fun onStart() {
        super.onStart()
        val app = applicationContext
        val startLink = link
        startLink.ringer(audio.ringerMode == AudioManager.RINGER_MODE_NORMAL)
        val startSound = AudioLink()
        sound = startSound
        Thread({
            val first = Setup.firstBoot(app)
            val previous = Kernel.stats
            val state = Kernel.boot(app)
            val current = Kernel.stats
            panel.observe(startLink, current, previous !== current)
            val port = Kernel.panelPort
            if (state != Kernel.State.FAILED && port > 0) {
                startLink.start(port)
                startSound.start(port + 1)
            }
            homeReady?.start()
            when {
                state == Kernel.State.FAILED -> panel.setStatus(
                    Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                    app.getString(R.string.status_failed_detail)
                )
                first -> {
                    panel.clearFailure()
                    panel.setStatus(
                        app.getString(R.string.status_first_boot),
                        app.getString(R.string.status_first_boot_detail)
                    )
                }
                Kernel.started() -> panel.clearFailure()
            }
            if (state == Kernel.State.RUNNING) BackgroundService.start(app) else BackgroundService.stop()
            if (state == Kernel.State.RUNNING && Kernel.started()) watchBoot(app)
        }, "boot").start()

        if (!isInPictureInPictureMode) openCameraLink()
        haptics = HapticLink.open(this)
        volume = VolumeLink(
            File(Kernel.home(this), "volume.sock").path,
            listener = { v -> onGuestVolume(v) },
            onConnected = if (mac) Runnable { syncMacVolume() } else null
        ).also { it.start() }
        audio.registerAudioDeviceCallback(deviceCallback, volumeHandler)
        volumeHandler.postDelayed(volumePoll, 1000)
        val ringer = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(ringerMode, ringer, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(ringerMode, ringer)
        }
        macExternal?.start()
    }

    private val ringerMode = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            link.ringer(audio.ringerMode == AudioManager.RINGER_MODE_NORMAL)
        }
    }

    private fun watchBoot(app: Context) {
        val boot = Kernel.generation()
        if (bootWatch?.isAlive == true && bootWatched == boot) return
        bootWatched = boot
        bootWatch = Thread({
            for (i in 0 until 150) {
                SystemClock.sleep(2000)
                if (!Kernel.ended()) continue
                Kernel.report(boot) { BackgroundService.stop() }
                val why = Kernel.why(app)
                Kernel.report(boot) {
                    panel.showFailure(
                        Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        why ?: app.getString(R.string.status_failed_detail)
                    )
                }
                return@Thread
            }
        }, "boot-watch").also { it.start() }
    }

    private val volumeHandler = Handler(Looper.getMainLooper())
    private val volumePoll = object : Runnable {
        override fun run() {
            panel.sampleFrames()
            val v = audio.getStreamVolume(AudioManager.STREAM_MUSIC) / maxVolume.toFloat()
            val landing = SystemClock.uptimeMillis() - guestAt < 1500
            if (!landing && (sentVolume < 0f || abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v
                volume?.set(v)
            }
            volumeHandler.postDelayed(this, 1000)
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = applyGuestVolume()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = applyGuestVolume()
    }

    private fun syncMacVolume() {
        val v = audio.getStreamVolume(AudioManager.STREAM_MUSIC) / maxVolume.toFloat()
        sentVolume = v
        volume?.set(v)
    }

    private fun onGuestVolume(v: Float) {
        guestVolume = v
        guestAt = SystemClock.uptimeMillis()
        sentVolume = v
        applyGuestVolume()
    }

    private fun applyGuestVolume() {
        val v = guestVolume
        if (v < 0f) return
        val step = (v * maxVolume).roundToInt().coerceIn(0, maxVolume)
        if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) != step) {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0)
        }
    }

    override fun onStop() {
        camera?.close()
        camera = null
        haptics?.close()
        haptics = null
        volumeHandler.removeCallbacks(volumePoll)
        panel.sampleFrames()
        audio.unregisterAudioDeviceCallback(deviceCallback)
        try { unregisterReceiver(ringerMode) } catch (_: IllegalArgumentException) {}
        volume?.stop()
        sound?.stop()
        link.stop()
        homeReady?.stop()
        macExternal?.stop()
        link = PanelLink(panel, this)
        volUpHeld = false
        volDownHeld = false
        chord = false
        iosVolUp = false
        iosVolDown = false
        panel.setLink(link)
        super.onStop()
    }

    override fun onDestroy() {
        PanelLink.trimSurfaceListener = null
        if (Kernel.onEnd === endListener) Kernel.onEnd = null
        super.onDestroy()
    }
}
