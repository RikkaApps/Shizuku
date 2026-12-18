package moe.shizuku.manager.auto

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.manager.receiver.BootCompleteReceiver
import moe.shizuku.manager.starter.Starter
import rikka.shizuku.Shizuku
import java.util.Collections

/**
 * Shared controller for the optional wireless-debugging auto-resume feature.
 *
 * This fork keeps upstream's package name, permission model and server, but
 * makes the ADB/Wireless debugging boot path usable without opening the app:
 * the manager already holds WRITE_SECURE_SETTINGS and its paired ADB key, so
 * it can re-enable Wireless debugging, discover the fresh TLS port and start
 * the server through localhost ADB on its own.
 */
object AutoResume {
    const val TAG = "ShizukuAutoResume"
    const val CHANNEL_ID = "shizuku_auto_resume"
    const val NOTIFICATION_ID = 1002
    const val JOB_ID = 1002

    const val ACTION_SET_AUTO_RESUME = "moe.shizuku.manager.action.SET_AUTO_RESUME"
    const val ACTION_RESUME = "moe.shizuku.manager.action.AUTO_RESUME_START"
    const val ACTION_DISABLE = "moe.shizuku.manager.action.AUTO_RESUME_DISABLE"
    const val EXTRA_ENABLED = "enabled"

    private const val WRITE_SECURE_SETTINGS = Manifest.permission.WRITE_SECURE_SETTINGS
    private const val CONSOLE_PACKAGE = "com.holybits.termuxdesktop"

    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun isEnabled(context: Context): Boolean = ShizukuSettings.getAutoResume()

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun hasStoredAdbKey(): Boolean =
        PreferenceAdbKeyStore(ShizukuSettings.getPreferences()).hasKey()

    fun canRun(context: Context): Boolean =
        isSupported() && hasPermission(context) && hasStoredAdbKey()

    fun hasWifi(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)

    fun setEnabled(context: Context, enabled: Boolean) {
        ShizukuSettings.setAutoResume(enabled)
        if (enabled) {
            if (ShizukuSettings.getLastLaunchMode() == LaunchMethod.UNKNOWN) {
                ShizukuSettings.setLastLaunchMode(LaunchMethod.ADB)
            }
            val receiver = ComponentName(context, BootCompleteReceiver::class.java)
            runCatching {
                context.packageManager.setComponentEnabledSetting(
                    receiver,
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP,
                )
            }
            AutoResumeScheduler.schedule(context)
            startService(context)
        } else {
            stopService(context)
            AutoResumeScheduler.cancel(context)
        }
    }

    fun startService(context: Context) {
        if (!isEnabled(context)) return
        val intent = Intent(context, AutoResumeService::class.java).setAction(ACTION_RESUME)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to start auto-resume service; periodic watchdog remains", t)
        }
    }

    fun stopService(context: Context) {
        runCatching { context.stopService(Intent(context, AutoResumeService::class.java)) }
        runCatching {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(NOTIFICATION_ID)
        }
    }

    fun isAllowedControlSender(uid: Int, packages: Array<String>?): Boolean {
        if (uid == android.os.Process.myUid()
            || uid == android.os.Process.SHELL_UID
            || uid == android.os.Process.SYSTEM_UID
            || uid == 0) {
            return true
        }
        return packages?.contains(CONSOLE_PACKAGE) == true
    }
}

object AutoResumeScheduler {
    fun schedule(context: Context) {
        if (!AutoResume.isSupported()) return
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(context, AutoResumeJobService::class.java)
        val builder = JobInfo.Builder(AutoResume.JOB_ID, component)
            .setPersisted(true)
            .setPeriodic(15 * 60 * 1000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            builder.setRequiredNetwork(request)
        } else {
            builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
        }
        runCatching { scheduler.schedule(builder.build()) }
            .onFailure { Log.w(AutoResume.TAG, "Unable to schedule auto-resume watchdog", it) }
    }

    fun cancel(context: Context) {
        runCatching {
            context.getSystemService(JobScheduler::class.java)?.cancel(AutoResume.JOB_ID)
        }
    }
}

class AutoResumeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastState: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat(buildNotification(getString(R.string.notification_auto_resume_active)))
        registerNetworkCallback()
        scope.launch { runLoop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == AutoResume.ACTION_DISABLE) {
            ShizukuSettings.setAutoResume(false)
            AutoResumeScheduler.cancel(this)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!AutoResume.isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        wake.trySend(Unit)
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        scope.cancel()
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(AutoResume.NOTIFICATION_ID)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private suspend fun runLoop() {
        var backoffMs = 5_000L
        while (scope.isActive) {
            if (!AutoResume.isEnabled(this)) {
                stopSelf()
                return
            }
            if (Shizuku.pingBinder()) {
                ShizukuSettings.setLastLaunchMode(LaunchMethod.ADB)
                setState("active")
                backoffMs = 5_000L
                withTimeoutOrNull(10_000L) { wake.receive() }
                continue
            }
            if (!AutoResume.isSupported() || !AutoResume.hasPermission(this)) {
                setState("permission")
                withTimeoutOrNull(15_000L) { wake.receive() }
                continue
            }
            if (!AutoResume.hasStoredAdbKey()) {
                setState("pair")
                withTimeoutOrNull(60_000L) { wake.receive() }
                continue
            }
            if (!AutoResume.hasWifi(this)) {
                setState("wifi")
                withTimeoutOrNull(10_000L) { wake.receive() }
                continue
            }

            drainWake()
            setState("working")
            val ok = AutoResumeEngine.attempt(this)
            if (ok) {
                ShizukuSettings.setLastLaunchMode(LaunchMethod.ADB)
                setState("active")
                backoffMs = 5_000L
            } else {
                setState("retry")
                val wait = backoffMs
                backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
                withTimeoutOrNull(wait) { wake.receive() }
            }
        }
    }

    private fun drainWake() {
        while (wake.tryReceive().isSuccess) {
            // Drain stale network callbacks so they do not cause back-to-back toggles.
        }
    }

    private fun setState(state: String) {
        if (state == lastState) return
        lastState = state
        val text = when (state) {
            "active" -> R.string.notification_auto_resume_active
            "working" -> R.string.notification_auto_resume_restarting
            "wifi" -> R.string.notification_auto_resume_waiting_wifi
            "permission" -> R.string.notification_auto_resume_permission
            "pair" -> R.string.notification_auto_resume_pair
            else -> R.string.notification_auto_resume_retry
        }
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(AutoResume.NOTIFICATION_ID, buildNotification(getString(text)))
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return@runCatching
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    wake.trySend(Unit)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    wake.trySend(Unit)
                }

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties,
                ) {
                    wake.trySend(Unit)
                }

                override fun onLost(network: Network) {
                    wake.trySend(Unit)
                }
            }
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        }.onFailure {
            Log.w(AutoResume.TAG, "Unable to watch Wi-Fi state", it)
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback
        networkCallback = null
        if (callback == null) return
        runCatching {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                AutoResume.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(AutoResume.NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disableIntent = Intent(this, AutoResumeService::class.java)
            .setAction(AutoResume.ACTION_DISABLE)
        val disable = PendingIntent.getService(
            this,
            1,
            disableIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, AutoResume.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.notification_auto_resume_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, getString(R.string.notification_auto_resume_turn_off), disable)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(AutoResume.CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            AutoResume.CHANNEL_ID,
            getString(R.string.notification_channel_auto_resume),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_auto_resume_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}

object AutoResumeEngine {
    private val mutex = Mutex()
    private const val TAG = AutoResume.TAG
    private const val WAKE_LOCK_TIMEOUT_MS = 90_000L

    suspend fun attempt(context: Context): Boolean {
        if (Shizuku.pingBinder()) return true
        mutex.lock()
        try {
            if (Shizuku.pingBinder()) return true
            val wakeLock = runCatching {
                context.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Shizuku:auto-resume")
                    ?.apply { acquire(WAKE_LOCK_TIMEOUT_MS) }
            }.getOrNull()
            try {
                return withContext(Dispatchers.IO) {
                    attemptLocked(context)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Auto-resume attempt failed", t)
                return Shizuku.pingBinder()
            } finally {
                runCatching {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun attemptLocked(context: Context): Boolean {
        val resolver = context.contentResolver
        Settings.Global.putInt(resolver, Settings.Global.ADB_ENABLED, 1)
        Settings.Global.putLong(resolver, "adb_allowed_connection_time", 0L)

        // The TLS port may still be advertised from a running listener.
        if (discoverAndStart(context, 8_000L)) return true

        // After a reboot Android can report Wireless debugging as enabled
        // while adbd never allocated a TLS listener. Toggling the setting
        // off/on makes the system allocate a fresh port that mDNS announces.
        val enabled = Settings.Global.getInt(resolver, "adb_wifi_enabled", 0) == 1
        Log.i(TAG, "Restarting wireless debugging (was enabled=$enabled)")
        if (enabled) {
            Settings.Global.putInt(resolver, "adb_wifi_enabled", 0)
            delay(2_000L)
        }
        Settings.Global.putInt(resolver, "adb_wifi_enabled", 1)
        Settings.Global.putInt(resolver, Settings.Global.ADB_ENABLED, 1)
        delay(3_000L)
        if (discoverAndStart(context, 25_000L)) return true
        return Shizuku.pingBinder()
    }

    private suspend fun discoverAndStart(context: Context, timeoutMs: Long): Boolean {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return false
        val ports = Channel<Pair<String, Int>>(Channel.UNLIMITED)
        val resolving = Collections.synchronizedSet(mutableSetOf<String>())
        val seen = Collections.synchronizedSet(mutableSetOf<Int>())

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.d(TAG, "mDNS resolve failed for ${serviceInfo.serviceName}: $errorCode")
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val port = serviceInfo.port
                val host = serviceInfo.host?.hostAddress ?: "127.0.0.1"
                if (port > 0 && seen.add(port)) {
                    ports.trySend(host to port)
                }
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "mDNS discovery started: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS discovery start failed: $errorCode")
                ports.close()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "mDNS discovery stopped: $serviceType")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.d(TAG, "mDNS discovery stop failed: $errorCode")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val key = "${serviceInfo.serviceName}|${serviceInfo.serviceType}"
                if (!resolving.add(key)) return
                runCatching {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(serviceInfo, resolveListener)
                }.onFailure {
                    resolving.remove(key)
                    Log.d(TAG, "mDNS resolve request failed", it)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                // Rediscovered services are resolved again on the next event.
            }
        }

        val started = runCatching {
            @Suppress("DEPRECATION")
            nsd.discoverServices(AdbMdns.TLS_CONNECT, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.isSuccess
        if (!started) return false

        try {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0) break
                val next = withTimeoutOrNull(remaining) { ports.receive() } ?: break
                val (host, port) = next
                if (startShizuku(host, port)) return true
                if (Shizuku.pingBinder()) return true
            }
        } finally {
            runCatching {
                @Suppress("DEPRECATION")
                nsd.stopServiceDiscovery(discoveryListener)
            }
            ports.close()
        }
        return Shizuku.pingBinder()
    }

    private fun startShizuku(resolvedHost: String, port: Int): Boolean {
        val key = try {
            AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to load ADB key", t)
            return false
        }
        val hosts = if (resolvedHost.isBlank() || resolvedHost == "127.0.0.1") {
            listOf("127.0.0.1")
        } else {
            listOf("127.0.0.1", resolvedHost)
        }
        for (host in hosts) {
            val client = AdbClient(host, port, key)
            try {
                Log.i(TAG, "Connecting to local ADB mDNS port $port ($host)")
                client.connect()
                client.shellCommand(Starter.internalCommand, null)
            } catch (t: Throwable) {
                Log.w(TAG, "Local ADB connect failed on $host:$port: ${t.javaClass.simpleName}")
                continue
            } finally {
                runCatching { client.close() }
            }
            val deadline = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                if (Shizuku.pingBinder()) return true
                Thread.sleep(250L)
            }
            Log.w(TAG, "Starter ran on port $port but the Shizuku binder did not arrive")
        }
        return false
    }
}

class AutoResumeJobService : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        if (!AutoResume.isEnabled(this)) return false
        scope.launch {
            try {
                if (!Shizuku.pingBinder()
                    && AutoResume.canRun(this@AutoResumeJobService)
                    && AutoResume.hasWifi(this@AutoResumeJobService)
                ) {
                    if (AutoResumeEngine.attempt(this@AutoResumeJobService)) {
                        ShizukuSettings.setLastLaunchMode(LaunchMethod.ADB)
                    }
                }
            } catch (t: Throwable) {
                Log.w(AutoResume.TAG, "Auto-resume watchdog failed", t)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        scope.coroutineContext.cancelChildren()
        return AutoResume.isEnabled(this)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
