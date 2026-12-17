package moe.shizuku.manager.game.tweak

import android.content.Context
import moe.shizuku.manager.R
import moe.shizuku.manager.core.ShizukuShell
import moe.shizuku.manager.game.SupportResult
import moe.shizuku.manager.game.Tweak
import moe.shizuku.manager.game.TweakResult
import moe.shizuku.manager.game.TweakValue
import rikka.shizuku.ShizukuSystemProperties

/**
 * Force 4x MSAA.
 *
 * Uses the public `ShizukuSystemProperties` API (no shell) to write
 * `debug.egl.force_msaa`, the property read by the graphics stack when an app creates
 * its EGL context. Capability is proven by writing the current value back and reading
 * it again: if the property is not readable the tweak is unsupported.
 */
class MsaaTweak : Tweak {

    override val id: String = "msaa"

    override val labelRes: Int = R.string.game_tweak_msaa

    override val defaultValueId: String = VALUE_OFF

    override val requiresGameRestart: Boolean = true

    override fun values(context: Context): List<TweakValue> = listOf(
        TweakValue(VALUE_OFF, context.getString(R.string.game_tweak_off)),
        TweakValue(VALUE_ON, context.getString(R.string.game_tweak_msaa_on))
    )

    override fun isSupported(context: Context): SupportResult {
        if (!ShizukuShell.isAvailable()) {
            return SupportResult(false, context.getString(R.string.ios_shizuku_not_running))
        }
        return try {
            val current = ShizukuSystemProperties.get(KEY)
            // probe: write back what is there, then read it again
            ShizukuSystemProperties.set(KEY, current ?: "0")
            val probe = ShizukuSystemProperties.get(KEY)
            if (probe == null) {
                SupportResult(false, context.getString(R.string.ios_not_supported))
            } else {
                SupportResult(true)
            }
        } catch (t: Throwable) {
            SupportResult(false, t.message ?: t.javaClass.simpleName)
        }
    }

    override fun footnote(context: Context): CharSequence =
        context.getString(R.string.game_tweak_msaa_footnote)

    override fun read(context: Context): String? = try {
        if (ShizukuSystemProperties.get(KEY) == "1") VALUE_ON else VALUE_OFF
    } catch (t: Throwable) {
        null
    }

    override fun write(context: Context, valueId: String?): TweakResult {
        val enabled = valueId == VALUE_ON
        return try {
            ShizukuSystemProperties.set(KEY, if (enabled) "1" else "0")
            val readBack = ShizukuSystemProperties.get(KEY)
            val expected = if (enabled) "1" else "0"
            if (readBack == expected) {
                TweakResult.ok()
            } else {
                TweakResult.fail(
                    context.getString(R.string.settingdb_edit_write_verified_failed)
                )
            }
        } catch (t: Throwable) {
            TweakResult.fail(t.message ?: t.javaClass.simpleName)
        }
    }

    private companion object {
        const val KEY = "debug.egl.force_msaa"
        const val VALUE_OFF = "off"
        const val VALUE_ON = "on"
    }
}
