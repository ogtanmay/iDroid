// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * Foreground service driving FirmwareDownload and FirmwareInstall in sequence.
 */
class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    private val update: Runnable = object : Runnable {
        override fun run() {
            if (running == null) return
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION, notification())
            main.postDelayed(this, 1000)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (PAUSE == action) {
            if (localRun) {
                cancelled = true
                installing?.stop()
                return START_NOT_STICKY
            }
            if (installing != null) return START_NOT_STICKY
            val r = running
            if (r != null) r.stop() else stopSelf()
            return START_NOT_STICKY
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION, notification())
            }
        } catch (e: RuntimeException) {
            Log.w("iDroid", "firmware download: not let into the foreground", e)
        }

        if (running != null) return START_NOT_STICKY
        val d = FirmwareDownload(this)
        running = d
        val local = intent?.data
        localRun = local != null
        cancelled = false

        wake = getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iDroid:download")
            ?.apply { acquire(4 * 60 * 60 * 1000L) }
        @Suppress("DEPRECATION")
        wifi = getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "iDroid:download")
            ?.apply { if (local == null) acquire() }

        Thread({
            try {
                if (local != null) {
                    val inst = FirmwareInstall(this, local)
                    installing = inst
                    if (!cancelled && !Kernel.hasFirmware(this)) inst.run()
                } else {
                    if (!FirmwareDownload.downloaded(this)) d.run()
                    else FirmwareDownload.status.phase = FirmwareDownload.Phase.DONE
                    if (FirmwareDownload.status.phase == FirmwareDownload.Phase.DONE && !Kernel.hasFirmware(this)) {
                        val inst = FirmwareInstall(this)
                        installing = inst
                        inst.run()
                    }
                }
            } finally {
                main.post {
                    running = null
                    installing = null
                    localRun = false
                    wake?.let { if (it.isHeld) it.release() }
                    wifi?.let { if (it.isHeld) it.release() }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION)
                    stopSelf()
                }
            }
        }, "firmware-download").start()

        main.postDelayed(update, 1000)
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val s = FirmwareDownload.status
        val install = installing != null
        val text: String
        val permille: Int
        if (install) {
            val i = FirmwareInstall.status
            val tot = FirmwareInstall.total().coerceAtLeast(1L)
            permille = (i.done * 1000 / tot).toInt().coerceIn(0, 1000)
            text = "${FirmwareInstall.installStep(this)} · ${permille / 10} % · ${FirmwareInstall.progressDetail(this)}"
        } else {
            val tot = FirmwareDownload.total(this).coerceAtLeast(1L)
            permille = (s.done * 1000 / tot).toInt().coerceIn(0, 1000)
            var t = getString(R.string.firmware_progress, Setup.bytes(s.done), Setup.bytes(tot))
            if (s.phase == FirmwareDownload.Phase.DOWNLOADING && s.speed > 0) {
                t += " · " + getString(
                    R.string.firmware_speed,
                    Setup.bytes(s.speed.toLong()),
                    Setup.duration(this, ((tot - s.done) / s.speed).toLong())
                )
            }
            text = t
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SetupActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val pause = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).setAction(PAUSE),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(Device.current(this).words(getString(if (install) R.string.notification_title_install else R.string.notification_title)))
            .setContentText(text)
            .setProgress(1000, permille, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (!install || localRun) {
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                    getString(R.string.firmware_pause),
                    pause
                ).build()
            )
        }
        return b.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val START = "dev.idroid.panel.download.START"
        const val PAUSE = "dev.idroid.panel.download.PAUSE"
        private const val CHANNEL = "download"
        private const val NOTIFICATION = 1

        @Volatile
        private var running: FirmwareDownload? = null

        @Volatile
        private var installing: FirmwareInstall? = null

        @Volatile
        private var localRun = false

        @Volatile
        private var cancelled = false

        fun localRunning(): Boolean = localRun

        fun startLocal(c: Context, uri: Uri) {
            c.startService(
                Intent(c, DownloadService::class.java)
                    .setAction(START)
                    .setData(uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        }

        fun start(c: Context) {
            c.startService(Intent(c, DownloadService::class.java).setAction(START))
        }

        fun pause(c: Context) {
            c.startService(Intent(c, DownloadService::class.java).setAction(PAUSE))
        }

        fun running(): Boolean = running != null

        fun installing(): Boolean = installing != null
    }
}
