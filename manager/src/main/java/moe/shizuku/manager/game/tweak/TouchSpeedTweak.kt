package moe.shizuku.manager.game.tweak

import android.content.Context
import moe.shizuku.manager.R
import moe.shizuku.manager.game.SupportResult
import moe.shizuku.manager.game.Tweak
import moe.shizuku.manager.game.TweakResult
import moe.shizuku.manager.game.TweakValue
import moe.shizuku.manager.settingdb.SettingsTable
import moe.shizuku.manager.settingdb.SettingsRepository

/**
 * Touch response (2x / 4x / 6x).
 *
 * There is no AOSP key for a touch multiplier, so this tweak only works on ROMs that
 * already define one of the candidate keys. The key is resolved by looking at what
 * `settings list system` actually reports — if none of the candidates exists the
 * tweak reports "not supported" and nothing is ever written (DECISIONS.md D8).
 */
class TouchSpeedTweak(private val settings: SettingsRepository) : Tweak {

    private var resolvedKey: String? = null
    private var resolved = false

    override val id: String = "touch_speed"

    override val labelRes: Int = R.string.game_tweak_touch_speed

    override val defaultValueId: String = VALUE_OFF

    override val requiresGameRestart: Boolean = false

    override fun values(context: Context): List<TweakValue> = listOf(
        TweakValue(VALUE_OFF, context.getString(R.string.game_tweak_touch_off)),
        TweakValue("2", context.getString(R.string.game_tweak_touch_2x)),
        TweakValue("4", context.getString(R.string.game_tweak_touch_4x)),
        TweakValue("6", context.getString(R.string.game_tweak_touch_6x))
    )

    override fun isSupported(context: Context): SupportResult {
        val key = resolveKey(context)
        return if (key == null) {
            SupportResult(false, context.getString(R.string.ios_not_supported))
        } else {
            SupportResult(true)
        }
    }

    override fun footnote(context: Context): CharSequence? {
        val key = resolveKey(context) ?: return null
        return context.getString(R.string.game_tweak_touch_speed_footnote, key)
    }

    override fun read(context: Context): String? {
        val key = resolveKey(context) ?: return null
        val value = settings.readValue(SettingsTable.SYSTEM, key) ?: return VALUE_OFF
        return if (value in listOf("2", "4", "6")) value else VALUE_OFF
    }

    override fun write(context: Context, valueId: String?): TweakResult {
        val key = resolveKey(context)
            ?: return TweakResult.fail(context.getString(R.string.ios_not_supported))

        if (valueId == null || valueId == VALUE_OFF) {
            val result = settings.deleteKey(SettingsTable.SYSTEM, key)
            return if (result.success) {
                TweakResult.ok()
            } else {
                TweakResult.fail(result.message)
            }
        }

        val result = settings.writeKey(SettingsTable.SYSTEM, key, valueId)
        return if (result.success) {
            TweakResult.ok()
        } else {
            TweakResult.fail(result.message)
        }
    }

    /** The key must already exist on this ROM; that is the capability check. */
    private fun resolveKey(context: Context): String? {
        if (resolved) {
            return resolvedKey
        }
        resolved = true
        resolvedKey = try {
            val entries = settings.read(SettingsTable.SYSTEM).entries
            CANDIDATE_KEYS.firstOrNull { candidate -> entries.any { it.key == candidate } }
        } catch (t: Throwable) {
            null
        }
        return resolvedKey
    }

    private companion object {
        const val VALUE_OFF = "off"

        /**
         * Keys found on real devices / vendor ROMs. Nothing is invented here: a key is
         * only used when the settings provider already contains it.
         */
        val CANDIDATE_KEYS = listOf(
            "pointer_speed",
            "touch_sensitivity",
            "touch_speed",
            "touch.pressure_scale"
        )
    }
}
