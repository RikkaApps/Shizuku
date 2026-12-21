package moe.shizuku.manager.starter

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import rikka.shizuku.Shizuku
import javax.net.ssl.SSLException
import kotlin.coroutines.resume

/**
 * Starts the server through the device's own wireless debugging, without root and without a
 * computer. Used by the start on boot and by the watchdog.
 *
 * One [attempt]:
 *  1. waits for a Wi-Fi network, which wireless debugging needs;
 *  2. turns wireless debugging on (the server granted this app WRITE_SECURE_SETTINGS when it
 *     was first started, and from Android 13 that is enough to write this setting);
 *  3. waits for the local adbd to announce its port over mDNS. [AdbMdns] takes an announcement
 *     only from an address of this device, and only for a port something listens on locally;
 *  4. connects to that port on 127.0.0.1 with the key paired earlier and runs the starter;
 *  5. waits for the server's binder.
 *
 * It changes nothing else: USB debugging and the ADB authorization timeout are the user's
 * settings and stay as they are.
 */
object WirelessAdbStarter {

    private const val TAG = "WirelessAdbStarter"
    private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
    private const val LOCALHOST = "127.0.0.1"

    private const val DISCOVERY_TIMEOUT_MS = 20_000L
    private const val BINDER_TIMEOUT_MS = 15_000L
    internal const val MAX_PORTS = 6

    /**
     * How long the starter may run over one port. It starts the server and exits in a few
     * seconds; adb's own two minutes let a port announced by another app, which answers a byte
     * now and then, hold each start, and the boot start's whole time, before adbd was tried.
     */
    internal const val STARTER_TIMEOUT_MS = 30_000L

    sealed class Result {
        object Started : Result()

        /** [final]: trying again cannot help until the user does something. */
        data class Failed(val message: String, val final: Boolean = false) : Result()
    }

    /**
     * Whether a wireless start can be made here at all: Android 13 or later (the first that
     * lets WRITE_SECURE_SETTINGS turn wireless debugging on), the permission, and a key that
     * was paired before.
     */
    fun isSupported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && context.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
                && ShizukuSettings.getPreferences()?.contains("adbkey") == true

    /**
     * One start, given up on once [deadline] (elapsed realtime) has passed.
     *
     * [turnOn]: whether wireless debugging may be turned on for it. Only for a start the user
     * asked for (start on boot). Otherwise it is used only when it is on already: debugging the
     * user turned off stays off. Apps cannot read whether it is on (Android 17 answers 0 for
     * every debugging setting), so it is on when the local adbd announces its port.
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    suspend fun attempt(context: Context, deadline: Long, turnOn: Boolean = true): Result {
        if (Shizuku.pingBinder()) return Result.Started

        if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return Result.Failed(context.getString(R.string.notification_boot_start_failed_permission), final = true)
        }

        if (!waitForWifi(context, deadline - SystemClock.elapsedRealtime())) {
            return Result.Failed(context.getString(R.string.notification_boot_start_failed_wifi))
        }

        if (turnOn) {
            try {
                Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, 1)
            } catch (e: SecurityException) {
                return Result.Failed(context.getString(R.string.notification_boot_start_failed_permission), final = true)
            }
        }

        // Any app can announce a service of this device over mDNS: a port that does not take the
        // start is set aside, and the next one announced is tried.
        // Built once for all the ports: it is decrypted with the keystore, and its certificate made.
        val key = try {
            AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
        } catch (e: Exception) {
            return Result.Failed(e.message ?: e.javaClass.simpleName)
        }
        val tried = mutableSetOf<Int>()
        var lastError: Exception? = null
        // Not final on the first port: whatever announced it may have refused the key on
        // purpose, to keep the start from reaching adbd on the next one.
        var keyRejections = 0
        // Of a port that took the start and brought no server, while no other port is known.
        var unanswered: String? = null
        while (tried.size < MAX_PORTS) {
            val port = discoverPort(
                context, minOf(DISCOVERY_TIMEOUT_MS, deadline - SystemClock.elapsedRealtime()), tried
            ) ?: break
            tried += port
            // Two ports, and the first was given the start: it is likely not adbd's.
            unanswered?.let { StartToken.discard(context, it) }
            unanswered = null
            lastError = try {
                runStarter(context, key, port, deadline) { unanswered = it }
                // A port that took the command is not proof of a start: one that is not adbd can
                // answer like it and do nothing. The start counts once the server's binder came.
                if (awaitBinder(minOf(BINDER_TIMEOUT_MS, deadline - SystemClock.elapsedRealtime()))) {
                    null
                } else {
                    NoBinderException(port)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isKeyRejected()) {
                    Log.w(TAG, "Port $port refused the key", e)
                    keyRejections++
                } else {
                    Log.w(TAG, "Start over port $port failed", e)
                }
                e
            }
            if (lastError == null) break
            Log.w(TAG, "No start over port $port: ${lastError.message}")
        }
        if (tried.isEmpty()) {
            return Result.Failed(
                if (turnOn) context.getString(R.string.notification_boot_start_failed_no_port)
                else "wireless debugging is off"
            )
        }
        if (lastError != null && keyRejections > 0) {
            // adbd does not know this key: pairing again is the only fix, and retrying would
            // only repeat the refusal. Final only when a single port was announced: with more,
            // some were not adbd's, and the refusal may be theirs.
            return Result.Failed(
                context.getString(R.string.notification_boot_start_failed_key),
                final = tried.size == 1
            )
        }
        return when (lastError) {
            null -> Result.Started
            is NoBinderException -> Result.Failed(context.getString(R.string.notification_boot_start_failed_no_binder))
            else -> Result.Failed(lastError.message ?: lastError.javaClass.simpleName)
        }
    }

    private class NoBinderException(port: Int) : Exception("the server did not come after a start over port $port")

    /**
     * Connects to [port] and runs the starter.
     *
     * The socket calls block and do not notice a cancelled coroutine, so the socket is closed
     * under them at [deadline] or on cancellation, whichever comes first: a start must not outlast
     * the time it was given (the watchdog's broadcast has a hard limit).
     */
    private suspend fun runStarter(context: Context, key: AdbKey, port: Int, deadline: Long, onToken: (String) -> Unit) = coroutineScope {
        // A port found over mDNS is wireless debugging's, which is TLS only.
        val client = AdbClient(LOCALHOST, port, key, requireTls = true)
        val guard = launch {
            try {
                delay(deadline - SystemClock.elapsedRealtime())
            } finally {
                client.abort()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                client.connect()
                // A new token for each port: one that is not adbd's gets one that no start uses.
                val start = StartToken.adbStart(context)
                onToken(start.token)
                client.shellCommand(start.command, timeoutMs = STARTER_TIMEOUT_MS, stdin = start.stdin, listener = null)
            }
        } finally {
            guard.cancel()
            client.close()
        }
    }

    /**
     * Whether adbd turned the key away. Only its own alert for an unknown certificate says so:
     * other TLS failures (adbd restarting, a reset connection) are worth another try.
     */
    internal fun Throwable.isKeyRejected(): Boolean =
        generateSequence(this) { it.cause }.take(8).any {
            it is SSLException && it.message?.contains("CERTIFICATE_UNKNOWN", ignoreCase = true) == true
        }

    /** Waits for a Wi-Fi network (a VPN over Wi-Fi counts), up to [timeoutMs]. */
    private suspend fun waitForWifi(context: Context, timeoutMs: Long): Boolean {
        if (timeoutMs <= 0) return false
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        val available = CompletableDeferred<Unit>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                available.complete(Unit)
            }
        }
        cm.registerNetworkCallback(request, callback)
        return try {
            withTimeoutOrNull(timeoutMs) { available.await() } != null
        } finally {
            runCatching { cm.unregisterNetworkCallback(callback) }
        }
    }

    /** The port the local adbd announces for TLS connections, or null after [timeoutMs]. */
    @RequiresApi(Build.VERSION_CODES.R)
    internal suspend fun discoverPort(context: Context, timeoutMs: Long, exclude: Set<Int>): Int? {
        if (timeoutMs <= 0) return null
        return withContext(Dispatchers.Main) {
            var mdns: AdbMdns? = null
            try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<Int> { cont ->
                        mdns = AdbMdns(context, AdbMdns.TLS_CONNECT, Observer { port ->
                            if (port > 0 && port !in exclude && cont.isActive) cont.resume(port)
                        }).also { it.start() }
                    }
                }
            } finally {
                runCatching { mdns?.stop() }
            }
        }
    }

    /** Whether this process holds, or is handed within [timeoutMs], a live server binder. */
    suspend fun awaitBinder(timeoutMs: Long): Boolean {
        if (Shizuku.pingBinder()) return true
        if (timeoutMs <= 0) return false
        return withContext(Dispatchers.Main) {
            var listener: Shizuku.OnBinderReceivedListener? = null
            try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<Boolean> { cont ->
                        listener = Shizuku.OnBinderReceivedListener {
                            if (cont.isActive) cont.resume(true)
                        }.also { Shizuku.addBinderReceivedListenerSticky(it) }
                    }
                } ?: false
            } finally {
                listener?.let { Shizuku.removeBinderReceivedListener(it) }
            }
        }
    }
}
