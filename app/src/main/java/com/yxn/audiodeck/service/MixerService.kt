package com.yxn.audiodeck.service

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
import com.yxn.audiodeck.AudioDeckApp
import com.yxn.audiodeck.MainActivity
import com.yxn.audiodeck.R
import com.yxn.audiodeck.audio.AudioPrivilegeClient
import com.yxn.audiodeck.core.AudioUiState
import com.yxn.audiodeck.core.ShizukuStatus

class MixerService : Service(), AudioPrivilegeClient.Listener {
    private lateinit var client: AudioPrivilegeClient
    private lateinit var notificationManager: NotificationManager
    private var notificationStarted = false

    override fun onCreate() {
        super.onCreate()
        client = (application as AudioDeckApp).client
        notificationManager = getSystemService(NotificationManager::class.java)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification(client.state)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            notificationStarted = true
            isRunning = true
        } catch (t: Throwable) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        client.addListener(this)
        return START_STICKY
    }

    override fun onAudioStateChanged(state: AudioUiState) {
        if (!notificationStarted) return
        try {
            notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        if (::client.isInitialized) client.removeListener(this)
        notificationStarted = false
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = getString(R.string.channel_description)
        channel.setShowBadge(false)
        channel.enableLights(false)
        channel.enableVibration(false)
        channel.setSound(null, null)
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(state: AudioUiState): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val content = when {
            state.status == ShizukuStatus.READY -> {
                val output = selectedOutputLabel(state)
                val apps = state.playingUidCount
                "当前输出：$output · 正在播放应用：$apps"
            }
            state.status == ShizukuStatus.NOT_RUNNING -> "等待 Shizuku 服务；启动后自动恢复"
            state.status == ShizukuStatus.NEEDS_PERMISSION || state.status == ShizukuStatus.DENIED ->
                "需要授权 Shizuku，点按打开声控台"
            else -> "音频接口不可用，点按查看诊断"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("声控台 · 后台自动应用")
            .setContentText(content)
            .setStyle(Notification.BigTextStyle().bigText(content))
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun selectedOutputLabel(state: AudioUiState): String {
        return state.effectiveLabels.joinToString(" / ").ifBlank { "由系统自动选择" }
    }

    companion object {
        private const val CHANNEL_ID = "audiodeck_keepalive"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context): Boolean {
            try {
                val intent = Intent(context, MixerService::class.java)
                context.startForegroundService(intent)
                return true
            } catch (_: Throwable) {
                // Background start restrictions can reject this; the app retries when opened.
                return false
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, MixerService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
