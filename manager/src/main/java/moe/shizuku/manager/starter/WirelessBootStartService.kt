package moe.shizuku.manager.starter

import android.annotation.SuppressLint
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
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R
import moe.shizuku.manager.starter.WirelessAdbStarter.Result

/**
 * Starts the server after a boot through wireless debugging, for a device without root: the
 * start of [WirelessAdbStarter], in the foreground with its own notification, retried for a few
 * minutes because at boot Wi-Fi and adbd take their time.
 *
 * Direct boot aware: the settings and the key live in device-protected storage, so a start can
 * be made before the first unlock. If it cannot (no Wi-Fi yet, keystore not ready), the
 * BOOT_COMPLETED broadcast that follows the unlock asks again.
 */
class WirelessBootStartService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            stopSelf()
            return START_NOT_STICKY
        }
        createChannel()
        val notification = buildNotification(getString(R.string.notification_boot_start_working), ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        // One start at a time: LOCKED_BOOT_COMPLETED and BOOT_COMPLETED both ask.
        if (job?.isActive != true) {
            job = scope.launch {
                val result = withContext(Dispatchers.IO) { runStart() }
                finish(result)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun runStart(): Result {
        val deadline = SystemClock.elapsedRealtime() + DEADLINE_MS
        var result: Result
        while (true) {
            result = WirelessAdbStarter.attempt(this, deadline)
            if (result is Result.Started || (result as Result.Failed).final) return result
            if (SystemClock.elapsedRealtime() + RETRY_DELAY_MS >= deadline) return result
            Log.w(TAG, "Start on boot failed (${result.message}); retrying")
            delay(RETRY_DELAY_MS)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun finish(result: Result) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (result is Result.Failed) {
            Log.w(TAG, "Start on boot failed: ${result.message}")
            getSystemService(NotificationManager::class.java)?.notify(
                NOTIFICATION_ID,
                buildNotification(result.message, ongoing = false, title = getString(R.string.notification_boot_start_failed_title))
            )
        } else {
            Log.i(TAG, "Started on boot over wireless debugging")
        }
        stopSelf()
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_boot_start),
                NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @SuppressLint("LaunchActivityFromNotification")
    private fun buildNotification(text: String, ongoing: Boolean, title: String? = null): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(title ?: getString(R.string.notification_boot_start_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(ongoing)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val TAG = "WirelessBootStart"
        private const val CHANNEL_ID = "boot_start"
        private const val NOTIFICATION_ID = 7

        private const val DEADLINE_MS = 5 * 60_000L
        private const val RETRY_DELAY_MS = 10_000L

        fun start(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            context.startForegroundService(Intent(context, WirelessBootStartService::class.java))
        }
    }
}
