package moe.shizuku.manager.authorization

import android.app.Dialog
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.Helps
import moe.shizuku.manager.R
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.databinding.ConfirmationDialogBinding
import moe.shizuku.manager.ktx.asHtmlAppLabel
import moe.shizuku.manager.ktx.toHtml
import moe.shizuku.manager.starter.StartToken
import moe.shizuku.manager.utils.Logger.LOGGER
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat
import rikka.core.res.resolveColor
import rikka.html.text.HtmlCompat
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED
import rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME

class RequestPermissionActivity : AppActivity() {

    companion object {
        /** The server's token for this dialog, given back with the answer. */
        private const val EXTRA_TOKEN = "moe.shizuku.privileged.api.intent.extra.REQUEST_PERMISSION_TOKEN"

        /**
         * How long the dialog has to be on the screen, with focus, before its buttons take a
         * tap. The app that asks is the one on the screen and can time its request under a tap
         * the user was making on it.
         */
        private const val INPUT_DELAY_MS = 600L
    }

    private var dialog: Dialog? = null
    private var requestUid: Int = -1
    private var requestPid: Int = -1
    private var requestCode: Int = -1
    private var requestToken: String? = null
    private var replied = false

    private val handler = Handler(Looper.getMainLooper())
    private var binderListener: Shizuku.OnBinderReceivedListener? = null
    private var binderTimeout: Runnable? = null

    /** Uptime from which the dialog's buttons take a tap; never while it has no focus. */
    private var acceptInputAt = Long.MAX_VALUE

    private fun setResult(requestUid: Int, requestPid: Int, requestCode: Int, allowed: Boolean, onetime: Boolean) {
        if (replied) return
        replied = true
        val data = Bundle()
        data.putBoolean(REQUEST_PERMISSION_REPLY_ALLOWED, allowed)
        data.putBoolean(REQUEST_PERMISSION_REPLY_IS_ONETIME, onetime)
        // The server's own token for this dialog: an answer without it is not taken.
        data.putString(EXTRA_TOKEN, requestToken)
        AuthorizationManager.changes.incrementAndGet()
        try {
            Shizuku.dispatchPermissionConfirmationResult(requestUid, requestPid, requestCode, data)
        } catch (e: Throwable) {
            LOGGER.e("dispatchPermissionConfirmationResult")
        }
    }

    private fun checkSelfPermission(): Boolean {
        val permission = try {
            Shizuku.checkRemotePermission("android.permission.GRANT_RUNTIME_PERMISSIONS") == PackageManager.PERMISSION_GRANTED
        } catch (e: Throwable) {
            // The server went away after it was waited for, so there is nobody left to answer.
            LOGGER.w(e, "checkRemotePermission")
            finish()
            return false
        }
        if (permission) return true

        val icon = getDrawable(R.drawable.ic_system_icon)
        icon?.setTint(theme.resolveColor(android.R.attr.colorAccent))

        val dialog = MaterialAlertDialogBuilder(this)
                .setIcon(icon)
                .setTitle("Shizuku: ${getString(R.string.app_management_dialog_adb_is_limited_title)}")
                .setMessage(getString(R.string.app_management_dialog_adb_is_limited_message, Helps.ADB.get()).toHtml(HtmlCompat.FROM_HTML_OPTION_TRIM_WHITESPACE))
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener { finish() }
                .create()
        dialog.setOnShowListener {
            (it as AlertDialog).findViewById<TextView>(android.R.id.message)?.movementMethod = LinkMovementMethod.getInstance()
        }
        try {
            dialog.show()
        } catch (ignored: Throwable) {
        }
        return false
    }

    /**
     * Calls [onReady] on the main thread once the binder is there, or finishes after 5 seconds.
     *
     * Waited for without blocking: the main thread used to sleep on a latch for this, and the
     * latch's timeout was never noticed, so a missing binder led on to a dialog that could not
     * answer.
     */
    private fun waitForBinder(onReady: () -> Unit) {
        val timeout = Runnable {
            binderListener?.let { Shizuku.removeBinderReceivedListener(it) }
            binderListener = null
            LOGGER.e("Binder not received in 5s")
            finish()
        }
        val listener = object : Shizuku.OnBinderReceivedListener {
            override fun onBinderReceived() {
                Shizuku.removeBinderReceivedListener(this)
                binderListener = null
                handler.removeCallbacks(timeout)
                binderTimeout = null
                if (!isFinishing && !isDestroyed) onReady()
            }
        }
        binderListener = listener
        binderTimeout = timeout
        handler.postDelayed(timeout, 5000)
        Shizuku.addBinderReceivedListenerSticky(listener, handler)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Nothing may be drawn over this dialog: an app that covers it could get a tap on
        // "allow" that the user meant for something else.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setHideOverlayWindows(true)
        }

        val uid = intent.getIntExtra("uid", -1)
        val pid = intent.getIntExtra("pid", -1)
        val code = intent.getIntExtra("requestCode", -1)
        val ai = intent.getParcelableExtra<ApplicationInfo>("applicationInfo")
        if (uid == -1 || pid == -1 || ai == null) {
            finish()
            return
        }
        requestUid = uid
        requestPid = pid
        requestCode = code
        requestToken = intent.getStringExtra(EXTRA_TOKEN)
        if (requestToken.isNullOrEmpty()) {
            // Not opened by the server, which always sends one: nothing is shown, as its answer
            // would not be taken anyway.
            LOGGER.w("Permission request for uid $uid without a token, not shown")
            requestUid = -1
            finish()
            return
        }

        waitForBinder { showConfirmation(uid, pid, code, ai) }
    }

    private fun showConfirmation(uid: Int, pid: Int, requestCode: Int, ai: ApplicationInfo) {
        if (!checkSelfPermission()) {
            setResult(uid, pid, requestCode, allowed = false, onetime = true)
            return
        }

        // The app is named from the package manager, not from what the intent carries: the
        // dialog is exported, and its caller could pass any name with any uid.
        val app = verifiedApplicationInfo(uid, ai)
        if (app == null) {
            LOGGER.w("Permission request for uid $uid names ${ai.packageName}, which is not one of its packages")
            setResult(uid, pid, requestCode, allowed = false, onetime = true)
            finish()
            return
        }
        val label = try {
            app.loadLabel(packageManager)
        } catch (e: Exception) {
            app.packageName
        }

        lateinit var shownDialog: Dialog
        val binding = ConfirmationDialogBinding.inflate(layoutInflater).apply {
            root.filterTouchesWhenObscured = true
            button1.filterTouchesWhenObscured = true
            button3.filterTouchesWhenObscured = true
            // A tap is taken only when it began after the dialog had been in front, with focus,
            // for a moment: a tap the user started on the app before the dialog came is not
            // an answer to it.
            // Every event of such a gesture is eaten, and so are those of one under way when
            // the focus goes.
            val guard = android.view.View.OnTouchListener { _, event -> event.downTime < acceptInputAt }
            button1.setOnTouchListener(guard)
            button3.setOnTouchListener(guard)
            button1.setOnClickListener {
                setResult(uid, pid, requestCode, allowed = true, onetime = false)
                shownDialog.dismiss()
            }
            button3.setOnClickListener {
                // Kept: a denial the user made stops the app from asking again, which it could
                // otherwise do without end. It can still be allowed from the app list.
                setResult(uid, pid, requestCode, allowed = false, onetime = false)
                shownDialog.dismiss()
            }
            // The label is the requesting app's own text, read as HTML here: escaped, so it
            // cannot add words or markup to the question.
            title.text = HtmlCompat.fromHtml(getString(R.string.permission_warning_template,
                    label.asHtmlAppLabel(app.packageName) + profileSuffix(uid), getString(R.string.permission_group_description)))
        }

        shownDialog = MaterialAlertDialogBuilder(this)
                .setView(binding.root)
                .setCancelable(false)
                .setOnDismissListener { finish() }
                .create()
        dialog = shownDialog
        // Off the main thread: the server asked is the one in question, and may not answer.
        Thread({
            val mismatch = runCatching {
                StartToken.verify(applicationContext) == StartToken.Verification.MISMATCH
            }.getOrDefault(false)
            if (mismatch) handler.post { binding.unverified.visibility = android.view.View.VISIBLE }
        }, "verify-server").start()
        shownDialog.setCanceledOnTouchOutside(false)
        shownDialog.show()
        // The dialog's own window has the focus: its changes start and stop the wait.
        shownDialog.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener { hasFocus ->
            acceptInputAt = if (hasFocus) SystemClock.uptimeMillis() + INPUT_DELAY_MS else Long.MAX_VALUE
        }
        if (shownDialog.window?.decorView?.hasWindowFocus() == true) {
            acceptInputAt = SystemClock.uptimeMillis() + INPUT_DELAY_MS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            shownDialog.window?.setHideOverlayWindows(true)
        }
    }

    /**
     * For an app of another user or profile, which one, as HTML: a cloned app has the name and
     * icon of the one it is a clone of.
     */
    private fun profileSuffix(uid: Int): String {
        val userId = UserHandleCompat.getUserId(uid)
        if (userId == UserHandleCompat.myUserId()) return ""
        val name = ShizukuSystemApis.getUsers().firstOrNull { it.id == userId }?.name
        return if (name.isNullOrBlank()) " ($userId)" else " - ${TextUtils.htmlEncode(name.take(50))} ($userId)"
    }

    /**
     * The application info of [ai]'s package as the package manager has it, when that package is
     * one of [uid]'s; null otherwise.
     */
    private fun verifiedApplicationInfo(uid: Int, ai: ApplicationInfo): ApplicationInfo? {
        if (ai.uid != uid) return null
        if (ai.packageName !in ShizukuSystemApis.getPackagesForUid(uid)) return null
        val userId = uid / 100000
        val fresh = ShizukuSystemApis.getApplicationInfo(ai.packageName, userId)
            ?: if (userId == UserHandleCompat.myUserId()) {
                try {
                    packageManager.getApplicationInfo(ai.packageName, 0)
                } catch (e: PackageManager.NameNotFoundException) {
                    null
                }
            } else null
        return fresh?.takeIf { it.uid == uid }
    }

    override fun onDestroy() {
        binderTimeout?.let { handler.removeCallbacks(it) }
        binderTimeout = null
        binderListener?.let { Shizuku.removeBinderReceivedListener(it) }
        binderListener = null
        dialog?.let {
            it.setOnDismissListener(null)
            runCatching { it.dismiss() }
            dialog = null
        }
        // A request left without an answer is denied, or the app waits for one forever. Not when
        // the screen is only being made again, for a rotation: the next one asks on.
        if (!replied && !isChangingConfigurations && requestUid != -1 && requestPid != -1 && Shizuku.pingBinder()) {
            setResult(requestUid, requestPid, requestCode, allowed = false, onetime = true)
        }
        super.onDestroy()
    }
}
