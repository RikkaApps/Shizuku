package moe.shizuku.manager.starter

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import moe.shizuku.manager.AppConstants.EXTRA
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbKeyException
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.manager.app.AppBarActivity
import moe.shizuku.manager.databinding.StarterActivityBinding
import rikka.lifecycle.Resource
import rikka.lifecycle.Status
import rikka.lifecycle.viewModels
import rikka.shizuku.Shizuku
import java.net.ConnectException
import javax.net.ssl.SSLProtocolException

private class NotRootedException : Exception()

class StarterActivity : AppBarActivity() {

    private val viewModel by viewModels {
        ViewModel(
            this,
            intent.getBooleanExtra(EXTRA_IS_ROOT, true),
            intent.getStringExtra(EXTRA_HOST),
            intent.getIntExtra(EXTRA_PORT, 0),
            intent.getBooleanExtra(EXTRA_REQUIRE_TLS, true)
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.setHomeAsUpIndicator(R.drawable.ic_close_24)

        val binding = StarterActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)

        viewModel.output.observe(this) {
            val output = it.data.orEmpty().trim()
            if (output.endsWith("info: shizuku_starter exit with 0")) {
                // The service may have come already, while this screen was in the background.
                if (viewModel.started.value != true) {
                    viewModel.appendOutput("")
                    viewModel.appendOutput("Waiting for service...")
                }
            } else if (it.status == Status.ERROR) {
                var message = 0
                when (it.error) {
                    is AdbKeyException -> {
                        message = R.string.adb_error_key_store
                    }
                    is NotRootedException -> {
                        message = R.string.start_with_root_failed
                    }
                    is ConnectException -> {
                        message = R.string.cannot_connect_port
                    }
                    is SSLProtocolException -> {
                        message = R.string.adb_pair_required
                    }
                }

                if (message != 0) {
                    MaterialAlertDialogBuilder(this)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
            binding.text1.text = output
        }

        viewModel.started.observe(this) {
            if (it == true) {
                window?.decorView?.postDelayed({
                    if (!isFinishing) finish()
                }, 3000)
            }
        }
    }

    companion object {

        const val EXTRA_IS_ROOT = "$EXTRA.IS_ROOT"
        const val EXTRA_HOST = "$EXTRA.HOST"
        const val EXTRA_PORT = "$EXTRA.PORT"
        /** False only for the legacy TCP port (adb tcpip), whose adbd does not use TLS. */
        const val EXTRA_REQUIRE_TLS = "$EXTRA.REQUIRE_TLS"
    }
}

private class ViewModel(context: Context, root: Boolean, host: String?, port: Int, private val requireTls: Boolean) : androidx.lifecycle.ViewModel() {

    private val sb = StringBuilder()
    private val _output = MutableLiveData<Resource<String>>()

    val output = _output as LiveData<Resource<String>>

    private val _started = MutableLiveData<Boolean>()

    /** Whether the new server's binder has come. */
    val started = _started as LiveData<Boolean>

    // Here, and from before the start: the screen sees what LiveData holds when it comes back,
    // and the binder may come while it is in the background or being recreated. Not sticky, so
    // the binder of a server that already runs does not count.
    private val binderListener = Shizuku.OnBinderReceivedListener {
        if (_started.value != true) {
            appendOutput("Service started, this window will be automatically closed in 3 seconds")
            _started.value = true
        }
    }

    init {
        Shizuku.addBinderReceivedListener(binderListener)
    }

    override fun onCleared() {
        Shizuku.removeBinderReceivedListener(binderListener)
    }

    init {
        try {
            if (root) {
                startRoot()
            } else {
                startAdb(host!!, port)
            }
        } catch (e: Throwable) {
            postResult(e)
        }
    }

    fun appendOutput(line: String) {
        synchronized(sb) { sb.appendLine(line) }
        postResult()
    }

    private fun postResult(throwable: Throwable? = null) {
        // A copy, because the screen reads it while the next line may be being written by the
        // start's own thread, and posted under the lock so an older copy cannot arrive later.
        synchronized(sb) {
            val text = sb.toString()
            if (throwable == null)
                _output.postValue(Resource.success(text))
            else
                _output.postValue(Resource.error(throwable, text))
        }
    }

    private fun startRoot() {
        synchronized(sb) { sb.append("Starting with root...").append('\n').append('\n') }
        postResult()

        GlobalScope.launch(Dispatchers.IO) {
            if (!Shell.getShell().isRoot) {
                Shell.getCachedShell()?.close()
                synchronized(sb) { sb.append('\n').append("Can't open root shell, try again...").append('\n') }

                postResult()
                if (!Shell.getShell().isRoot) {
                    synchronized(sb) { sb.append('\n').append("Still not :(").append('\n') }
                    postResult(NotRootedException())
                    return@launch
                }
            }

            Shell.cmd(Starter.internalCommand).to(object : CallbackList<String?>() {
                override fun onAddElement(s: String?) {
                    synchronized(sb) { sb.append(s).append('\n') }
                    postResult()
                }
            }).submit {
                if (it.code != 0) {
                    synchronized(sb) { sb.append('\n').append("Send this to developer may help solve the problem.") }
                    postResult()
                }
            }
        }
    }

    private fun startAdb(host: String, port: Int) {
        synchronized(sb) { sb.append("Starting with wireless adb in port $port...").append('\n').append('\n') }
        postResult()

        GlobalScope.launch(Dispatchers.IO) {
            val key = try {
                AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
            } catch (e: Throwable) {
                e.printStackTrace()
                synchronized(sb) { sb.append('\n').append(Log.getStackTraceString(e)) }

                postResult(AdbKeyException(e))
                return@launch
            }

            val client = AdbClient(host, port, key, requireTls)
            client.runCatching {
                try {
                    connect()
                    shellCommand(Starter.internalCommand) {
                        synchronized(sb) { sb.append(String(it)) }
                        postResult()
                    }
                } finally {
                    // Also when it fails, or its socket stays open.
                    close()
                }
            }.onFailure {
                it.printStackTrace()

                synchronized(sb) { sb.append('\n').append(Log.getStackTraceString(it)) }
                postResult(it)
            }
        }
    }
}
