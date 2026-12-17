package moe.shizuku.manager.legacy

import android.os.Build
import android.os.Bundle
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.shell.ShellBinderRequestHandler

class ShellRequestHandlerActivity : AppActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // rish asks through this activity only on Android 8.0 and 8.1, where it can't send the
        // broadcast. Elsewhere this was one more way for any app to be handed the binder.
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.O || Build.VERSION.SDK_INT == Build.VERSION_CODES.O_MR1) {
            ShellBinderRequestHandler.handleRequest(this, intent)
        }
        finish()
    }
}
