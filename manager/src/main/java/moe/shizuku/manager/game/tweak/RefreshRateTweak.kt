package moe.shizuku.manager.game.tweak

import android.content.Context
import android.os.Build
import android.view.WindowManager
import kotlin.math.roundToInt
import moe.shizuku.manager.R
import moe.shizuku.manager.game.SupportResult
import moe.shizuku.manager.game.Tweak
import moe.shizuku.manager.game.TweakResult
import moe.shizuku.manager.game.TweakValue
import moe.shizuku.manager.settingdb.SettingsRepository
import moe.shizuku.manager.settingdb.SettingsTable

/**
 * Refresh rate.
 *
 * Implemented with the framework settings `peak_refresh_rate` and `min_refresh_rate`
 * (Android 11+): they are read by DisplayManager/SurfaceFlinger and affect the whole
 * session without recreating the display, which a per-app `Display.Mode` switch
 * cannot do for a game that is already running.
 *
 * The selectable rates are exactly the rates reported by `Display.getSupportedModes()`,
 * so a device without a 144Hz mode never offers 144Hz.
 */
class RefreshRateTweak(private val settings: SettingsRepository) : Tweak {

    override val id: String = "refresh_rate"

    override val labelRes: Int = R.string.game_tweak_refresh_rate

    override val defaultValueId: String = VALUE_AUTO

    override val requiresGameRestart: Boolean = false

    override fun values(context: Context): List<TweakValue> {
        val result = ArrayList<TweakValue>()
        result.add(TweakValue(VALUE_AUTO, context.getString(R.string.game_tweak_refresh_auto)))
        for (rate in supportedRates(context)) {
            result.add(
                TweakValue(
                    rate.toString(),
                    context.getString(R.string.game_tweak_refresh_rate_value, rate)
                )
            )
        }
        return result
    }

    override fun isSupported(context: Context): SupportResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return SupportResult(false, "peak_refresh_rate requires Android 11")
        }
        val rates = supportedRates(context)
        return if (rates.isEmpty()) {
            SupportResult(false, context.getString(R.string.ios_not_supported))
        } else {
            SupportResult(true)
        }
    }

    override fun footnote(context: Context): CharSequence =
        context.getString(R.string.game_tweak_refresh_footnote)

    override fun read(context: Context): String? {
        val peak = settings.readValue(SettingsTable.SYSTEM, KEY_PEAK) ?: return VALUE_AUTO
        val rate = peak.toFloatOrNull()?.roundToInt() ?: return VALUE_AUTO
        return rate.toString()
    }

    override fun write(context: Context, valueId: String?): TweakResult {
        if (valueId == null || valueId == VALUE_AUTO) {
            val peak = settings.deleteKey(SettingsTable.SYSTEM, KEY_PEAK)
            val min = settings.deleteKey(SettingsTable.SYSTEM, KEY_MIN)
            return if (peak.success && min.success) {
                TweakResult.ok()
            } else {
                TweakResult.fail(peak.message ?: min.message)
            }
        }

        val rate = valueId.toFloatOrNull()
            ?: return TweakResult.fail("Invalid refresh rate")
        if (!supportedRates(context).contains(rate.roundToInt())) {
            return TweakResult.fail(context.getString(R.string.ios_not_supported))
        }

        val value = rate.toString()
        val peak = settings.writeKey(SettingsTable.SYSTEM, KEY_PEAK, value)
        val min = settings.writeKey(SettingsTable.SYSTEM, KEY_MIN, value)
        if (!peak.success || !min.success) {
            return TweakResult.fail(peak.message ?: min.message)
        }
        // verify by reading back through the same path
        val readBack = settings.readValue(SettingsTable.SYSTEM, KEY_PEAK)
        return if (readBack != null && readBack.toFloatOrNull()?.roundToInt() == rate.roundToInt()) {
            TweakResult.ok()
        } else {
            TweakResult.fail(context.getString(R.string.settingdb_edit_write_verified_failed))
        }
    }

    private fun supportedRates(context: Context): List<Int> {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return emptyList()
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay ?: return emptyList()
        val rates = try {
            display.supportedModes ?: return emptyList()
        } catch (t: Throwable) {
            return emptyList()
        }
        return rates
            .map { it.refreshRate.roundToInt() }
            .filter { it >= 30 }
            .distinct()
            .sorted()
    }

    private companion object {
        const val VALUE_AUTO = "auto"
        const val KEY_PEAK = "peak_refresh_rate"
        const val KEY_MIN = "min_refresh_rate"
    }
}
