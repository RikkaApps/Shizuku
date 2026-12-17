package moe.shizuku.manager

import android.os.Binder
import android.os.Bundle
import android.os.Process
import androidx.core.os.bundleOf
import moe.shizuku.api.BinderContainer
import moe.shizuku.manager.utils.Logger.LOGGER
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_PID
import rikka.shizuku.ShizukuApiConstants.USER_SERVICE_ARG_TOKEN
import rikka.shizuku.ShizukuProvider
import rikka.shizuku.server.ktx.workerHandler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ShizukuManagerProvider : ShizukuProvider() {

    companion object {
        private const val EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER"
        private const val METHOD_SEND_USER_SERVICE = "sendUserService"
    }

    override fun onCreate(): Boolean {
        disableAutomaticSuiInitialization()
        return super.onCreate()
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (extras == null) return null

        return if (method == METHOD_SEND_USER_SERVICE) {
            // Only a user service sends this, and the server starts those as its own uid, root
            // or shell: the manifest's permission alone lets privileged apps through as well.
            val callingUid = Binder.getCallingUid()
            // The kernel's, not one the caller wrote: the server may kill it, with all it started,
            // if the service does not exit when asked.
            val callingPid = Binder.getCallingPid()
            if (callingUid != 0 && callingUid != 2000 && callingUid != Process.myUid()) {
                LOGGER.w("sendUserService from uid $callingUid refused")
                return null
            }
            try {
                extras.classLoader = BinderContainer::class.java.classLoader

                val token = extras.getString(USER_SERVICE_ARG_TOKEN) ?: return null
                val binder = extras.getParcelable<BinderContainer>(EXTRA_BINDER)?.binder ?: return null

                val countDownLatch = CountDownLatch(1)
                var reply: Bundle? = Bundle()
                // Taken by the listener or by the timeout, whichever comes first: a service whose
                // call has timed out has exited, and must not be attached later.
                val taken = AtomicBoolean(false)

                val listener = object : Shizuku.OnBinderReceivedListener {

                    override fun onBinderReceived() {
                        if (!taken.compareAndSet(false, true)) {
                            Shizuku.removeBinderReceivedListener(this)
                            return
                        }
                        try {
                            // The server's own uid, now that it is known: shell may not send for a
                            // server that runs as root.
                            val serverUid = Shizuku.getUid()
                            if (callingUid != serverUid && callingUid != Process.myUid()) {
                                throw SecurityException("sendUserService from uid $callingUid, server uid $serverUid")
                            }
                            // Throws for a token the server does not know, so no binder goes back.
                            Shizuku.attachUserService(binder, bundleOf(
                                USER_SERVICE_ARG_TOKEN to token,
                                USER_SERVICE_ARG_PID to callingPid
                            ))
                            reply!!.putParcelable(EXTRA_BINDER, BinderContainer(Shizuku.getBinder()))
                        } catch (e: Throwable) {
                            LOGGER.e(e, "attachUserService ${token.take(8)}")
                            reply = null
                        }

                        Shizuku.removeBinderReceivedListener(this)

                        countDownLatch.countDown()
                    }
                }

                Shizuku.addBinderReceivedListenerSticky(listener, workerHandler)

                if (countDownLatch.await(5, TimeUnit.SECONDS)) {
                    return reply
                }
                if (taken.compareAndSet(false, true)) {
                    Shizuku.removeBinderReceivedListener(listener)
                    LOGGER.e("Binder not received in 5s")
                    return null
                }
                // The binder came just now, and the service is being attached.
                countDownLatch.await()
                reply
            } catch (e: Throwable) {
                LOGGER.e(e, "sendUserService")
                null
            }
        } else {
            super.call(method, arg, extras)
        }
    }
}
