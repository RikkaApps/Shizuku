package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import moe.shizuku.manager.auto.AutoResume

/**
 * Lets the paired Termux Console app (or the shell, for example through rish)
 * turn the Shizuku auto-resume toggle on/off. The broadcast is explicit and
 * only accepted from the console package, this app itself, or the ADB shell.
 */
class AutoResumeControlReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AutoResume.ACTION_SET_AUTO_RESUME) return

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Log.w(AutoResume.TAG, "Rejected auto-resume control broadcast on pre-13 Android")
            setResultData("unsupported")
            return
        }
        val uid = sentFromUid
        val sentPackage = sentFromPackage
        val allowed = AutoResume.isAllowedControlSender(
            uid,
            context.packageManager.getPackagesForUid(uid),
        ) || (uid == -1 && (sentPackage == null || sentPackage == "com.android.shell"))
        if (!allowed) {
            Log.w(AutoResume.TAG, "Rejected auto-resume control broadcast from uid $uid")
            setResultData("forbidden:$uid:$sentPackage")
            return
        }

        val enabled = intent.getBooleanExtra(AutoResume.EXTRA_ENABLED, false)
        if (enabled) {
            if (!AutoResume.isSupported()) {
                Log.w(AutoResume.TAG, "Auto-resume enable rejected: unsupported Android version")
                setResultData("unsupported")
                return
            }
            if (!AutoResume.hasPermission(context)) {
                Log.w(AutoResume.TAG, "Auto-resume enable rejected: WRITE_SECURE_SETTINGS not granted")
                setResultData("permission_required")
                return
            }
            if (!AutoResume.hasStoredAdbKey()) {
                Log.w(AutoResume.TAG, "Auto-resume enable rejected: no stored ADB pairing key")
                setResultData("pair_required")
                return
            }
        }
        AutoResume.setEnabled(context, enabled)
        Log.i(AutoResume.TAG, "Auto-resume ${if (enabled) "enabled" else "disabled"} via control broadcast")
        setResultCode(0)
        setResultData("ok")
    }
}
