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
 * which processes of the same uid can read; the starter hands it to the server on a pipe. The
 * server answers a challenge with it, and only the manager may ask.
 */
object StartToken {

    private const val KEY_TOKEN = "start_token"
    private const val KEY_BOOT = "start_token_boot"

    /** Must match the server's `BINDER_TRANSACTION_answerChallenge`. */
    private const val TRANSACTION_ANSWER_CHALLENGE = 10002

    private const val STARTER_FLAG = "--token-stdin"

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

    /** A new token for a start about to be made, kept as this boot's. */
    fun create(context: Context): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it) }
        ShizukuSettings.getPreferences()?.edit(commit = true) {
            putString(KEY_TOKEN, token)
            putInt(KEY_BOOT, bootCount(context))
        }
        return token
    }

    /** The token is no longer expected: the user stopped the server. */
    fun forget() {
        ShizukuSettings.getPreferences()?.edit(commit = true) {
            remove(KEY_TOKEN)
            remove(KEY_BOOT)
        }
    }

    /**
     * The command for a root shell, with a new token. Given by `echo`, a builtin of the shell,
     * through a pipe: it is never the argument of a process.
     */
    fun rootCommand(context: Context): String =
        "echo ${create(context)} | ${Starter.internalCommand} $STARTER_FLAG"

    /** The command for adbd, and what to write to its stdin, with a new token. */
    fun adbCommand(context: Context): Pair<String, ByteArray> =
        "${Starter.internalCommand} $STARTER_FLAG" to "${create(context)}\n".toByteArray(Charsets.US_ASCII)

    private fun currentToken(context: Context): String? {
        val prefs = ShizukuSettings.getPreferences() ?: return null
        if (prefs.getInt(KEY_BOOT, -2) != bootCount(context)) return null
        return prefs.getString(KEY_TOKEN, null)
    }

    /** Asks the server for its answer to a new challenge. Off the main thread. */
    fun verify(context: Context): Verification {
        val token = currentToken(context) ?: return Verification.NOT_STARTED_HERE
        val nonce = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val answer = try {
            challenge(nonce)
        } catch (e: Throwable) {
            null
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        val expected = mac.doFinal(nonce)
        return if (answer != null && MessageDigest.isEqual(answer, expected)) {
            Verification.VERIFIED
        } else {
            Verification.MISMATCH
        }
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
