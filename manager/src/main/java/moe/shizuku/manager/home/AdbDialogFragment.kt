package moe.shizuku.manager.home

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.MutableLiveData
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import moe.shizuku.manager.R
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.AdbSettings
import moe.shizuku.manager.databinding.AdbDialogBinding
import moe.shizuku.manager.starter.StarterActivity
import moe.shizuku.manager.utils.EnvironmentUtils

@RequiresApi(Build.VERSION_CODES.R)
class AdbDialogFragment : DialogFragment() {

    private lateinit var binding: AdbDialogBinding
    private lateinit var adbMdns: AdbMdns
    private val port = MutableLiveData<Int>()

    private val handler = Handler(Looper.getMainLooper())
    private var retriedWireless = false
    private var retriedUsb = false

    // If no service is discovered, the wireless debugging TLS server may be stale even though
    // adb_wifi_enabled is already 1. Toggle it once before falling back to USB debugging.
    private val wirelessRetry = Runnable {
        val context = context
        if (!isAdded || context == null || port.value != null || retriedWireless) {
            return@Runnable
        }
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            return@Runnable
        }

        retriedWireless = true
        AdbSettings.restartWirelessDebugging(context)
        handler.postDelayed({
            if (!isAdded || port.value != null) {
                return@postDelayed
            }
            adbMdns.stop()
            adbMdns.start()
            handler.postDelayed(usbRetry, 4000)
        }, 1000)
    }

    // Last resort for ROMs that still require adb_enabled before the TLS server starts.
    private val usbRetry = Runnable {
        val context = context
        if (!isAdded || context == null || port.value != null || retriedUsb) {
            return@Runnable
        }
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            return@Runnable
        }

        retriedUsb = true
        AdbSettings.enableUsbDebugging(context)
        adbMdns.stop()
        adbMdns.start()
    }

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

            if (port != -1) {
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
        handler.removeCallbacksAndMessages(null)
        adbMdns.stop()
    }

    private fun onDialogShow(dialog: AlertDialog) {
        adbMdns.start()
        val context = dialog.context
        AdbSettings.enableWirelessDebugging(context)
        handler.postDelayed(wirelessRetry, 4000)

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
            startAndDismiss(EnvironmentUtils.getAdbTcpPort())
        }

        port.observe(this) {
            if (it > 65535 || it < 1) return@observe
            startAndDismiss(it)
        }
    }

    private fun startAndDismiss(port: Int) {
        val host = "127.0.0.1"
        val intent = Intent(context, StarterActivity::class.java).apply {
            putExtra(StarterActivity.EXTRA_IS_ROOT, false)
            putExtra(StarterActivity.EXTRA_HOST, host)
            putExtra(StarterActivity.EXTRA_PORT, port)
        }
        requireContext().startActivity(intent)

        dismissAllowingStateLoss()
    }

    fun show(fragmentManager: FragmentManager) {
        if (fragmentManager.isStateSaved) return
        show(fragmentManager, javaClass.simpleName)
    }
}
