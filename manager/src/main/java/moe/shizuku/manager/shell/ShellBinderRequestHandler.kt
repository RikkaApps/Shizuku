package moe.shizuku.manager.shell

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import moe.shizuku.manager.utils.Logger.LOGGER
import rikka.shizuku.Shizuku

/** Gives rish the server's binder, through the binder its request carries. */
object ShellBinderRequestHandler {

    /** The answer: the server's binder, or null when there is no server. */
    private const val TRANSACTION_ANSWER = 1

    /** The request has come and is being worked on: rish need not ask another way. */
    private const val TRANSACTION_RECEIVED = 2

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Answers [intent]'s request, and calls [onDone] once it has. Called on the main thread.
     *
     * The request may be what started this process, and the server sends its binder only once it
     * sees that: it is waited for, up to [timeoutMs], as no binder means to rish that no server
     * runs.
     */
    fun handleRequest(context: Context, intent: Intent, timeoutMs: Long, onDone: () -> Unit) {
        val client = if (intent.action != "rikka.shizuku.intent.action.REQUEST_BINDER") null
        else runCatching { intent.getBundleExtra("data")?.getBinder("binder") }.getOrNull()
        if (client == null) {
            onDone()
            return
        }
        val sourceDir = context.applicationInfo.sourceDir

        if (Shizuku.pingBinder()) {
            answer(client, sourceDir)
            onDone()
            return
        }
        send(client, TRANSACTION_RECEIVED) {}

        var done = false
        lateinit var listener: Shizuku.OnBinderReceivedListener
        val finish = Runnable {
            if (done) return@Runnable
            done = true
            Shizuku.removeBinderReceivedListener(listener)
            answer(client, sourceDir)
            onDone()
        }
        listener = Shizuku.OnBinderReceivedListener {
            handler.removeCallbacks(finish)
            finish.run()
        }
        handler.postDelayed(finish, timeoutMs)
        Shizuku.addBinderReceivedListenerSticky(listener, handler)
    }

    private fun answer(client: IBinder, sourceDir: String) {
        val binder = Shizuku.getBinder()
        if (binder == null) {
            LOGGER.w("Binder not received or Shizuku service not running")
        }
        send(client, TRANSACTION_ANSWER) {
            it.writeStrongBinder(binder)
            // Read by a rish exported by an older version only: the current one looks it up.
            it.writeString(sourceDir)
        }
    }

    private fun send(client: IBinder, code: Int, write: (Parcel) -> Unit) {
        val data = Parcel.obtain()
        try {
            write(data)
            client.transact(code, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: Throwable) {
            LOGGER.w(e, "answer rish")
        } finally {
            data.recycle()
        }
    }
}
