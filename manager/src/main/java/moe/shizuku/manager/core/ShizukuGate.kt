package moe.shizuku.manager.core

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import moe.shizuku.manager.R
import rikka.shizuku.Shizuku

/**
 * Every privileged operation of the new features goes through this gate.
 *
 * States are explicit so the UI can never silently fail:
 * `NotInstalled -> NotRunning -> NoPermission -> Ready` (plus [GateState.Failed]).
 */
sealed class GateState {

    object NotInstalled : GateState()
    object NotRunning : GateState()
    object NoPermission : GateState()
    object Ready : GateState()
    data class Failed(val message: String) : GateState()

    val isReady: Boolean
        get() = this is Ready

    fun describe(context: Context): String = when (this) {
        NotInstalled -> context.getString(R.string.gate_state_not_installed)
        NotRunning -> context.getString(R.string.gate_state_not_running)
        NoPermission -> context.getString(R.string.gate_state_no_permission)
        Ready -> context.getString(R.string.gate_state_ready)
        is Failed -> context.getString(R.string.gate_state_failed, message)
    }
}

enum class GateAction {
    GRANT_PERMISSION,
    START_SERVICE
}

object ShizukuGate {

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun state(context: Context): GateState {
        if (!isInstalled(context)) {
            return GateState.NotInstalled
        }
        if (!ShizukuShell.isAvailable()) {
            return GateState.NotRunning
        }
        return try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                GateState.Ready
            } else {
                GateState.NoPermission
            }
        } catch (t: Throwable) {
            GateState.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    fun requestPermission(requestCode: Int, listener: Shizuku.OnRequestPermissionResultListener) {
        Shizuku.addRequestPermissionResultListener(listener)
        requestPermission(requestCode)
    }

    /** Requests the permission; returns false when the binder is gone. */
    fun requestPermission(requestCode: Int): Boolean = try {
        Shizuku.requestPermission(requestCode)
        true
    } catch (t: Throwable) {
        false
    }

    fun addPermissionListener(listener: Shizuku.OnRequestPermissionResultListener) {
        Shizuku.addRequestPermissionResultListener(listener)
    }

    fun removePermissionListener(listener: Shizuku.OnRequestPermissionResultListener) {
        try {
            Shizuku.removeRequestPermissionResultListener(listener)
        } catch (ignored: Throwable) {
        }
    }

    fun isRoot(): Boolean = try {
        Shizuku.getUid() == Process.ROOT_UID
    } catch (t: Throwable) {
        false
    }

    fun hasWriteSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /**
     * `pm grant` works for WRITE_SECURE_SETTINGS because the permission is declared
     * with the `development` protection flag. Verified afterwards, never assumed.
     */
    fun grantWriteSecureSettings(context: Context): ShizukuShell.Result {
        val result = ShizukuShell.execute(
            "pm grant ${context.packageName} android.permission.WRITE_SECURE_SETTINGS"
        )
        if (result.isSuccess && !hasWriteSecureSettings(context)) {
            return result.copy(stderr = result.stderr.ifEmpty { "Permission still not granted after pm grant" })
        }
        return result
    }

    fun hasUsageStatsAccess(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    AppOpsManager.OPSTR_GET_USAGE_STATS,
                    Process.myUid(),
                    context.packageName
                )
            }
        } catch (t: Throwable) {
            AppOpsManager.MODE_ERRORED
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun grantUsageStatsAccess(context: Context): ShizukuShell.Result =
        ShizukuShell.execute("appops set ${context.packageName} GET_USAGE_STATS allow")
}
