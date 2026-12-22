package moe.shizuku.manager.legacy

import android.os.Bundle
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.shell.RishAccess
import moe.shizuku.manager.shell.ShellBinderRequestHandler

class ShellRequestHandlerActivity : AppActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Elsewhere this would only be one more way for any app to be handed the binder: it is
        // not enabled there, unless the system was updated since.
        if (RishAccess.usesActivity) {
            ShellBinderRequestHandler.handleRequest(applicationContext, intent, WAIT_MS) {}
        }
        finish()
    }

    private companion object {
        /** Shorter than the broadcast's: rish asks here a second later, or more. */
        const val WAIT_MS = 2_500L
    }
}
