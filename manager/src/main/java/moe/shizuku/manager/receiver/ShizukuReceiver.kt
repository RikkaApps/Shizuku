package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import moe.shizuku.manager.shell.ShellBinderRequestHandler

class ShizukuReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if ("rikka.shizuku.intent.action.REQUEST_BINDER" == intent.action) {
            val pending = goAsync()
            ShellBinderRequestHandler.handleRequest(context, intent, WAIT_MS) { pending.finish() }
        }
    }

    private companion object {
        /** Within the five seconds rish waits for its answer. */
        const val WAIT_MS = 4_000L
    }
}
