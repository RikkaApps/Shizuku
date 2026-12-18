package moe.shizuku.manager.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LoopbackPowerMode
import moe.shizuku.manager.adb.AdbLoopbackManager
import moe.shizuku.manager.adb.LoopbackSnapshot
import moe.shizuku.manager.adb.LoopbackState
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.databinding.HomeStartLoopbackAdbBinding
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

class StartLoopbackAdbViewHolder(
    private val binding: HomeStartLoopbackAdbBinding,
    root: View
) : BaseViewHolder<Any?>(root) {

    companion object {
        val CREATOR = Creator<Any> { inflater: LayoutInflater, parent: ViewGroup? ->
            val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
            val inner = HomeStartLoopbackAdbBinding.inflate(inflater, outer.root, true)
            StartLoopbackAdbViewHolder(inner, outer.root)
        }
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null

    init {
        binding.button1.setOnClickListener { v: View ->
            val state = AdbLoopbackManager.snapshot.value.state
            if (state == LoopbackState.CONNECTED || state == LoopbackState.CONNECTING || state == LoopbackState.RECONNECTING) {
                AdbLoopbackManager.disconnectByUser(v.context)
            } else {
                AdbLoopbackManager.connectAndStartAsync(v.context, allowTlsFallback = true, isManual = true)
            }
        }
        binding.button2.setOnClickListener { v: View ->
            showConfigDialog(v.context)
        }
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                startObserving()
            }

            override fun onViewDetachedFromWindow(v: View) {
                collectJob?.cancel()
                collectJob = null
            }
        })
    }

    override fun onBind(payloads: MutableList<Any>) {
        super.onBind(payloads)
        render(AdbLoopbackManager.snapshot.value)
        if (itemView.isAttachedToWindow && collectJob == null) {
            startObserving()
        }
    }

    private fun startObserving() {
        collectJob?.cancel()
        collectJob = uiScope.launch {
            AdbLoopbackManager.snapshot.collectLatest { snapshot ->
                render(snapshot)
            }
        }
    }

    private fun render(snapshot: LoopbackSnapshot) {
        val ctx = itemView.context
        val statusText = when (snapshot.state) {
            LoopbackState.CONNECTED -> ctx.getString(R.string.loopback_status_connected, snapshot.port)
            LoopbackState.CONNECTING -> ctx.getString(R.string.loopback_status_connecting, snapshot.port)
            LoopbackState.WAITING_AUTH -> ctx.getString(R.string.loopback_status_waiting_auth)
            LoopbackState.DEEP_SLEEP -> ctx.getString(R.string.loopback_status_deep_sleep)
            LoopbackState.RECONNECTING -> ctx.getString(R.string.loopback_status_reconnecting, snapshot.retryAttempt)
            LoopbackState.PORT_CLOSED -> ctx.getString(R.string.loopback_status_port_closed, snapshot.port)
            LoopbackState.AUTH_DENIED -> ctx.getString(R.string.loopback_status_auth_denied)
            LoopbackState.AUTH_TIMEOUT -> ctx.getString(R.string.loopback_status_auth_timeout)
            LoopbackState.STOPPED -> ctx.getString(R.string.loopback_status_stopped)
            LoopbackState.IDLE -> ctx.getString(R.string.loopback_status_idle)
        }
        val modeLabel = when (ShizukuSettings.getLoopbackPowerMode()) {
            LoopbackPowerMode.BALANCED -> ctx.getString(R.string.loopback_mode_balanced)
            LoopbackPowerMode.KEEP_ALIVE -> ctx.getString(R.string.loopback_mode_keep_alive)
            else -> ctx.getString(R.string.loopback_mode_ultra_save)
        }
        val deepSleepTag = if (ShizukuSettings.isLoopbackDeepSleepOnLock()) {
            " · " + ctx.getString(R.string.loopback_deep_sleep_tag)
        } else {
            ""
        }

        binding.text1.text = "$statusText\n$modeLabel$deepSleepTag"
        val fp = snapshot.fingerprint
        binding.text2.text = if (!fp.isNullOrBlank()) {
            ctx.getString(R.string.loopback_fingerprint_label, fp)
        } else {
            ctx.getString(R.string.loopback_description)
        }

        val active = snapshot.state == LoopbackState.CONNECTED ||
            snapshot.state == LoopbackState.CONNECTING ||
            snapshot.state == LoopbackState.RECONNECTING
        binding.button1.text = ctx.getString(
            if (active) R.string.loopback_action_disconnect else R.string.loopback_button_connect
        )
    }

    private fun showConfigDialog(context: Context) {
        val density = context.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * density).toInt(), pad, 0)
        }

        val portLabel = TextView(context).apply {
            text = context.getString(R.string.loopback_port_label)
        }
        val portInput = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(ShizukuSettings.getLoopbackPort().toString())
        }
        container.addView(portLabel)
        container.addView(portInput)

        val modeLabel = TextView(context).apply {
            text = context.getString(R.string.loopback_mode_label)
            setPadding(0, (12 * density).toInt(), 0, (4 * density).toInt())
        }
        val radioGroup = RadioGroup(context).apply { orientation = RadioGroup.VERTICAL }
        val rbUltra = RadioButton(context).apply {
            id = View.generateViewId()
            text = context.getString(R.string.loopback_mode_ultra_save)
        }
        val rbBalanced = RadioButton(context).apply {
            id = View.generateViewId()
            text = context.getString(R.string.loopback_mode_balanced)
        }
        val rbKeepAlive = RadioButton(context).apply {
            id = View.generateViewId()
            text = context.getString(R.string.loopback_mode_keep_alive)
        }
        radioGroup.addView(rbUltra)
        radioGroup.addView(rbBalanced)
        radioGroup.addView(rbKeepAlive)
        when (ShizukuSettings.getLoopbackPowerMode()) {
            LoopbackPowerMode.BALANCED -> radioGroup.check(rbBalanced.id)
            LoopbackPowerMode.KEEP_ALIVE -> radioGroup.check(rbKeepAlive.id)
            else -> radioGroup.check(rbUltra.id)
        }
        container.addView(modeLabel)
        container.addView(radioGroup)

        val cbAutoBoot = CheckBox(context).apply {
            text = context.getString(R.string.loopback_option_auto_boot)
            isChecked = ShizukuSettings.isLoopbackAutoBoot()
        }
        val cbDeepSleep = CheckBox(context).apply {
            text = context.getString(R.string.loopback_option_deep_sleep)
            isChecked = ShizukuSettings.isLoopbackDeepSleepOnLock()
        }
        val cbAutoWss = CheckBox(context).apply {
            text = context.getString(R.string.loopback_option_auto_wss)
            isChecked = ShizukuSettings.isLoopbackAutoGrantWss()
        }
        container.addView(cbAutoBoot)
        container.addView(cbDeepSleep)
        container.addView(cbAutoWss)

        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.home_loopback_title)
            .setView(container)
            .setNeutralButton(R.string.loopback_button_battery) { _, _ ->
                requestIgnoreBatteryOptimizations(context)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val port = portInput.text?.toString()?.toIntOrNull()
                    ?.takeIf { it in 1..65535 } ?: ShizukuSettings.DEFAULT_LOOPBACK_PORT
                val mode = when (radioGroup.checkedRadioButtonId) {
                    rbBalanced.id -> LoopbackPowerMode.BALANCED
                    rbKeepAlive.id -> LoopbackPowerMode.KEEP_ALIVE
                    else -> LoopbackPowerMode.ULTRA_SAVE
                }
                ShizukuSettings.setLoopbackPort(port)
                ShizukuSettings.setLoopbackPowerMode(mode)
                ShizukuSettings.setLoopbackAutoBoot(cbAutoBoot.isChecked)
                ShizukuSettings.setLoopbackDeepSleepOnLock(cbDeepSleep.isChecked)
                ShizukuSettings.setLoopbackAutoGrantWss(cbAutoWss.isChecked)
                render(AdbLoopbackManager.snapshot.value.copy(port = port))
            }
            .show()
    }

    private fun requestIgnoreBatteryOptimizations(context: Context) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isIgnoringBatteryOptimizations(context.packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:${context.packageName}")
                }
                context.startActivity(intent)
            } else {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } catch (_: Throwable) {
        }
    }
}
