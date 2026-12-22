package moe.shizuku.manager.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket

@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    context: Context, private val serviceType: String,
    private val observer: Observer<Int>
) {

    /** Discovery has started and not stopped yet. */
    private var registered = false
    /** Discovery was asked for and has not stopped yet, whether or not it has started. */
    private var discovering = false
    @Volatile
    private var running = false
    private var serviceName: String? = null
    private val listener = DiscoveryListener(this)
    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    /** Services waiting for a resolve, before Android 14, which resolves one at a time. */
    private val pendingResolves = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var resolveRetries = 0
    /** Failed starts of the discovery, one after the other. */
    private var startRetries = 0

    fun start() {
        synchronized(this) {
            if (running) return
            running = true
            if (!discovering) {
                discovering = true
                nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }
    }

    fun stop() {
        synchronized(this) {
            if (!running) return
            running = false
            pendingResolves.clear()
            // Not started yet: it is stopped as soon as it starts, or it would run on for good.
            if (registered) {
                runCatching { nsdManager.stopServiceDiscovery(listener) }
            }
        }
    }

    private fun onDiscoveryStart() {
        synchronized(this) {
            registered = true
            startRetries = 0
            if (!running) {
                runCatching { nsdManager.stopServiceDiscovery(listener) }
            }
        }
    }

    private fun onDiscoveryStop() {
        synchronized(this) {
            registered = false
            discovering = false
            // Started again while it was stopping.
            if (running) {
                discovering = true
                nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }
    }

    private fun onStartDiscoveryFailed() {
        synchronized(this) {
            discovering = false
            if (!running) return
            if (startRetries >= MAX_START_RETRIES) {
                // Given up on, and not running anymore: start() works again.
                Log.w(TAG, "Discovery of $serviceType can't be started")
                running = false
                startRetries = 0
                return
            }
            startRetries++
        }
        handler.postDelayed({
            synchronized(this) {
                if (running && !discovering) {
                    discovering = true
                    nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                }
            }
        }, START_RETRY_MS)
    }

    private fun onServiceFound(info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            nsdManager.resolveService(info, ResolveListener(this))
            return
        }
        // One resolve at a time: a second one fails at once, and with other devices announcing
        // ADB on the network, the one that failed could be this device's.
        synchronized(this) {
            if (!running) return
            pendingResolves.addLast(info)
            if (resolving) return
            resolving = true
        }
        resolveNext()
    }

    private fun resolveNext() {
        val next = synchronized(this) {
            val info = if (running) pendingResolves.removeFirstOrNull() else null
            if (info == null) resolving = false
            info
        } ?: return
        try {
            nsdManager.resolveService(next, ResolveListener(this))
        } catch (e: Exception) {
            Log.w(TAG, "Could not resolve ${next.serviceName}", e)
            resolveNext()
        }
    }

    private fun onResolveDone(info: NsdServiceInfo, errorCode: Int?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && resolveRetries < MAX_RESOLVE_RETRIES) {
            // Another resolve of this process was still going on: this one is tried again.
            resolveRetries++
            synchronized(this) { pendingResolves.addFirst(info) }
            handler.postDelayed({ resolveNext() }, RESOLVE_RETRY_MS)
            return
        }
        resolveRetries = 0
        resolveNext()
    }

    private fun onServiceLost(info: NsdServiceInfo) {
        if (info.serviceName == serviceName) observer.onChanged(-1)
    }

    private fun onServiceResolved(resolvedService: NsdServiceInfo) {
        try {
            // Every address it was announced with, compared as bytes: on Android 14 and later
            // there can be several, and the first may be an IPv6 link-local one whose text
            // carries an interface suffix the device's own addresses spell otherwise.
            val announced = resolvedAddresses(resolvedService)
            if (announced.isEmpty()) return
            if (running && NetworkInterface.getNetworkInterfaces()
                    ?.asSequence()
                    .orEmpty()
                    .any { networkInterface ->
                        networkInterface.inetAddresses
                            .asSequence()
                            .any { local -> announced.any { it.address.contentEquals(local.address) } }
                    }
                && isPortAvailable(resolvedService.port)
            ) {
                val previous = serviceName
                if (previous != null && previous != resolvedService.serviceName) {
                    // Only one adbd announces this device; another name is another announcer.
                    Log.w(TAG, "$serviceType announced again by ${resolvedService.serviceName} after $previous")
                }
                serviceName = resolvedService.serviceName
                observer.onChanged(resolvedService.port)
            }
        } catch (e: Exception) {
            // This runs on NsdManager's own thread, where nothing else would catch it: listing the
            // interfaces throws while one of them is going away.
            Log.w(TAG, "Could not use the resolved service: ${resolvedService.serviceName}", e)
        }
    }

    @Suppress("DEPRECATION")
    private fun resolvedAddresses(info: NsdServiceInfo): List<InetAddress> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses.ifEmpty { listOfNotNull(info.host) }
        } else {
            listOfNotNull(info.host)
        }

    private fun isPortAvailable(port: Int) = try {
        ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", port), 1)
            false
        }
    } catch (e: IOException) {
        true
    }

    internal class DiscoveryListener(private val adbMdns: AdbMdns) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.v(TAG, "onDiscoveryStarted: $serviceType")

            adbMdns.onDiscoveryStart()
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStartDiscoveryFailed: $serviceType, $errorCode")

            adbMdns.onStartDiscoveryFailed()
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.v(TAG, "onDiscoveryStopped: $serviceType")

            adbMdns.onDiscoveryStop()
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStopDiscoveryFailed: $serviceType, $errorCode")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceFound: ${serviceInfo.serviceName}")

            adbMdns.onServiceFound(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceLost: ${serviceInfo.serviceName}")

            adbMdns.onServiceLost(serviceInfo)
        }
    }

    internal class ResolveListener(private val adbMdns: AdbMdns) : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, i: Int) {
            Log.v(TAG, "onResolveFailed: ${nsdServiceInfo.serviceName}, $i")

            adbMdns.onResolveDone(nsdServiceInfo, i)
        }

        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) {
            try {
                adbMdns.onServiceResolved(nsdServiceInfo)
            } finally {
                adbMdns.onResolveDone(nsdServiceInfo, null)
            }
        }

    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        const val TAG = "AdbMdns"
        private const val MAX_START_RETRIES = 5
        private const val START_RETRY_MS = 2_000L
        private const val MAX_RESOLVE_RETRIES = 5
        private const val RESOLVE_RETRY_MS = 500L
    }
}
