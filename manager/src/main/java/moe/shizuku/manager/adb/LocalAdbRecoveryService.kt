package moe.shizuku.manager.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.starter.Starter
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import kotlin.coroutines.coroutineContext

class LocalAdbRecoveryService : Service() {

    companion object {
        const val PORT = 5555

        private const val TAG = "LocalAdbRecovery"
        private const val ACTION_START = "moe.shizuku.manager.action.START_LOCAL_ADB_RECOVERY"
        private const val CHANNEL_ID = "local_adb_recovery"
        private const val NOTIFICATION_ID = 1002
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 5_000
        private const val STARTUP_GRACE_MS = 15_000L
        private const val SERVER_PROBE_COMMAND =
            "if [ -x /system/bin/pidof ] || [ -x /system/bin/ps ]; then " +
                    "if /system/bin/pidof shizuku_server >/dev/null 2>&1 || " +
                    "/system/bin/ps -A 2>/dev/null | grep -q '[s]hizuku_server'; " +
                    "then echo RUNNING; else echo ABSENT; fi; else echo UNKNOWN; fi"
        private const val START_IF_ABSENT_COMMAND =
            "if /system/bin/pidof shizuku_server >/dev/null 2>&1 || " +
                    "/system/bin/ps -A 2>/dev/null | grep -q '[s]hizuku_server'; " +
                    "then echo ALREADY_RUNNING; else ${Starter.internalCommand}; fi"

        private const val KEY_ENABLED = "local_adb_recovery_enabled"

        fun isEnabled(): Boolean =
            ShizukuSettings.getPreferences().getBoolean(KEY_ENABLED, false)

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context.applicationContext,
                Intent(context, LocalAdbRecoveryService::class.java).setAction(ACTION_START)
            )
        }

        fun ensureStarted(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (isEnabled()) stop(context)
            } else if (isEnabled()) {
                start(context)
            }
        }

        fun stop(context: Context) {
            ShizukuSettings.getPreferences().edit().putBoolean(KEY_ENABLED, false).apply()
            context.stopService(Intent(context, LocalAdbRecoveryService::class.java))
        }
    }

    private enum class ServerProcessState {
        RUNNING,
        ABSENT,
        UNKNOWN
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    private var recoveryJob: Job? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        wakeups.trySend(Unit)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        wakeups.trySend(Unit)
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            stop(this)
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            ShizukuSettings.getPreferences().edit().putBoolean(KEY_ENABLED, true).apply()
        } else if (!isEnabled()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        startForeground(NOTIFICATION_ID, notification(R.string.notification_tcp_recovery_waiting_adb))
        if (recoveryJob?.isActive != true) {
            recoveryJob = scope.launch { supervise() }
        }
        return START_STICKY
    }

    private suspend fun supervise() {
        var retryDelayMs = 1_000L
        var launchAttemptAt: Long? = null

        while (coroutineContext.isActive && isEnabled()) {
            if (Shizuku.pingBinder()) {
                launchAttemptAt = null
                retryDelayMs = 1_000L
                updateNotification(R.string.notification_tcp_recovery_running)
                awaitWakeup(5_000L)
                continue
            }

            try {
                when (probeServerProcess()) {
                    ServerProcessState.RUNNING -> {
                        updateNotification(R.string.notification_tcp_recovery_waiting_server)
                        awaitWakeup(2_000L)
                    }
                    ServerProcessState.UNKNOWN -> {
                        updateNotification(R.string.notification_tcp_recovery_waiting_adb)
                        awaitWakeup(retryDelayMs)
                        retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000L)
                    }
                    ServerProcessState.ABSENT -> {
                        val now = SystemClock.elapsedRealtime()
                        val startedAt = launchAttemptAt
                        if (startedAt != null) {
                            if (now - startedAt < STARTUP_GRACE_MS) {
                                awaitWakeup(1_000L)
                                continue
                            }
                            launchAttemptAt = null
                            retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000L)
                            awaitWakeup(retryDelayMs)
                            continue
                        }

                        updateNotification(R.string.notification_tcp_recovery_starting)
                        launchAttemptAt = now
                        startServerIfAbsent()
                        awaitWakeup(1_000L)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Could not check or start Shizuku through local ADB", e)
                updateNotification(R.string.notification_tcp_recovery_waiting_adb)
                awaitWakeup(retryDelayMs)
                retryDelayMs = (retryDelayMs * 2).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun probeServerProcess(): ServerProcessState {
        val result = runAdbShell(SERVER_PROBE_COMMAND).trim()
        return when {
            "RUNNING" in result -> ServerProcessState.RUNNING
            "ABSENT" in result -> ServerProcessState.ABSENT
            else -> ServerProcessState.UNKNOWN
        }
    }

    private suspend fun startServerIfAbsent() {
        runAdbShell(START_IF_ABSENT_COMMAND)
    }

    private suspend fun runAdbShell(command: String): String {
        val output = ByteArrayOutputStream()
        val key = AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
        AdbClient(
            "127.0.0.1",
            PORT,
            key,
            CONNECT_TIMEOUT_MS,
            READ_TIMEOUT_MS
        ).use { client ->
            client.connect()
            client.shellCommand(command) { data ->
                if (output.size() < 16_384) {
                    output.write(data, 0, minOf(data.size, 16_384 - output.size()))
                }
            }
        }
        return String(output.toByteArray(), StandardCharsets.UTF_8)
    }

    private suspend fun awaitWakeup(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) {
            wakeups.receive()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_tcp_recovery),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
        )
    }

    private fun notification(message: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_wadb_24)
            .setContentTitle(getString(R.string.notification_tcp_recovery_title))
            .setContentText(getString(message))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun updateNotification(message: Int) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification(message))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        scope.cancel()
        wakeups.close()
        super.onDestroy()
    }
}
