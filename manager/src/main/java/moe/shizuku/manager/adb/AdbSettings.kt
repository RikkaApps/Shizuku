package moe.shizuku.manager.adb

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

object AdbSettings {

    private const val TAG = "AdbSettings"

    /**
     * Wireless debugging only. USB debugging is intentionally not touched: on Android 11+ the
     * wireless ADB service is controlled by adb_wifi_enabled on its own, and enabling USB
     * debugging as a side effect is surprising (and a privacy concern).
     */
    fun enableWirelessDebugging(context: Context) {
        put(context, "adb_wifi_enabled", "1")
        put(context, "adb_allowed_connection_time", "0")
    }

    /** Used as a retry when wireless discovery does not find a service. */
    fun restartWirelessDebugging(context: Context) {
        val appContext = context.applicationContext
        put(appContext, "adb_wifi_enabled", "0")
        // Re-enable even if the caller (the dialog) is dismissed in the meantime.
        Handler(Looper.getMainLooper()).postDelayed({
            put(appContext, "adb_wifi_enabled", "1")
        }, 500)
    }

    /**
     * Fallback for ROMs that still require adb_enabled for the TLS server to start. Only called
     * after wireless discovery has failed, not as part of the normal flow.
     */
    fun enableUsbDebugging(context: Context) {
        put(context, Settings.Global.ADB_ENABLED, "1")
    }

    /** Used by boot start, where there is no UI to retry interactively. */
    fun enableDebugging(context: Context) {
        enableWirelessDebugging(context)
        enableUsbDebugging(context)
    }

    private fun put(context: Context, name: String, value: String) {
        if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return
        }

        // On some OEM ROMs (HyperOS, OneUI, ...) these writes can throw even when the permission
        // is reported as granted. Crashing here used to make the wireless start flow unusable.
        try {
            Settings.Global.putString(context.contentResolver, name, value)
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot change $name; enable debugging in Developer options", e)
        }
    }
}
