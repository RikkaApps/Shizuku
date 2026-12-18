package moe.shizuku.manager.adb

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
import androidx.core.content.ContextCompat
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R

class AdbLoopbackService : Service() {

    companion object {
        private const val TAG = "AdbLoopbackService"
        private const val CHANNEL_ID = "adb_loopback_channel"
        private const val NOTIFICATION_ID = 2001

        private const val ACTION_RECONNECT = "moe.shizuku.manager.action.LOOPBACK_RECONNECT"
        private const val ACTION_DISCONNECT = "moe.shizuku.manager.action.LOOPBACK_DISCONNECT"
        private const val ACTION_DEEP_SLEEP = "moe.shizuku.manager.action.LOOPBACK_DEEP_SLEEP"
        private const val ACTION_UPDATE = "moe.shizuku.manager.action.LOOPBACK_UPDATE"

        @Volatile
        private var isRunning = false

        fun startIfAllowed(context: Context) {
            val intent = Intent(context, AdbLoopbackService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Throwable) {
                // On Android 14/15/16, starting FGS from background/boot may be blocked.
                Log.w(TAG, "Unable to start foreground service; continuing without FGS: ${e.message}")
            }
        }

        fun updateNotificationIfRunning(context: Context) {
            if (!isRunning) return
            try {
                val intent = Intent(context, AdbLoopbackService::class.java).apply {
                    action = ACTION_UPDATE
                }
                context.startService(intent)
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            if (!isRunning) return
            try {
                context.stopService(Intent(context, AdbLoopbackService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        startForegroundCompat(buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECONNECT -> AdbLoopbackManager.connectAndStartAsync(this, allowTlsFallback = true, isManual = true)
            ACTION_DISCONNECT -> {
                AdbLoopbackManager.disconnectByUser(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DEEP_SLEEP -> AdbLoopbackManager.enterDeepSleep(this)
            else -> updateNotification()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "startForeground failed: ${e.message}")
            stopSelf()
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.loopback_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val snapshot = AdbLoopbackManager.snapshot.value
        val statusText = when (snapshot.state) {
            LoopbackState.CONNECTED -> getString(R.string.loopback_status_connected, snapshot.port)
            LoopbackState.CONNECTING -> getString(R.string.loopback_status_connecting, snapshot.port)
            LoopbackState.WAITING_AUTH -> getString(R.string.loopback_status_waiting_auth)
            LoopbackState.DEEP_SLEEP -> getString(R.string.loopback_status_deep_sleep)
            LoopbackState.RECONNECTING -> getString(R.string.loopback_status_reconnecting, snapshot.retryAttempt)
            LoopbackState.PORT_CLOSED -> getString(R.string.loopback_status_port_closed, snapshot.port)
            LoopbackState.AUTH_DENIED -> getString(R.string.loopback_status_auth_denied)
            LoopbackState.AUTH_TIMEOUT -> getString(R.string.loopback_status_auth_timeout)
            LoopbackState.STOPPED -> getString(R.string.loopback_status_stopped)
            LoopbackState.IDLE -> getString(R.string.loopback_status_idle)
        }

        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val reconnectIntent = PendingIntent.getService(
            this, 1,
            Intent(this, AdbLoopbackService::class.java).apply { action = ACTION_RECONNECT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val disconnectIntent = PendingIntent.getService(
            this, 2,
            Intent(this, AdbLoopbackService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.home_loopback_title))
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.loopback_action_reconnect),
                    reconnectIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.loopback_action_disconnect),
                    disconnectIntent
                ).build()
            )
            .build()
    }
}
