package moe.shizuku.manager.starter

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.topjohnwu.superuser.CallbackList
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
import moe.shizuku.manager.starter.WirelessAdbStarter.isKeyRejected
import java.net.ConnectException

private class NotRootedException : Exception()

class StarterActivity : AppBarActivity() {

    private val viewModel by viewModels {
        ViewModel(
            this,
            intent.getBooleanExtra(EXTRA_IS_ROOT, true),
            intent.getStringExtra(EXTRA_HOST),
            intent.getIntExtra(EXTRA_PORT, 0),
            intent.getBooleanExtra(EXTRA_REQUIRE_TLS, true),
            intent.getBooleanExtra(EXTRA_DISCOVERED, false)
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
                    else -> {
                        // Only when adbd turned the key away: any TLS failure said so before,
                        // and what answers on the port may not be adbd, and fail on purpose to
                        // send the user to pair.
                        if (it.error?.isKeyRejected() == true) {
                            message = R.string.adb_pair_required
                        }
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
        /** The port was found announced on the network, and other announced ones may be tried. */
        const val EXTRA_DISCOVERED = "$EXTRA.DISCOVERED"
    }
}

private class ViewModel(
    context: Context,
    root: Boolean,
    host: String?,
    port: Int,
    private val requireTls: Boolean,
    private val discovered: Boolean
) : androidx.lifecycle.ViewModel() {

    private val appContext = context.applicationContext

    /** Completed when the new server's binder has come. */
    private val startedSignal = CompletableDeferred<Unit>()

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
        startedSignal.complete(Unit)
        if (_started.value != true) {
            appendOutput("Service started, this window will be automatically closed in 3 seconds")
            _started.value = true
        }
    }

    init {
        Shizuku.addBinderReceivedListener(binderListener)
    }

    /** Set once the screen is gone for good. */
    @Volatile
    private var cleared = false

    /** The connection of the start under way, and whether the starter has said anything yet. */
    @Volatile
    private var activeClient: AdbClient? = null

    @Volatile
    private var starterSpoke = false

    /** The token given to the port tried last. Used by the start's own thread only. */
    @Volatile
    private var lastToken: String? = null

    override fun onCleared() {
        cleared = true
        // A port that took the connection and says nothing is not adbd: it is let go with the
        // screen, rather than holding its socket for minutes. Once the starter speaks, the start
        // is a real one, and it finishes, as stopping it halfway could leave no server at all.
        if (!starterSpoke) {
            activeClient?.abort()
        }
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
            val underWay = ServerWatchdog.startUnderWay()
            if (!Shell.getShell().isRoot) {
                Shell.getCachedShell()?.close()
                synchronized(sb) { sb.append('\n').append("Can't open root shell, try again...").append('\n') }

                postResult()
                if (!Shell.getShell().isRoot) {
                    synchronized(sb) { sb.append('\n').append("Still not :(").append('\n') }
                    postResult(NotRootedException())
                    underWay.close()
                    return@launch
                }
            }

            Shell.cmd(StartToken.rootCommand(appContext)).to(object : CallbackList<String?>() {
                override fun onAddElement(s: String?) {
                    synchronized(sb) { sb.append(s).append('\n') }
                    postResult()
                }
            }).submit {
                underWay.close()
                if (it.code != 0) {
                    synchronized(sb) { sb.append('\n').append("Send this to developer may help solve the problem.") }
                    postResult()
                }
            }
        }
    }

    private fun startAdb(host: String, firstPort: Int) {
        // Not the screen's scope: a start that has begun finishes after the screen is gone, or
        // there may be no server at all. What can be ended with it is, in onCleared.
        GlobalScope.launch(Dispatchers.IO) { ServerWatchdog.startUnderWay().use { startAdbOver(host, firstPort) } }
    }

    private suspend fun startAdbOver(host: String, firstPort: Int) {
        val key = try {
            AdbKey(PreferenceAdbKeyStore(ShizukuSettings.getPreferences()), "shizuku")
        } catch (e: Throwable) {
            e.printStackTrace()
            synchronized(sb) { sb.append('\n').append(Log.getStackTraceString(e)) }

            postResult(AdbKeyException(e))
            return
        }

        // A port found announced may be another app's, which answers like adbd and does
        // nothing, or fails on purpose. The other announced ones are tried then, as on boot,
        // and a start counts once the server's binder has come.
        val tried = mutableSetOf<Int>()
        var port: Int? = firstPort
        var lastError: Throwable? = null
        lastToken = null
        while (port != null) {
            tried += port
            // Two ports, and the first was given the start: it is likely not adbd's.
            lastToken?.let { StartToken.discard(appContext, it) }
            lastToken = null
            synchronized(sb) { sb.append("Starting with wireless adb in port $port...").append('\n').append('\n') }
            postResult()

            lastError = runStarter(host, port, key)
            // Announced ports, and the search for more, are what wireless debugging has from
            // Android 11 on. None tried once the screen is gone: the start under way finishes
            // (stopping it halfway could leave no server at all), but no other port is tried.
            if (!discovered || Build.VERSION.SDK_INT < Build.VERSION_CODES.R || cleared) break
            if (lastError == null) {
                if (withTimeoutOrNull(BINDER_TIMEOUT_MS) { startedSignal.await() } != null) break
                lastError = IllegalStateException("the server did not come after a start over port $port")
            }
            if (tried.size >= WirelessAdbStarter.MAX_PORTS) break
            synchronized(sb) { sb.append('\n').append("No start over port $port: ${lastError?.message}").append('\n') }
            postResult()
            port = WirelessAdbStarter.discoverPort(appContext, DISCOVERY_TIMEOUT_MS, tried)
        }
        lastError?.let { postResult(it) }
    }

    /** Runs the starter over [port]; returns what failed, or null. */
    private suspend fun runStarter(host: String, port: Int, key: AdbKey): Throwable? {
        val client = AdbClient(host, port, key, requireTls)
        starterSpoke = false
        activeClient = client
        if (cleared) client.abort()
        return runCatching {
            try {
                // Bounded as at boot: also once the screen is closed, the start that goes on
                // over a port that spoke ends by then.
                client.runWithin(WirelessAdbStarter.STARTER_TIMEOUT_MS) {
                    client.connect()
                    // A new token for each port: one that is not adbd's gets one that no start uses.
                    val start = StartToken.adbStart(appContext)
                    lastToken = start.token
                    client.shellCommand(start.command, stdin = start.stdin) {
                        starterSpoke = true
                        synchronized(sb) { sb.append(String(it)) }
                        postResult()
                    }
                }
            } finally {
                activeClient = null
            }
        }.exceptionOrNull()?.also {
            it.printStackTrace()
            synchronized(sb) { sb.append('\n').append(Log.getStackTraceString(it)) }
            postResult()
        }
    }

    private companion object {
        const val BINDER_TIMEOUT_MS = 15_000L
        const val DISCOVERY_TIMEOUT_MS = 10_000L
    }
}
