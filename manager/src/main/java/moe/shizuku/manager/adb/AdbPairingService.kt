package moe.shizuku.manager.adb

import android.annotation.TargetApi
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Looper
import android.os.Handler
import android.os.IBinder
import android.util.Log
import androidx.lifecycle.Observer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import rikka.core.ktx.unsafeLazy
import java.net.ConnectException

@TargetApi(Build.VERSION_CODES.R)
class AdbPairingService : Service() {

    companion object {

        const val notificationChannel = "adb_pairing"

        private const val tag = "AdbPairingService"

        private const val notificationId = 1
        private const val replyRequestId = 1
        private const val stopRequestId = 2
        private const val retryRequestId = 3
        private const val startAction = "start"
        private const val stopAction = "stop"
        private const val replyAction = "reply"
        private const val remoteInputResultKey = "paring_code"
        private const val portKey = "paring_code"

        /** How long pairing may wait for the code before the service stops by itself. */
        private const val LIMIT_MS = 10 * 60_000L

        fun startIntent(context: Context): Intent {
            return Intent(context, AdbPairingService::class.java).setAction(startAction)
        }

        private fun stopIntent(context: Context): Intent {
            return Intent(context, AdbPairingService::class.java).setAction(stopAction)
        }

        private fun replyIntent(context: Context, port: Int): Intent {
            return Intent(context, AdbPairingService::class.java).setAction(replyAction).putExtra(portKey, port)
        }
    }

    private var adbMdns: AdbMdns? = null

    private val observer = Observer<Int> { port ->
        Log.i(tag, "Pairing service port: $port")
        if (port <= 0) return@Observer

        // Called on the discovery's own threads, several at once on recent versions: the
        // notification and the actions it builds once are made on the main thread only.
        handler.post {
            // Stopped since: the notification says so, and keeps its retry.
            if (stopped) return@post
            // Since the service could be killed before user finishing input,
            // we need to put the port into Intent
            val notification = createInputNotification(port)

            getSystemService(NotificationManager::class.java).notify(notificationId, notification)
        }
    }

    private var started = false

    private val handler = Handler(Looper.getMainLooper())

    /** The service's own time limit, counted again from each start or code. */
    private val limit = Runnable { stopForLimit() }

    /** Main, so the result is handled on the thread that owns the service's state, and cancelled with it. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pairing: Job? = null

    /** The pairing under way, to end it with the service: it may be waiting on its socket. */
    @Volatile
    private var activeClient: AdbPairingClient? = null

    /** Set once the service is stopping: a pairing that has not connected yet does not, then. */
    @Volatile
    private var stopped = false

    override fun onCreate() {
        super.onCreate()

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                notificationChannel,
                getString(R.string.notification_channel_adb_pairing),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setSound(null, null)
                setShowBadge(false)
                setAllowBubbles(false)
            })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = when (intent?.action) {
            startAction -> {
                // A start, a retry among them, can reach the instance that is stopping: it
                // searches and pairs again, instead of dropping every port and code it gets.
                stopped = false
                onStart()
            }
            replyAction -> {
                stopped = false
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(remoteInputResultKey) ?: ""
                val port = intent.getIntExtra(portKey, -1)
                if (port != -1) {
                    onInput(code.toString(), port)
                } else {
                    onStart()
                }
            }
            stopAction -> {
                // All of it, now: the search, the time limit, and a pairing under way, whose
                // socket would otherwise stay open until the service is destroyed.
                stopped = true
                handler.removeCallbacks(limit)
                pairing?.cancel()
                activeClient?.abort()
                stopSearch()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                return START_NOT_STICKY
            }
        }
        if (notification != null) {
            handler.removeCallbacks(limit)
            handler.postDelayed(limit, LIMIT_MS)
            try {
                startForeground(notificationId, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST)
            } catch (e: Throwable) {
                Log.e(tag, "startForeground failed", e)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && e is ForegroundServiceStartNotAllowedException) {
                    getSystemService(NotificationManager::class.java).notify(notificationId, notification)
                }
            }
        }
        // Not delivered again if the process dies: pairing needs the user there, and the reply
        // holds the pairing code, which the system would keep, and try again once spent.
        return START_NOT_STICKY
    }

    private fun startSearch() {
        if (started) return
        started = true
        adbMdns = AdbMdns(this, AdbMdns.TLS_PAIRING, observer).apply { start() }
    }

    private fun stopSearch() {
        if (!started) return
        started = false
        adbMdns?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(limit)
        stopSearch()
        stopped = true
        // Cancelling does not reach a pairing blocked on its socket.
        activeClient?.abort()
        scope.cancel()
    }

    /**
     * Called by the system when a foreground service runs past what its type allows. The type
     * in use has no such limit; this is so that one never turns into "not responding" again.
     */
    override fun onTimeout(startId: Int) {
        stopForLimit(fromSystem = true)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForLimit(fromSystem = true)
    }

    /**
     * Stops searching and waiting, and says so, with a way to start again. When the system says
     * the time is up, at once: it ends a service that is still there seconds later.
     */
    private fun stopForLimit(fromSystem: Boolean = false) {
        if (!fromSystem && pairing?.isActive == true) {
            // A code being checked right now is given its few seconds.
            handler.postDelayed(limit, 30_000L)
            return
        }
        handler.removeCallbacks(limit)
        // Cancelled first: the pairing ended by the abort would otherwise come back to report
        // its failure, with its stack trace, over the notification below and its retry.
        stopped = true
        pairing?.cancel()
        activeClient?.abort()
        Log.i(tag, "Pairing stopped after its time limit")
        stopSearch()
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).notify(
            notificationId,
            Notification.Builder(this, notificationChannel)
                .setColor(getColor(R.color.notification))
                .setSmallIcon(R.drawable.ic_system_icon)
                .setContentTitle(getString(R.string.notification_adb_pairing_stopped_title))
                .setContentText(getString(R.string.notification_adb_pairing_stopped_text))
                .setStyle(Notification.BigTextStyle().bigText(getString(R.string.notification_adb_pairing_stopped_text)))
                .addAction(retryNotificationAction)
                .build()
        )
        stopSelf()
    }

    private fun onStart(): Notification {
        startSearch()
        return searchingNotification
    }

    private fun onInput(code: String, port: Int): Notification {
        // A code sent twice is one pairing: the second exchange would spend the code the first
        // one is using.
        if (pairing?.isActive == true) return workingNotification

        pairing = scope.launch {
            val host = "127.0.0.1"
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val key = AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
                    // Stopped while the key was made, when there was no client yet to abort: it
                    // would still connect and spend the code.
                    ensureActive()
                    if (stopped) throw CancellationException("stopped")
                    AdbPairingClient(host, port, code, key).use {
                        activeClient = it
                        try {
                            // Stopped between the check above and now: the stop found no client.
                            if (stopped) it.abort()
                            it.start()
                        } finally {
                            activeClient = null
                        }
                    }
                }
            }
            if (stopped || !isActive) return@launch
            result.exceptionOrNull()?.printStackTrace()
            handleResult(result.getOrDefault(false), result.exceptionOrNull())
        }

        return workingNotification
    }

    private fun handleResult(success: Boolean, exception: Throwable?) {
        // Done, either way: a port found now, or the time limit, would put its own
        // notification over the result.
        stopped = true
        handler.removeCallbacks(limit)
        stopSearch()

        stopForeground(STOP_FOREGROUND_REMOVE)

        val title: String
        val text: String?

        if (success) {
            Log.i(tag, "Pair succeed")

            title = getString(R.string.notification_adb_pairing_succeed_title)
            text = getString(R.string.notification_adb_pairing_succeed_text)

            stopSearch()
        } else {
            title = getString(R.string.notification_adb_pairing_failed_title)

            text = when (exception) {
                is ConnectException -> {
                    getString(R.string.cannot_connect_port)
                }
                is AdbInvalidPairingCodeException -> {
                    getString(R.string.paring_code_is_wrong)
                }
                is AdbKeyException -> {
                    getString(R.string.adb_error_key_store)
                }
                else -> {
                    exception?.let { Log.getStackTraceString(it) }
                }
            }

            if (exception != null) {
                Log.w(tag, "Pair failed", exception)
            } else {
                Log.w(tag, "Pair failed")
            }
        }

        getSystemService(NotificationManager::class.java).notify(
            notificationId,
            Notification.Builder(this, notificationChannel)
                .setColor(getColor(R.color.notification))
                .setSmallIcon(R.drawable.ic_system_icon)
                .setContentTitle(title)
                .setContentText(text)
                /*.apply {
                    if (!success) {
                        addAction(retryNotificationAction)
                    }
                }*/
                .build()
        )
        stopSelf()
    }

    private val stopNotificationAction by unsafeLazy {
        val pendingIntent = PendingIntent.getService(
            this,
            stopRequestId,
            stopIntent(this),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_IMMUTABLE
            else
                0
        )

        Notification.Action.Builder(
            null,
            getString(R.string.notification_adb_pairing_stop_searching),
            pendingIntent
        )
            .build()
    }

    private val retryNotificationAction by unsafeLazy {
        // Foreground, because the service has stopped itself by the time this is tapped and an
        // ordinary start from the background is refused from Android 8 on.
        val pendingIntent = PendingIntent.getForegroundService(
            this,
            retryRequestId,
            startIntent(this),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_IMMUTABLE
            else
                0
        )

        Notification.Action.Builder(
            null,
            getString(R.string.notification_adb_pairing_retry),
            pendingIntent
        )
            .build()
    }

    private val replyNotificationAction by unsafeLazy {
        val remoteInput = RemoteInput.Builder(remoteInputResultKey).run {
            setLabel(getString(R.string.dialog_adb_pairing_paring_code))
            build()
        }

        val pendingIntent = PendingIntent.getForegroundService(
            this,
            replyRequestId,
            replyIntent(this, -1),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else
                PendingIntent.FLAG_UPDATE_CURRENT
        )

        Notification.Action.Builder(
            null,
            getString(R.string.notification_adb_pairing_input_paring_code),
            pendingIntent
        )
            .addRemoteInput(remoteInput)
            .build()
    }

    private fun replyNotificationAction(port: Int): Notification.Action {
        // Ensure pending intent is created
        val action = replyNotificationAction

        PendingIntent.getForegroundService(
            this,
            replyRequestId,
            replyIntent(this, port),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else
                PendingIntent.FLAG_UPDATE_CURRENT
        )

        return action
    }

    private val searchingNotification by unsafeLazy {
        Notification.Builder(this, notificationChannel)
            .setColor(getColor(R.color.notification))
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.notification_adb_pairing_searching_for_service_title))
            .addAction(stopNotificationAction)
            .build()
    }

    private fun createInputNotification(port: Int): Notification {
        return Notification.Builder(this, notificationChannel)
            .setColor(getColor(R.color.notification))
            .setContentTitle(getString(R.string.notification_adb_pairing_service_found_title))
            // The port found, to compare with the one the pairing dialog in Settings shows: any app
            // can announce a pairing service, and the last one announced is the one used.
            .setSubText(":$port")
            .setSmallIcon(R.drawable.ic_system_icon)
            .addAction(replyNotificationAction(port))
            .build()
    }

    private val workingNotification by unsafeLazy {
        Notification.Builder(this, notificationChannel)
            .setColor(getColor(R.color.notification))
            .setContentTitle(getString(R.string.notification_adb_pairing_working_title))
            .setSmallIcon(R.drawable.ic_system_icon)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}
