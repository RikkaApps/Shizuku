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
 * Vendor performance mode.
 *
 * Only vendors that already expose a performance property are supported: the tweak
 * probes the candidate properties for an existing value and writes 1 / 0 back to the
 * one that exists. When nothing is found the row is reported as unsupported instead of
 * writing a property that no component reads (DECISIONS.md D8).
 */
class PerformanceModeTweak : Tweak {

    override val id: String = "performance_mode"

    override val labelRes: Int = R.string.game_tweak_perf

    override val defaultValueId: String = VALUE_OFF

    override val requiresGameRestart: Boolean = false

    private var resolvedProperty: String? = null
    private var resolved = false

    override fun values(context: Context): List<TweakValue> = listOf(
        TweakValue(VALUE_OFF, context.getString(R.string.game_tweak_perf_off)),
        TweakValue(VALUE_ON, context.getString(R.string.game_tweak_perf_on))
    )

    override fun isSupported(context: Context): SupportResult {
        if (!ShizukuShell.isAvailable()) {
            return SupportResult(false, context.getString(R.string.ios_shizuku_not_running))
        }
        val property = resolveProperty()
        return if (property == null) {
            SupportResult(false, context.getString(R.string.ios_not_supported))
        } else {
            SupportResult(true)
        }
    }

    override fun footnote(context: Context): CharSequence? {
        val property = resolveProperty() ?: return null
        return context.getString(R.string.game_tweak_perf_footnote, property)
    }

    override fun read(context: Context): String? {
        val property = resolveProperty() ?: return null
        return try {
            val value = ShizukuSystemProperties.get(property)
            if (value == "1") VALUE_ON else VALUE_OFF
        } catch (t: Throwable) {
            null
        }
    }

    override fun write(context: Context, valueId: String?): TweakResult {
        val property = resolveProperty()
            ?: return TweakResult.fail(context.getString(R.string.ios_not_supported))
        val target = if (valueId == VALUE_ON) "1" else "0"
        return try {
            ShizukuSystemProperties.set(property, target)
            val readBack = ShizukuSystemProperties.get(property)
            if (readBack == target) {
                TweakResult.ok()
            } else {
                TweakResult.fail(context.getString(R.string.settingdb_edit_write_verified_failed))
            }
        } catch (t: Throwable) {
            TweakResult.fail(t.message ?: t.javaClass.simpleName)
        }
    }

    private fun resolveProperty(): String? {
        if (resolved) {
            return resolvedProperty
        }
        resolved = true
        resolvedProperty = try {
            CANDIDATE_PROPERTIES.firstOrNull { property ->
                val value = ShizukuSystemProperties.get(property)
                !value.isNullOrEmpty()
            }
        } catch (t: Throwable) {
            null
        }
        return resolvedProperty
    }

    private companion object {
        const val VALUE_OFF = "off"
        const val VALUE_ON = "on"

        /**
         * Performance properties that vendors actually ship. A property is used only when
         * it already has a value, so we never invent a key on unsupported devices.
         */
        val CANDIDATE_PROPERTIES = listOf(
            "persist.vendor.power.perfmode",
            "persist.vendor.perf.mode",
            "persist.sys.perf_mode",
            "vendor.perf.mode",
            "persist.vendor.power.profile"
        )
    }
}
