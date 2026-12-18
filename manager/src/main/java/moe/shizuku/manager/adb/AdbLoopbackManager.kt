package moe.shizuku.manager.adb

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.ShizukuSettings.LoopbackPowerMode
import moe.shizuku.manager.starter.Starter
import rikka.shizuku.Shizuku
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.random.Random

private const val TAG = "AdbLoopbackManager"

enum class LoopbackState {
    IDLE,
    CONNECTING,
    WAITING_AUTH,
    CONNECTED,
    DEEP_SLEEP,
    RECONNECTING,
    PORT_CLOSED,
    AUTH_DENIED,
    AUTH_TIMEOUT,
    STOPPED
}

data class LoopbackSnapshot(
    val state: LoopbackState = LoopbackState.IDLE,
    val port: Int = ShizukuSettings.DEFAULT_LOOPBACK_PORT,
    val fingerprint: String? = null,
    val retryAttempt: Int = 0,
    val isUsingFallbackTls: Boolean = false,
    val lastError: String? = null
)

object AdbLoopbackManager {

    private const val LOOPBACK_HOST = "127.0.0.1"
    private const val MAX_PORT_CLOSED_RETRIES = 5
    private const val MDNS_WAIT_MS = 15_000L
    private const val MDNS_MAX_ATTEMPTS = 3
    private const val WIFI_WAIT_TIMEOUT_MS = 60_000L
    private val BACKOFF_DELAYS_MS = longArrayOf(2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 60_000L)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectionMutex = Mutex()
    private val observersRegistered = AtomicBoolean(false)

    private val _snapshot = MutableStateFlow(LoopbackSnapshot())
    val snapshot: StateFlow<LoopbackSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var activeClient: AdbClient? = null
    @Volatile
    private var reconnectJob: Job? = null
    @Volatile
    private var activeMdns: AdbMdns? = null
    @Volatile
    private var appContext: Context? = null

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        updateSnapshot {
            it.copy(
                port = ShizukuSettings.getLoopbackPort(),
                state = if (ShizukuSettings.isLoopbackUserStopped()) LoopbackState.STOPPED else it.state
            )
        }
        ensureSystemObservers(ctx)
        loadFingerprintAsync()
    }

    private fun loadFingerprintAsync() {
        scope.launch {
            try {
                val key = getOrCreateKey()
                updateSnapshot { it.copy(fingerprint = key.fingerprint) }
            } catch (e: Throwable) {
                Log.w(TAG, "Unable to preload ADB key fingerprint: ${e.message}")
            }
        }
    }

    private fun getOrCreateKey(): AdbKey {
        val keystore = PreferenceAdbKeyStore(ShizukuSettings.getPreferences())
        return AdbKey(keystore, "shizuku")
    }

    private fun updateSnapshot(transform: (LoopbackSnapshot) -> LoopbackSnapshot) {
        _snapshot.value = transform(_snapshot.value)
    }

    private fun ensureSystemObservers(context: Context) {
        if (!observersRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> onScreenOff(ctx)
                    Intent.ACTION_USER_PRESENT -> onUserWake(ctx, isUnlock = true)
                    Intent.ACTION_SCREEN_ON -> onUserWake(ctx, isUnlock = false)
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun onScreenOff(context: Context) {
        if (!ShizukuSettings.isLoopbackDeepSleepOnLock()) return
        if (!ShizukuSettings.isLoopbackEnabled()) return
        val state = _snapshot.value.state
        if (state == LoopbackState.STOPPED || state == LoopbackState.AUTH_DENIED || state == LoopbackState.AUTH_TIMEOUT) {
            return
        }
        Log.d(TAG, "Screen locked/off -> entering deep sleep")
        enterDeepSleep(context)
    }

    private fun onUserWake(context: Context, isUnlock: Boolean) {
        if (!ShizukuSettings.isLoopbackEnabled() || ShizukuSettings.isLoopbackUserStopped()) return
        val currentState = _snapshot.value.state
        if (currentState == LoopbackState.AUTH_DENIED || currentState == LoopbackState.AUTH_TIMEOUT) {
            // Hard circuit-breaker: do not spam auth dialog on unlock.
            return
        }
        val powerMode = ShizukuSettings.getLoopbackPowerMode()
        val shouldWake = when (powerMode) {
            LoopbackPowerMode.KEEP_ALIVE -> true
            LoopbackPowerMode.BALANCED -> isUnlock || currentState == LoopbackState.DEEP_SLEEP
            else -> isUnlock && !Shizuku.pingBinder()
        }
        if (!shouldWake) return

        val needsConnection = !Shizuku.pingBinder() ||
            (powerMode != LoopbackPowerMode.ULTRA_SAVE && activeClient?.isConnected != true)

        if (needsConnection) {
            Log.d(TAG, "Screen wake (unlock=$isUnlock) -> resuming loopback")
            connectAndStartAsync(context, allowTlsFallback = true, isManual = false)
        } else if (currentState == LoopbackState.DEEP_SLEEP) {
            updateSnapshot { it.copy(state = if (Shizuku.pingBinder()) LoopbackState.CONNECTED else LoopbackState.IDLE) }
        }
    }

    fun enterDeepSleep(context: Context) {
        reconnectJob?.cancel()
        reconnectJob = null
        stopMdns()
        closeActiveClientSilently()
        updateSnapshot {
            it.copy(
                state = LoopbackState.DEEP_SLEEP,
                retryAttempt = 0,
                lastError = null
            )
        }
        AdbLoopbackService.updateNotificationIfRunning(context)
    }

    fun disconnectByUser(context: Context) {
        ShizukuSettings.setLoopbackUserStopped(true)
        reconnectJob?.cancel()
        reconnectJob = null
        stopMdns()
        closeActiveClientSilently()
        updateSnapshot {
            it.copy(
                state = LoopbackState.STOPPED,
                retryAttempt = 0,
                isUsingFallbackTls = false,
                lastError = null
            )
        }
        AdbLoopbackService.stop(context)
    }

    fun connectAndStartAsync(
        context: Context,
        allowTlsFallback: Boolean = true,
        isManual: Boolean = true
    ) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureSystemObservers(ctx)

        if (isManual) {
            ShizukuSettings.setLoopbackEnabled(true)
            ShizukuSettings.setLoopbackUserStopped(false)
            reconnectJob?.cancel()
            reconnectJob = null
        }

        val powerMode = ShizukuSettings.getLoopbackPowerMode()
        if (powerMode != LoopbackPowerMode.ULTRA_SAVE && !ShizukuSettings.isLoopbackUserStopped()) {
            AdbLoopbackService.startIfAllowed(ctx)
        } else if (isManual && powerMode == LoopbackPowerMode.ULTRA_SAVE) {
            AdbLoopbackService.stop(ctx)
        }

        scope.launch {
            connectAndStartInternal(ctx, allowTlsFallback = allowTlsFallback, isManual = isManual)
        }
    }

    suspend fun handleBootCompleted(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        ensureSystemObservers(ctx)

        if (!ShizukuSettings.isLoopbackEnabled() || !ShizukuSettings.isLoopbackAutoBoot()) {
            return
        }
        if (ShizukuSettings.isLoopbackUserStopped() || Shizuku.pingBinder()) {
            return
        }

        Log.i(TAG, "Boot completed -> starting dual-channel loopback auto-connect")
        connectAndStartInternal(ctx, allowTlsFallback = true, isManual = false)

        val powerMode = ShizukuSettings.getLoopbackPowerMode()
        if (powerMode != LoopbackPowerMode.ULTRA_SAVE && !ShizukuSettings.isLoopbackUserStopped()) {
            AdbLoopbackService.startIfAllowed(ctx)
        }
    }

    private suspend fun connectAndStartInternal(
        context: Context,
        allowTlsFallback: Boolean,
        isManual: Boolean
    ) {
        if (!connectionMutex.tryLock()) {
            Log.d(TAG, "Connection already in flight, skipping duplicate trigger")
            return
        }
        try {
            val port = ShizukuSettings.getLoopbackPort()
            val powerMode = ShizukuSettings.getLoopbackPowerMode()

            if (!isManual && Shizuku.pingBinder() && powerMode == LoopbackPowerMode.ULTRA_SAVE) {
                updateSnapshot { it.copy(state = LoopbackState.CONNECTED, port = port, retryAttempt = 0, lastError = null) }
                return
            }

            if (!isManual && activeClient?.isConnected == true) {
                updateSnapshot { it.copy(state = LoopbackState.CONNECTED, port = port, retryAttempt = 0, lastError = null) }
                return
            }

            if (!isManual && isScreenOff(context) && ShizukuSettings.isLoopbackDeepSleepOnLock()) {
                updateSnapshot { it.copy(state = LoopbackState.DEEP_SLEEP, port = port) }
                return
            }

            updateSnapshot {
                it.copy(
                    state = if (it.retryAttempt > 0) LoopbackState.RECONNECTING else LoopbackState.CONNECTING,
                    port = port,
                    isUsingFallbackTls = false,
                    lastError = null
                )
            }
            AdbLoopbackService.updateNotificationIfRunning(context)

            val key = getOrCreateKey()
            updateSnapshot { it.copy(fingerprint = key.fingerprint) }

            // Channel A: direct plain TCP loopback (e.g. 127.0.0.1:5555)
            val channelAClient = try {
                connectDirect(port, key)
            } catch (e: AdbAuthDeniedException) {
                handleAuthFailure(context, LoopbackState.AUTH_DENIED, e.message)
                return
            } catch (e: AdbAuthTimeoutException) {
                handleAuthFailure(context, LoopbackState.AUTH_TIMEOUT, e.message)
                return
            } catch (e: AdbPortClosedException) {
                Log.w(TAG, "Channel A ($LOOPBACK_HOST:$port) closed: ${e.message}")
                null
            } catch (e: IOException) {
                Log.w(TAG, "Channel A failed: ${e.message}")
                null
            }

            if (channelAClient != null) {
                onConnected(context, channelAClient, port, key, usedFallbackTls = false)
                return
            }

            // Channel B: Android 11+ wireless debugging TLS fallback if WRITE_SECURE_SETTINGS is granted
            if (allowTlsFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && canUseSecureSettings(context)) {
                val tlsResult = tryWirelessTlsFallback(context, key)
                if (tlsResult != null) {
                    val (tlsClient, tlsPort) = tlsResult
                    onConnected(context, tlsClient, tlsPort, key, usedFallbackTls = true)
                    return
                }
            }

            // Both channels unavailable
            val nextAttempt = _snapshot.value.retryAttempt + 1
            updateSnapshot {
                it.copy(
                    state = LoopbackState.PORT_CLOSED,
                    retryAttempt = nextAttempt,
                    lastError = "127.0.0.1:$port unreachable"
                )
            }
            AdbLoopbackService.updateNotificationIfRunning(context)
            scheduleReconnectIfAllowed(context, isPortClosed = true)
        } catch (_: CancellationException) {
            // Cancelled cleanly
        } catch (e: Throwable) {
            Log.e(TAG, "Unexpected loopback error", e)
            updateSnapshot { it.copy(state = LoopbackState.IDLE, lastError = e.message) }
            AdbLoopbackService.updateNotificationIfRunning(context)
        } finally {
            connectionMutex.unlock()
        }
    }

    private fun connectDirect(port: Int, key: AdbKey): AdbClient {
        val client = AdbClient(LOOPBACK_HOST, port, key)
        client.connect(onWaitingAuth = {
            updateSnapshot { it.copy(state = LoopbackState.WAITING_AUTH, port = port, fingerprint = key.fingerprint) }
            appContext?.let { AdbLoopbackService.updateNotificationIfRunning(it) }
        })
        return client
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun tryWirelessTlsFallback(context: Context, key: AdbKey): Pair<AdbClient, Int>? {
        if (!isWifiConnected(context)) {
            Log.d(TAG, "Wi-Fi not connected yet; waiting up to ${WIFI_WAIT_TIMEOUT_MS / 1000}s for Wi-Fi")
            val wifiReady = awaitWifiConnected(context, WIFI_WAIT_TIMEOUT_MS)
            if (!wifiReady) {
                Log.d(TAG, "Wi-Fi wait timed out; skipping wireless TLS fallback to save battery")
                return null
            }
        }

        val cr = context.contentResolver
        try {
            Settings.Global.putInt(cr, Settings.Global.ADB_ENABLED, 1)
            Settings.Global.putInt(cr, "adb_wifi_enabled", 1)
            Settings.Global.putLong(cr, "adb_allowed_connection_time", 0L)
        } catch (e: SecurityException) {
            Log.w(TAG, "Unable to enable wireless debugging via secure settings: ${e.message}")
            return null
        }

        for (attempt in 1..MDNS_MAX_ATTEMPTS) {
            if (ShizukuSettings.isLoopbackUserStopped()) return null
            if (isScreenOff(context) && ShizukuSettings.isLoopbackDeepSleepOnLock()) return null

            val discoveredPort = discoverTlsPort(context, MDNS_WAIT_MS)
            if (discoveredPort != null && discoveredPort > 0) {
                try {
                    val client = connectDirect(discoveredPort, key)
                    return client to discoveredPort
                } catch (e: AdbAuthDeniedException) {
                    Log.w(TAG, "Wireless TLS port $discoveredPort rejected key (may need pairing once)")
                    handleAuthFailure(context, LoopbackState.AUTH_DENIED, e.message)
                    return null
                } catch (e: IOException) {
                    Log.w(TAG, "Wireless TLS connect attempt $attempt failed on port $discoveredPort: ${e.message}")
                }
            }
            if (attempt < MDNS_MAX_ATTEMPTS) {
                delay(2_000L * attempt)
            }
        }
        return null
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun discoverTlsPort(context: Context, timeoutMs: Long): Int? {
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val mdns = AdbMdns(context, AdbMdns.TLS_CONNECT) { port ->
                    if (port > 0 && cont.isActive) {
                        stopMdns()
                        cont.resume(port)
                    }
                }
                activeMdns = mdns
                mdns.start()
                cont.invokeOnCancellation { stopMdns() }
            }
        }
    }

    private fun stopMdns() {
        try {
            activeMdns?.stop()
        } catch (_: Throwable) {
        }
        activeMdns = null
    }

    private fun onConnected(
        context: Context,
        client: AdbClient,
        connectedPort: Int,
        key: AdbKey,
        usedFallbackTls: Boolean
    ) {
        ShizukuSettings.setLoopbackEverAuthorized(true)
        ShizukuSettings.setLoopbackUserStopped(false)
        ShizukuSettings.setLastLaunchMode(LaunchMethod.ADB)

        // Start Shizuku server if not running
        if (!Shizuku.pingBinder()) {
            try {
                client.shellCommand(Starter.internalCommand, null)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to run Starter.internalCommand: ${e.message}")
            }
        }

        // Prevent 7-day ADB authorization expiry & optionally self-grant WRITE_SECURE_SETTINGS for reboot auto-start
        try {
            client.shellCommand("settings put global adb_allowed_connection_time 0", null)
        } catch (_: Throwable) {
        }
        if (ShizukuSettings.isLoopbackAutoGrantWss() && !canUseSecureSettings(context)) {
            try {
                client.shellCommand("pm grant ${context.packageName} $WRITE_SECURE_SETTINGS", null)
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to auto-grant WRITE_SECURE_SETTINGS: ${e.message}")
            }
        }

        val powerMode = ShizukuSettings.getLoopbackPowerMode()
        if (powerMode == LoopbackPowerMode.ULTRA_SAVE) {
            // Zero ongoing CPU/memory footprint: release socket right after starting Shizuku
            client.close()
            activeClient = null
            updateSnapshot {
                it.copy(
                    state = LoopbackState.CONNECTED,
                    port = connectedPort,
                    fingerprint = key.fingerprint,
                    retryAttempt = 0,
                    isUsingFallbackTls = usedFallbackTls,
                    lastError = null
                )
            }
            AdbLoopbackService.stop(context)
            return
        }

        // Balanced / Keep-alive: single blocking reader loop (0% idle CPU, no polling timers, no WakeLock)
        closeActiveClientSilently()
        activeClient = client
        updateSnapshot {
            it.copy(
                state = LoopbackState.CONNECTED,
                port = connectedPort,
                fingerprint = key.fingerprint,
                retryAttempt = 0,
                isUsingFallbackTls = usedFallbackTls,
                lastError = null
            )
        }
        AdbLoopbackService.updateNotificationIfRunning(context)

        client.startReaderLoop { cause ->
            if (activeClient === client) {
                activeClient = null
            }
            if (ShizukuSettings.isLoopbackUserStopped()) {
                updateSnapshot { it.copy(state = LoopbackState.STOPPED) }
                AdbLoopbackService.updateNotificationIfRunning(context)
                return@startReaderLoop
            }
            if (isScreenOff(context) && ShizukuSettings.isLoopbackDeepSleepOnLock()) {
                Log.d(TAG, "Loopback disconnected while screen off -> staying in deep sleep")
                updateSnapshot { it.copy(state = LoopbackState.DEEP_SLEEP) }
                AdbLoopbackService.updateNotificationIfRunning(context)
                return@startReaderLoop
            }
            Log.w(TAG, "Loopback connection dropped: ${cause?.message}")
            updateSnapshot { it.copy(state = LoopbackState.RECONNECTING, lastError = cause?.message) }
            AdbLoopbackService.updateNotificationIfRunning(context)
            scheduleReconnectIfAllowed(context, isPortClosed = false)
        }
    }

    private fun handleAuthFailure(context: Context, state: LoopbackState, error: String?) {
        // Hard circuit-breaker: never auto-retry auth dialogs after user denial or timeout.
        reconnectJob?.cancel()
        reconnectJob = null
        closeActiveClientSilently()
        updateSnapshot {
            it.copy(
                state = state,
                retryAttempt = 0,
                lastError = error
            )
        }
        AdbLoopbackService.updateNotificationIfRunning(context)
    }

    private fun scheduleReconnectIfAllowed(context: Context, isPortClosed: Boolean) {
        if (!ShizukuSettings.isLoopbackEnabled() || ShizukuSettings.isLoopbackUserStopped()) return
        if (!ShizukuSettings.isLoopbackEverAuthorized()) return
        if (isScreenOff(context) && ShizukuSettings.isLoopbackDeepSleepOnLock()) {
            updateSnapshot { it.copy(state = LoopbackState.DEEP_SLEEP) }
            AdbLoopbackService.updateNotificationIfRunning(context)
            return
        }

        val attempt = _snapshot.value.retryAttempt
        if (isPortClosed && attempt >= MAX_PORT_CLOSED_RETRIES) {
            Log.w(TAG, "Max port-closed retries ($MAX_PORT_CLOSED_RETRIES) reached; parking until next wake/manual trigger")
            return
        }

        val baseDelay = BACKOFF_DELAYS_MS.getOrElse(attempt.coerceAtLeast(0)) { BACKOFF_DELAYS_MS.last() }
        val jitter = (baseDelay * 0.2 * (Random.nextDouble() * 2.0 - 1.0)).toLong()
        val delayMs = (baseDelay + jitter).coerceAtLeast(1_000L)

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            Log.d(TAG, "Scheduling reconnect attempt ${attempt + 1} in ${delayMs}ms")
            delay(delayMs)
            connectAndStartInternal(context, allowTlsFallback = true, isManual = false)
        }
    }

    private fun closeActiveClientSilently() {
        val c = activeClient
        activeClient = null
        if (c != null) {
            try {
                c.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun canUseSecureSettings(context: Context): Boolean {
        return context.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
    }

    private fun isScreenOff(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return !pm.isInteractive
    }

    private fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private suspend fun awaitWifiConnected(context: Context, timeoutMs: Long): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        if (isWifiConnected(context)) return true
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        try {
                            cm.unregisterNetworkCallback(this)
                        } catch (_: Throwable) {
                        }
                        if (cont.isActive) cont.resume(true)
                    }
                }
                try {
                    cm.registerNetworkCallback(request, callback)
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(false)
                    return@suspendCancellableCoroutine
                }
                cont.invokeOnCancellation {
                    try {
                        cm.unregisterNetworkCallback(callback)
                    } catch (_: Throwable) {
                    }
                }
            }
        } ?: false
    }
}
