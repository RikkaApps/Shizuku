package moe.shizuku.manager.home

import android.content.Context
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.LocalAdbRecoveryService
import moe.shizuku.manager.databinding.HomeHuaweiRecoveryBinding
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.core.util.ClipboardUtils
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

class HuaweiRecoveryViewHolder(binding: HomeHuaweiRecoveryBinding, root: View) :
    BaseViewHolder<Any?>(root) {

    companion object {
        private const val TAG = "HuaweiRecoveryCard"
        const val KEY_DISMISSED = "huawei_recovery_card_dismissed"

        val CREATOR = Creator<Any> { inflater: LayoutInflater, parent: ViewGroup? ->
            val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
            val inner = HomeHuaweiRecoveryBinding.inflate(inflater, outer.root, true)
            HuaweiRecoveryViewHolder(inner, outer.root)
        }

        fun isDismissed(): Boolean =
            ShizukuSettings.getPreferences().getBoolean(KEY_DISMISSED, false)

        fun setDismissed(dismissed: Boolean) {
            ShizukuSettings.getPreferences().edit().putBoolean(KEY_DISMISSED, dismissed).apply()
        }

        fun shouldShow(): Boolean {
            if (!LocalAdbRecoveryService.isApplicable()) return false
            if (isDismissed()) return false
            return true
        }
    }

    private enum class CardState { PITCH, ACTIVE, PORT_CLOSED }

    private val titleView = binding.title
    private val textView = binding.text1
    private val button1 = binding.button1
    private val button2 = binding.button2

    init {
        button1.setOnClickListener { onPrimary(it.context) }
        button2.setOnClickListener { onSecondary(it.context) }
    }

    private fun currentState(): CardState {
        val enabled = LocalAdbRecoveryService.isEnabled()
        if (!enabled) return CardState.PITCH
        if (EnvironmentUtils.getAdbTcpPort() <= 0) return CardState.PORT_CLOSED
        return CardState.ACTIVE
    }

    override fun onBind() {
        super.onBind()
        when (currentState()) {
            CardState.PITCH -> {
                titleView.setText(R.string.home_huawei_recovery_title)
                textView.setText(R.string.home_huawei_recovery_message)
                button1.setText(R.string.home_huawei_recovery_enable)
                button2.setText(R.string.home_huawei_recovery_dismiss)
            }
            CardState.ACTIVE -> {
                titleView.setText(R.string.home_huawei_recovery_active_title)
                textView.setText(R.string.home_huawei_recovery_active_message)
                button1.setText(R.string.home_huawei_recovery_stop)
                button2.setText(R.string.home_huawei_recovery_dismiss)
            }
            CardState.PORT_CLOSED -> {
                titleView.setText(R.string.home_huawei_recovery_port_closed_title)
                textView.setText(R.string.home_huawei_recovery_port_closed_message)
                button1.setText(R.string.home_huawei_recovery_show_command)
                button2.setText(R.string.home_huawei_recovery_stop)
            }
        }
    }

    private fun onPrimary(context: Context) {
        when (currentState()) {
            CardState.PITCH -> confirmEnable(context)
            CardState.ACTIVE -> confirmStop(context)
            CardState.PORT_CLOSED -> showCommandDialog(context)
        }
    }

    private fun onSecondary(context: Context) {
        when (currentState()) {
            CardState.PITCH, CardState.ACTIVE -> {
                Log.i(TAG, "user dismissed Huawei recovery card")
                setDismissed(true)
                refreshHome()
            }
            CardState.PORT_CLOSED -> confirmStop(context)
        }
    }

    private fun confirmEnable(context: Context) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.home_huawei_recovery_title)
            .setMessage(R.string.home_huawei_recovery_confirm_message)
            .setPositiveButton(R.string.home_huawei_recovery_enable) { _, _ ->
                Log.i(TAG, "user enabled Huawei recovery")
                LocalAdbRecoveryService.start(context)
                refreshHome()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmStop(context: Context) {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.home_huawei_recovery_active_title)
            .setMessage(R.string.home_huawei_recovery_disable_message)
            .setPositiveButton(R.string.home_huawei_recovery_stop) { _, _ ->
                Log.i(TAG, "user disabled Huawei recovery")
                LocalAdbRecoveryService.stop(context)
                refreshHome()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showCommandDialog(context: Context) {
        val cmd = Starter.adbTcpipCommand()
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.home_huawei_recovery_port_closed_title)
            .setMessage(context.getString(R.string.home_huawei_recovery_command_message, cmd))
            .setPositiveButton(R.string.home_adb_dialog_view_command_copy_button) { _, _ ->
                if (ClipboardUtils.put(context, cmd)) {
                    Toast.makeText(
                        context,
                        context.getString(R.string.toast_copied_to_clipboard, cmd),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refreshHome() {
        (bindingAdapter as? HomeAdapter)?.updateData()
    }
}
