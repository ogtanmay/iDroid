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
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Quiet foreground service keeping iOS/guest processes alive while Android app is backgrounded.
 */
class BackgroundService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        val title = Device.current(this).words(getString(R.string.running_title))
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.running_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(getString(R.string.running_text))
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION, n)
            }
        } catch (e: RuntimeException) {
            Log.w("iDroid", "cannot promote BackgroundService to foreground", e)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "running"
        private const val NOTIFICATION = 2

        @Volatile
        private var running: BackgroundService? = null

        fun start(c: Context) {
            try {
                c.startForegroundService(Intent(c, BackgroundService::class.java))
            } catch (e: RuntimeException) {
                Log.w("iDroid", "cannot keep iOS running in the background", e)
            }
        }

        fun stop() {
            running?.stopSelf()
        }
    }
}
