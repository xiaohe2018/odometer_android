package com.nsc.odometer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.nsc.odometer.MainActivity
import com.nsc.odometer.R
import com.nsc.odometer.location.SpeedMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 前台服务：让测速在应用切后台 / 息屏后继续。
 *
 * 通知里实时显示速度与里程，并带一个"停止"按钮。
 */
class SpeedService : Service() {

    companion object {
        private const val ACTION_START = "com.nsc.odometer.action.START"
        private const val ACTION_STOP = "com.nsc.odometer.action.STOP"

        private const val CHANNEL_ID = "speed_monitor"
        private const val NOTIFICATION_ID = 1001

        /** 通知刷新最小间隔，避免每秒都去更新通知栏。 */
        private const val NOTIFY_INTERVAL_MS = 2000L

        fun start(context: Context) {
            val intent = Intent(context, SpeedService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, SpeedService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observeJob: Job? = null
    private var lastNotifyAt = 0L

    private val notificationManager: NotificationManager
        get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                SpeedMonitor.pause()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                // 必须尽快 startForeground，否则 Android 8+ 会抛异常
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification("准备中…"),
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q)
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                    else 0
                )
                if (!SpeedMonitor.start(this)) {
                    val reason = SpeedMonitor.state.value.message ?: "无法开始测速"
                    SpeedMonitor.state.value.let {
                        notificationManager.notify(NOTIFICATION_ID, buildNotification(reason))
                    }
                }
                observeState()
            }
        }
        // 被系统回收后重启：没有 action 时也走恢复逻辑
        return START_STICKY
    }

    override fun onDestroy() {
        observeJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun observeState() {
        observeJob?.cancel()
        observeJob = scope.launch {
            SpeedMonitor.state.collectLatest { s ->
                if (!s.running) return@collectLatest
                val now = System.currentTimeMillis()
                if (now - lastNotifyAt < NOTIFY_INTERVAL_MS) return@collectLatest
                lastNotifyAt = now
                val text = String.format(
                    Locale.US,
                    "%.0f km/h · %.2f km · 最高 %.0f km/h",
                    s.speedKmh, s.distanceKm,
                    s.maxSpeedKmh
                )
                notificationManager.notify(NOTIFICATION_ID, buildNotification(text))
            }
        }
    }

    private fun buildNotification(content: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SpeedService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_speed)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(content)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }
}
