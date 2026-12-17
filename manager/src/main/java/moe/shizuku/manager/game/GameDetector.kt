package moe.shizuku.manager.game

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build

/**
 * Foreground app detection through UsageStatsManager.
 *
 * Usage access is granted once with `appops set <pkg> GET_USAGE_STATS allow` through
 * Shizuku ([moe.shizuku.manager.core.ShizukuGate.grantUsageStatsAccess]). No
 * AccessibilityService is required, as specified.
 */
class GameDetector(private val context: Context) {

    fun hasUsageAccess(): Boolean =
        moe.shizuku.manager.core.ShizukuGate.hasUsageStatsAccess(context)

    fun grantUsageAccess(): moe.shizuku.manager.core.ShizukuShell.Result =
        moe.shizuku.manager.core.ShizukuGate.grantUsageStatsAccess(context)

    /** Package name currently in the foreground, or null when it cannot be read. */
    fun foregroundPackage(): String? {
        if (!hasUsageAccess()) {
            return null
        }
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null

        val end = System.currentTimeMillis()
        val events = try {
            manager.queryEvents(end - WINDOW_MS, end)
        } catch (t: Throwable) {
            return null
        } ?: return null

        val event = UsageEvents.Event()
        var lastPackage: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val type = event.eventType
            val isForeground = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                type == UsageEvents.Event.ACTIVITY_RESUMED
            } else {
                @Suppress("DEPRECATION")
                type == UsageEvents.Event.MOVE_TO_FOREGROUND
            }
            if (isForeground) {
                lastPackage = event.packageName
            }
        }
        return lastPackage
    }

    private companion object {
        const val WINDOW_MS = 60_000L
    }
}
