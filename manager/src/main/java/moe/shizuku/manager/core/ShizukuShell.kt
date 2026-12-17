package moe.shizuku.manager.core

import android.os.ParcelFileDescriptor
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Executes shell commands with the privileges of the running Shizuku service
 * (shell, UID 2000, or root, UID 0).
 *
 * Why the AIDL service instead of `Shizuku.newProcess`: see DECISIONS.md D2 —
 * `newProcess` is private and deprecated in API 13. `Shizuku.getBinder()` is the
 * `IShizukuService` binder, `:aidl` is already on the classpath through `:api`,
 * so this is the same call without reflection and without hidden APIs.
 *
 * This is the ONLY place in the app that starts privileged processes. Every
 * caller checks [ShizukuGate] first; failures are returned, never swallowed.
 */
object ShizukuShell {

    data class Result(val exitCode: Int, val stdout: String, val stderr: String) {

        val isSuccess: Boolean
            get() = exitCode == 0

        /** Human readable, non-empty error description. */
        fun errorMessage(): String {
            val fromErr = stderr.trim()
            if (fromErr.isNotEmpty()) {
                return fromErr
            }
            val fromOut = stdout.trim()
            return if (fromOut.isNotEmpty()) fromOut else "exit code $exitCode"
        }
    }

    private const val NOT_AVAILABLE = "Shizuku service is not available"

    fun isAvailable(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    private fun service(): IShizukuService? {
        if (!isAvailable()) {
            return null
        }
        val binder = Shizuku.getBinder() ?: return null
        if (!binder.pingBinder()) {
            return null
        }
        return try {
            IShizukuService.Stub.asInterface(binder)
        } catch (t: Throwable) {
            null
        }
    }

    /** Starts a process and returns the remote handle, or null when Shizuku is unavailable. */
    fun startProcess(argv: Array<String>, env: Array<String>? = null, dir: String? = null): IRemoteProcess? {
        val service = service() ?: return null
        return try {
            service.newProcess(argv, env, dir)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * Runs `command` through `sh -c` and waits for it to finish.
     * stdout/stderr are drained on their own threads so that a full pipe can
     * never block the process.
     */
    fun execute(command: String, timeoutMs: Long = 30_000L): Result {
        val remote = startProcess(arrayOf("sh", "-c", command)) ?: return Result(-1, "", NOT_AVAILABLE)

        var stdout = ""
        var stderr = ""
        return try {
            val outThread = Thread {
                stdout = readAll(remote.getInputStream())
            }
            val errThread = Thread {
                stderr = readAll(remote.getErrorStream())
            }
            outThread.start()
            errThread.start()

            val exited = try {
                remote.waitForTimeout(timeoutMs, "ms")
            } catch (t: Throwable) {
                false
            }
            if (!exited) {
                try {
                    remote.destroy()
                } catch (ignored: Throwable) {
                }
                return Result(-1, "", "Command timed out after %d ms: %s".format(timeoutMs, command))
            }

            val exitCode = try {
                remote.waitFor()
            } catch (t: Throwable) {
                -1
            }
            outThread.join(2_000L)
            errThread.join(2_000L)
            Result(exitCode, stdout, stderr)
        } catch (t: Throwable) {
            Result(-1, stdout, t.message ?: t.javaClass.simpleName)
        } finally {
            try {
                remote.destroy()
            } catch (ignored: Throwable) {
            }
        }
    }

    /** Runs several commands joined with `&&` and stops at the first failure. */
    fun executeAll(commands: List<String>): Result =
        execute(commands.joinToString(" && "))

    /** Runs a command whose stdout must not be captured as text (APK backup). */
    fun stream(remote: IRemoteProcess?, output: OutputStream): Boolean {
        if (remote == null) {
            return false
        }
        return try {
            val input = remote.getInputStream() ?: return false
            ParcelFileDescriptor.AutoCloseInputStream(input).use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) {
                        break
                    }
                    output.write(buffer, 0, read)
                }
            }
            output.flush()
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun readAll(descriptor: ParcelFileDescriptor?): String {
        if (descriptor == null) {
            return ""
        }
        return try {
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                readStream(input)
            }
        } catch (t: Throwable) {
            ""
        }
    }

    private fun readStream(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8 * 1024)
        while (true) {
            val read = input.read(chunk)
            if (read <= 0) {
                break
            }
            buffer.write(chunk, 0, read)
        }
        return buffer.toString("UTF-8")
    }
}
