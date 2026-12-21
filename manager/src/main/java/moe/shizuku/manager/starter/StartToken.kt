package moe.shizuku.manager.starter

import android.content.Context
import android.os.Parcel
import android.provider.Settings
import androidx.core.content.edit
import moe.shizuku.manager.ShizukuSettings
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * A secret for each start this app makes, by which it tells the server it started from another
 * process of the same uid that sent a binder in its place.
 *
 * In ADB mode every process an allowed app runs through Shizuku has the server's uid, and can
 * kill the server and send the manager a binder of its own: the revokes and grants made here
 * would then go to it. The token is given to the starter on its stdin, never in its command line,
 * which processes of the same uid can read; the starter hands it to the server when the server
 * asks for it. The server answers a challenge with it, and only the manager may ask.
 *
 * Over wireless debugging this is as good as the port the start went to: any app can announce
 * one, and nothing tells adbd's from it. The token of a port that took the start and brought no
 * server is not taken anymore once another port is tried (see [discard]).
 */
object StartToken {

    /** The tokens of this boot's starts, oldest first, separated by commas. */
    private const val KEY_TOKENS = "start_tokens"
    private const val KEY_BOOT = "start_token_boot"

    /** Must match the server's `BINDER_TRANSACTION_answerChallenge`. */
    private const val TRANSACTION_ANSWER_CHALLENGE = 10002

    private const val STARTER_FLAG = "--token-stdin"

    /** Starts whose server may still come, and the one that has. */
    private const val MAX_TOKENS = 8

    enum class Verification {
        /** The server answered with this app's token: the one this app started. */
        VERIFIED,

        /** No start was made from here since the boot: started by hand, nothing to check. */
        NOT_STARTED_HERE,

        /** This app started a server, and the one that answers is not it, or not as it. */
        MISMATCH,
    }

    private fun bootCount(context: Context): Int =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun tokens(context: Context): List<String> {
        val state = ShizukuSettings.getState() ?: return emptyList()
        if (state.getInt(KEY_BOOT, -2) != bootCount(context)) return emptyList()
        return state.getString(KEY_TOKENS, null)?.split(',')?.filter { it.isNotEmpty() }.orEmpty()
    }

    private fun store(context: Context, tokens: List<String>) {
        ShizukuSettings.getState()?.edit(commit = true) {
            putString(KEY_TOKENS, tokens.joinToString(","))
            putInt(KEY_BOOT, bootCount(context))
        }
    }

    /**
     * A new token for a start about to be made. Those before it are kept: the start may fail and
     * leave the server that runs, or one begun before it may be the one whose server stays.
     */
    @Synchronized
    private fun create(context: Context): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        val tokens = (tokens(context) + token).toMutableList()
        // The first is the running server's, once it was verified.
        while (tokens.size > MAX_TOKENS) tokens.removeAt(1)
        store(context, tokens)
        return token
    }

    /** [token] went to a port that brought no server: one that comes with it is not trusted. */
    @Synchronized
    fun discard(context: Context, token: String) {
        val tokens = tokens(context)
        if (token in tokens) store(context, tokens - token)
    }

    /** No token is expected anymore: the user stopped the server. */
    @Synchronized
    fun forget() {
        ShizukuSettings.getState()?.edit(commit = true) {
            remove(KEY_TOKENS)
            remove(KEY_BOOT)
        }
    }

    /** The server answered with [token]: the starts before that one are over. */
    @Synchronized
    private fun verified(context: Context, token: String) {
        val tokens = tokens(context)
        val index = tokens.indexOf(token)
        if (index > 0) store(context, tokens.drop(index))
    }

    /**
     * The command for a root shell, with a new token. Given by `echo`, a builtin of the shell,
     * through a pipe: it is never the argument of a process.
     */
    fun rootCommand(context: Context): String =
        "echo ${create(context)} | ${Starter.internalCommand} $STARTER_FLAG"

    /** A start over ADB: the command for adbd, and the token, which its stdin is given. */
    class AdbStart(val command: String, val token: String) {
        val stdin: ByteArray get() = "$token\n".toByteArray(Charsets.US_ASCII)
    }

    /** A start over ADB, with a new token. */
    fun adbStart(context: Context): AdbStart =
        AdbStart("${Starter.internalCommand} $STARTER_FLAG", create(context))

    /** Asks the server for its answer to a new challenge. Off the main thread. */
    fun verify(context: Context): Verification {
        val tokens = tokens(context)
        // None is known also when a start under way had its only token discarded.
        if (tokens.isEmpty() && ShizukuSettings.getState()?.getInt(KEY_BOOT, -2) != bootCount(context)) {
            return Verification.NOT_STARTED_HERE
        }
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val answer = try {
            challenge(nonce)
        } catch (e: Throwable) {
            null
        } ?: return Verification.MISMATCH
        val match = tokens.firstOrNull { MessageDigest.isEqual(answer, hmac(it, nonce)) }
            ?: return Verification.MISMATCH
        verified(context, match)
        return Verification.VERIFIED
    }

    private fun hmac(token: String, nonce: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(token.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
            doFinal(nonce)
        }

    private fun challenge(nonce: ByteArray): ByteArray? {
        val binder = Shizuku.getBinder() ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            data.writeByteArray(nonce)
            if (!binder.transact(TRANSACTION_ANSWER_CHALLENGE, data, reply, 0)) return null
            reply.readException()
            reply.createByteArray()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
