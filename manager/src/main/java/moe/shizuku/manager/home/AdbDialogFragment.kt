package moe.shizuku.manager.home

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.MutableLiveData
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.R
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.databinding.AdbDialogBinding
import moe.shizuku.manager.starter.StarterActivity
import moe.shizuku.manager.utils.EnvironmentUtils

@RequiresApi(Build.VERSION_CODES.R)
class AdbDialogFragment : DialogFragment() {

    private lateinit var binding: AdbDialogBinding
    private lateinit var adbMdns: AdbMdns
    private val port = MutableLiveData<Int>()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        binding = AdbDialogBinding.inflate(layoutInflater)
        adbMdns = AdbMdns(context, AdbMdns.TLS_CONNECT) {
            port.postValue(it)
        }

        val port = EnvironmentUtils.getAdbTcpPort()

        val builder = MaterialAlertDialogBuilder(context).apply {
            setTitle(R.string.dialog_adb_discovery)
            setView(binding.root)
            setNegativeButton(android.R.string.cancel, null)
            setPositiveButton(R.string.development_settings, null)

            // 0 is a device where the port was turned off, not one to connect to.
            if (port > 0) {
                setNeutralButton("$port", null)
            }
        }
        val dialog = builder.create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnShowListener { onDialogShow(dialog) }
        return dialog
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        tcpWarning?.dismiss()
        tcpWarning = null
        adbMdns.stop()
    }

    private fun onDialogShow(dialog: AlertDialog) {
        adbMdns.start()
        val context = dialog.context
        // Wireless debugging only, which is what was asked for. Not USB debugging, and not the
        // expiry of every computer's authorization, which is the user's to keep.
        if (context.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
            try {
                Settings.Global.putInt(context.contentResolver, "adb_wifi_enabled", 1)
            } catch (_: SecurityException) {
            }
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            intent.putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            try {
                it.context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
            }
        }

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            confirmTcpPort(it.context, EnvironmentUtils.getAdbTcpPort())
        }

        port.observe(this) {
            if (it > 65535 || it < 1) return@observe
            startAndDismiss(it, requireTls = true)
        }
    }

    /** The warning about the TCP port, closed with this dialog. */
    private var tcpWarning: Dialog? = null

    /**
     * The TCP port of "adb tcpip" is open to the network, unencrypted: with wireless debugging
     * there to use instead, it is not used without saying so. That is still searched for behind
     * the warning, and used as soon as it is found.
     */
    private fun confirmTcpPort(context: Context, port: Int) {
        if (port <= 0) return
        tcpWarning?.dismiss()
        tcpWarning = MaterialAlertDialogBuilder(context)
            .setTitle(getString(R.string.dialog_adb_tcp_title, port))
            .setMessage(R.string.dialog_adb_tcp_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.dialog_adb_tcp_start) { _, _ ->
                if (isAdded) startAndDismiss(port, requireTls = false)
            }
            .show()
    }

    private fun startAndDismiss(port: Int, requireTls: Boolean) {
        val host = "127.0.0.1"
        val intent = Intent(context, StarterActivity::class.java).apply {
            putExtra(StarterActivity.EXTRA_IS_ROOT, false)
            putExtra(StarterActivity.EXTRA_HOST, host)
            putExtra(StarterActivity.EXTRA_PORT, port)
            putExtra(StarterActivity.EXTRA_REQUIRE_TLS, requireTls)
            putExtra(StarterActivity.EXTRA_DISCOVERED, requireTls)
        }
        requireContext().startActivity(intent)

        dismissAllowingStateLoss()
    }

    fun show(fragmentManager: FragmentManager) {
        if (fragmentManager.isStateSaved) return
        show(fragmentManager, javaClass.simpleName)
    }
}
