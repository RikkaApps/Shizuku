package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.topjohnwu.superuser.Shell
import moe.shizuku.manager.starter.StartToken
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.starter.WirelessAdbStarter
import moe.shizuku.manager.starter.WirelessBootStartService
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

class BootCompleteReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (Intent.ACTION_LOCKED_BOOT_COMPLETED != intent.action
            && Intent.ACTION_BOOT_COMPLETED != intent.action) {
            return
        }

        if (UserHandleCompat.myUserId() > 0 || Shizuku.pingBinder()) return

        if (ShizukuSettings.getLastLaunchMode() == LaunchMethod.ROOT) {
            // Off the main thread: su can take seconds to start and to grant.
            if (!rootStartTaken.compareAndSet(false, true)) return
            val pending = goAsync()
            Thread({
                try {
                    if (!rootStart(context)) rootStartTaken.set(false)
                } catch (e: Throwable) {
                    Log.w(AppConstants.TAG, "Root start on boot failed", e)
                    rootStartTaken.set(false)
                } finally {
                    pending.finish()
                }
            }, "boot-root-start").start()
        } else if (ShizukuSettings.getLastLaunchMode() == LaunchMethod.ADB
            // Not before the first unlock: that would turn wireless debugging on, and open a
            // shell to the network, on a device nobody has unlocked yet. BOOT_COMPLETED follows.
            && Intent.ACTION_BOOT_COMPLETED == intent.action
            && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU // https://r.android.com/2128832
            && WirelessAdbStarter.isSupported(context)) {
            // Seconds of work at best and minutes at worst (Wi-Fi, mDNS, the start itself), which
            // a broadcast receiver is not given: a foreground service does it, and says so.
            WirelessBootStartService.start(context)
        } else {
            Log.w(AppConstants.TAG, "No support start on boot")
        }
    }

    /** Whether the starter was run. */
    private fun rootStart(context: Context): Boolean {
        if (!Shell.getShell().isRoot) {
            Shell.getCachedShell()?.close()
            return false
        }

        Shell.cmd(StartToken.rootCommand(context)).exec()
        return true
    }

    companion object {
        /**
         * Taken by the first of the two boot broadcasts that starts the server, so that the second
         * one, which comes before the new server has sent its binder, does not start another
         * (whose starter would kill the first). Given back when the start could not be made.
         */
        private val rootStartTaken = AtomicBoolean(false)
    }
}
