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
 * Started on BOOT_COMPLETED, after the first unlock: before it, wireless debugging is not turned
 * on for a device nobody has unlocked yet.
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
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            // Refused at boot on some devices (battery restrictions, a stopped app): the app
            // crashed on it. Stopped now, before the system ends the app for a foreground
            // service that never went to the foreground.
            Log.w(TAG, "Start on boot not allowed to run in the foreground", e)
            stopSelf()
            return START_NOT_STICKY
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

    /**
     * Called when a foreground service runs past what its type allows. The type in use has no
     * limit today; one that comes ends the app if the service is still there seconds later.
     */
    override fun onTimeout(startId: Int) {
        stopNow()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopNow()
    }

    private fun stopNow() {
        Log.w(TAG, "Start on boot stopped: out of time")
        job?.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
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
            try {
                context.startForegroundService(Intent(context, WirelessBootStartService::class.java))
            } catch (e: Exception) {
                // A start from the background that the system refuses: the boot receiver
                // crashed the app on it.
                Log.w(TAG, "Start on boot could not be started", e)
            }
        }
    }
}
