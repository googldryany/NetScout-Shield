package com.scout.v2ray.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.scout.v2ray.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class ScoutForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "scout_bg_channel_v2"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "ACTION_START_SCOUT"
        const val ACTION_STOP = "ACTION_STOP_SCOUT"
        const val EXTRA_SPEED = "EXTRA_TARGET_SPEED"
        const val EXTRA_BS_ONLY = "EXTRA_BS_ONLY_MODE"

        var engineInstance: SmartScoutEngine? = null
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        if (engineInstance == null) {
            engineInstance = SmartScoutEngine(applicationContext)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val targetSpeed = intent.getFloatExtra(EXTRA_SPEED, 95f)
                val bsOnly = intent.getBooleanExtra(EXTRA_BS_ONLY, false)
                val label = if (bsOnly) "Идет целевой поиск ТОЛЬКО БС-шлюзов..." else "Идет общий поиск (Мир + БС)..."
                startForeground(NOTIFICATION_ID, buildNotification(label))
                engineInstance?.startScan(targetSpeed, serviceScope, bsOnlyMode = bsOnly)
            }
            ACTION_STOP -> {
                engineInstance?.stopScan()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("V2Ray Smart Scout Pro")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Фоновый сканер V2Ray Smart Scout",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
