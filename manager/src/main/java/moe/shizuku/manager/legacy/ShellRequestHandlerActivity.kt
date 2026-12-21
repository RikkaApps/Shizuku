package moe.shizuku.manager.legacy

import android.os.Build
import android.os.Bundle
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.shell.ShellBinderRequestHandler

class ShellRequestHandlerActivity : AppActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // rish asks through this activity on Android 8.0 and 8.1, where it can't send the
        // broadcast, and from Android 16 on, where some builds drop it. Elsewhere this was one
        // more way for any app to be handed the binder.
        val sdk = Build.VERSION.SDK_INT
        if (sdk == Build.VERSION_CODES.O || sdk == Build.VERSION_CODES.O_MR1 || sdk >= 36) {
            ShellBinderRequestHandler.handleRequest(applicationContext, intent, WAIT_MS) {}
        }
        finish()
    }

    private companion object {
        /** Shorter than the broadcast's: rish asks here a second later, or more. */
        const val WAIT_MS = 2_500L
    }
}
