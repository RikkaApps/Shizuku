package moe.shizuku.manager.starter

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import com.topjohnwu.superuser.Shell
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.shizuku.Shizuku

/**
 * Brings the server back when it stops, whatever stopped it, the same way it was last started
 * (root, or wireless debugging through [WirelessAdbStarter]).
 *
 * Kept light on purpose: no service and no notification. Two triggers ask for a check:
 *  - a repeating alarm, held by the system so that it fires even when this app's process is
 *    gone. It does not wake the device: a server nobody can use while the screen is off can wait
 *    for the next time the device is awake;
 *  - the server's binder dying while this app's process is alive. It is noticed at once only
 *    while the process also runs: a frozen one, as apps in the background are from Android 11
 *    on, is told once it is thawed, or by the alarm before that.
 *
 * It only looks after a server that has run since this boot (start on boot decides whether one
 * runs after a reboot), and the Stop button pauses it until the server is next started.
 */
class ServerWatchdog : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // An update takes this app's alarms with it.
            if (isWatching(app)) arm(app)
            return
        }
        val pending = goAsync()
        scope.launch {
            try {
                check(app)
            } catch (e: Throwable) {
                Log.w(TAG, "Check failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "ShizukuWatchdog"

        /**
         * One binder ping, at most this often, and only while the device is awake. Each one
         * starts this app's process when it is not running, or thaws it: a death while it runs
         * is seen at once (see [checkSoon]), so this is for the others.
         */
        private const val INTERVAL_MS = 15 * 60_000L

        /**
         * How long a process that has just started waits for the server to hand it the binder,
         * which a running server does at once. Too short and a healthy server would be taken
         * for a dead one, and a restart replaces it.
         */
        private const val BINDER_GRACE_MS = 8_000L

        /** The whole restart has to fit in a broadcast's time. */
        private const val RESTART_BUDGET_MS = 40_000L

        /** No restart sooner than this after the last one: a server that dies at once is not
         * restarted in a loop. */
        private const val MIN_RESTART_GAP_MS = 60_000L

        private const val KEY_PAUSED = "watchdog_paused"
        private const val KEY_BOOT_COUNT = "watchdog_boot_count"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val lock = Mutex()

        @Volatile
        private var lastRestartAt = 0L

        /** The starts the user has made from this app that are not done yet. */
        private val startsUnderWay = AtomicInteger()

        /** When the last of them was done, in elapsed realtime, or 0. */
        @Volatile
        private var lastStartDoneAt = 0L

        /**
         * A start the user has made begins, until what is returned is closed. The old server's
         * death is part of it, and is no reason for a second start on top: that one would
         * replace the server the first has just started.
         */
        fun startUnderWay(): Closeable {
            startsUnderWay.incrementAndGet()
            val done = AtomicBoolean()
            return Closeable {
                if (done.compareAndSet(false, true)) {
                    lastStartDoneAt = SystemClock.elapsedRealtime()
                    startsUnderWay.decrementAndGet()
                }
            }
        }

        /** Whether one is being made, or its server may still be on its way here. */
        private fun isStartUnderWay(): Boolean {
            if (startsUnderWay.get() > 0) return true
            val doneAt = lastStartDoneAt
            return doneAt != 0L && SystemClock.elapsedRealtime() - doneAt < BINDER_GRACE_MS
        }

        private fun pendingIntent(context: Context): PendingIntent =
            PendingIntent.getBroadcast(
                context, 0, Intent(context, ServerWatchdog::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        private fun bootCount(context: Context): Int =
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

        /** Whether there is a server to look after: started since this boot and not stopped. */
        private fun isWatching(context: Context): Boolean {
            val prefs = ShizukuSettings.getState() ?: return false
            return !prefs.getBoolean(KEY_PAUSED, false)
                    && prefs.getInt(KEY_BOOT_COUNT, -2) == bootCount(context)
        }

        /** The server is running: look after it from now on. */
        @JvmStatic
        fun onServerStarted(context: Context) {
            if (UserHandleCompat.myUserId() > 0) return
            ShizukuSettings.getState()?.edit {
                putBoolean(KEY_PAUSED, false)
                putInt(KEY_BOOT_COUNT, bootCount(context))
            }
            arm(context)
        }

        /** The user stopped the server: leave it stopped until it is next started. */
        @JvmStatic
        fun onStoppedByUser(context: Context) {
            ShizukuSettings.getState()?.edit(commit = true) { putBoolean(KEY_PAUSED, true) }
            runCatching { context.getSystemService(AlarmManager::class.java)?.cancel(pendingIntent(context)) }
        }

        /** The binder died in this process: check now rather than at the next alarm. */
        @JvmStatic
        fun checkSoon(context: Context) {
            if (!isWatching(context)) return
            context.sendBroadcast(Intent(context, ServerWatchdog::class.java))
        }

        private fun arm(context: Context) {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            try {
                alarms.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME,
                    SystemClock.elapsedRealtime() + INTERVAL_MS,
                    INTERVAL_MS,
                    pendingIntent(context)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Could not arm the watchdog", e)
            }
        }

        private suspend fun check(context: Context) {
            // One that is running already does the same work. Waiting for it here would spend
            // this broadcast's own time, and two in a row are more than a broadcast is given.
            if (!lock.tryLock()) return
            try {
                checkLocked(context)
            } finally {
                lock.unlock()
            }
        }

        private suspend fun checkLocked(context: Context) = run {
            if (UserHandleCompat.myUserId() > 0 || !isWatching(context)) return@run

            // A process that has just started holds no binder yet; a running server sends it.
            if (WirelessAdbStarter.awaitBinder(BINDER_GRACE_MS)) return@run
            if (!isWatching(context)) return@run // stopped meanwhile
            if (isStartUnderWay()) return@run // the user's own; the next alarm sees how it went

            val now = SystemClock.elapsedRealtime()
            if (lastRestartAt != 0L && now - lastRestartAt < MIN_RESTART_GAP_MS) return@run
            lastRestartAt = now

            when (ShizukuSettings.getLastLaunchMode()) {
                LaunchMethod.ROOT -> {
                    Log.w(TAG, "Server is not running; restarting it with root")
                    // On its own job: su can wait on a prompt, and a blocking call cannot be cut
                    // short. This broadcast stops waiting at the budget; the restart goes on.
                    val restart = scope.async {
                        if (Shell.getShell().isRoot) {
                            Shell.cmd(StartToken.rootCommand(context)).exec()
                            true
                        } else {
                            Shell.getCachedShell()?.close()
                            false
                        }
                    }
                    val result = withTimeoutOrNull(RESTART_BUDGET_MS) { restart.await() }
                    Log.w(TAG, when (result) {
                        true -> "Restarted with root"
                        false -> "Restart failed: no root"
                        null -> "Restart with root still running after ${RESTART_BUDGET_MS / 1000} s"
                    })
                }

                LaunchMethod.ADB -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                        || !WirelessAdbStarter.isSupported(context)) return@run
                    Log.w(TAG, "Server is not running; restarting it over wireless debugging")
                    val result = withTimeoutOrNull(RESTART_BUDGET_MS) {
                        // Turning debugging off ends the server too: that is the user's choice, and
                        // it is not undone by turning wireless debugging back on.
                        WirelessAdbStarter.attempt(
                            context, SystemClock.elapsedRealtime() + RESTART_BUDGET_MS, turnOn = false
                        )
                    }
                    Log.w(TAG, when (result) {
                        is WirelessAdbStarter.Result.Started -> "Restarted"
                        is WirelessAdbStarter.Result.Failed -> "Restart failed: ${result.message}"
                        null -> "Restart timed out"
                    })
                }

                else -> Unit
            }
        }
    }
}
