package moe.shizuku.manager.shell

import android.content.ComponentName
import android.content.Context
import android.os.Build
import moe.shizuku.manager.ktx.isComponentEnabled
import moe.shizuku.manager.ktx.setComponentEnabled
import moe.shizuku.manager.legacy.ShellRequestHandlerActivity
import moe.shizuku.manager.receiver.ShizukuReceiver

/**
 * Whether rish may ask this app for the server's binder. Any app can ask the same way, and while it
 * gives no access by itself, it lets every app reach the server: off until the user turns it on.
 *
 * What takes the request is disabled while it is off, so the system keeps other apps from it. That
 * is also where the setting is kept, and where rish looks when it gets no answer.
 */
object RishAccess {

    /**
     * rish asks through the activity on Android 8.0 and 8.1, where it can't send the broadcast,
     * and from Android 16 on, where some builds drop it.
     */
    val usesActivity: Boolean
        get() = Build.VERSION.SDK_INT.let {
            it == Build.VERSION_CODES.O || it == Build.VERSION_CODES.O_MR1 || it >= Build.VERSION_CODES.BAKLAVA
        }

    private fun receiver(context: Context) = ComponentName(context, ShizukuReceiver::class.java)

    private fun activity(context: Context) = ComponentName(context, ShellRequestHandlerActivity::class.java)

    fun isEnabled(context: Context): Boolean =
        context.packageManager.isComponentEnabled(receiver(context), defaultValue = false)

    fun setEnabled(context: Context, enabled: Boolean) {
        val pm = context.packageManager
        pm.setComponentEnabled(receiver(context), enabled)
        pm.setComponentEnabled(activity(context), enabled && usesActivity)
    }
}
