package moe.shizuku.manager.game

import android.content.Context
import androidx.annotation.StringRes

/** One selectable value of a tweak. The label is already localised. */
data class TweakValue(val id: String, val label: CharSequence)

/** Result of a capability probe. A reason is mandatory when unsupported. */
data class SupportResult(val supported: Boolean, val reason: String? = null)

/** Result of a write, with a human readable message on failure. */
data class TweakResult(val success: Boolean, val message: String? = null) {
    companion object {
        fun ok() = TweakResult(true, null)
        fun fail(message: String?) = TweakResult(false, message)
    }
}

/**
 * Contract of a per-game tweak.
 *
 * The UI is generated from this interface, so a new tweak only needs:
 *  1. a class implementing [Tweak],
 *  2. one line in [TweakRegistry].
 *
 * [isSupported] must perform a real capability probe on the device — a tweak that
 * cannot verify itself is reported as unsupported instead of pretending to work.
 */
interface Tweak {

    val id: String

    @get:StringRes
    val labelRes: Int

    /** Values valid on this device. Must be cheap; called when the screen binds. */
    fun values(context: Context): List<TweakValue>

    /** Value id used when the tweak is not set. */
    val defaultValueId: String

    /** Some tweaks only take effect after the game is restarted. */
    val requiresGameRestart: Boolean

    fun isSupported(context: Context): SupportResult

    /** Current value id, or null when the value cannot be read. */
    fun read(context: Context): String?

    /** Writes [valueId]; null means "restore the default". */
    fun write(context: Context, valueId: String?): TweakResult

    /** Optional footnote shown under the row (e.g. which key is written). */
    fun footnote(context: Context): CharSequence? = null

    /**
     * Optional action for tweaks that need a user grant (Do not disturb access).
     * Returns null when there is nothing to do.
     */
    fun actionLabel(context: Context): CharSequence? = null

    fun runAction(context: Context): Boolean = false

    fun label(context: Context): String = context.getString(labelRes)

    fun currentLabel(context: Context): CharSequence {
        val current = read(context)
        val value = values(context).firstOrNull { it.id == current }
            ?: values(context).firstOrNull { it.id == defaultValueId }
        return value?.label ?: ""
    }
}
