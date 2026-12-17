package moe.shizuku.manager.game.tweak

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import moe.shizuku.manager.R
import moe.shizuku.manager.game.SupportResult
import moe.shizuku.manager.game.Tweak
import moe.shizuku.manager.game.TweakResult
import moe.shizuku.manager.game.TweakValue

/**
 * Do not disturb while the game runs.
 *
 * Uses NotificationManager.setInterruptionFilter, which requires the "Do not disturb
 * access" policy. That grant cannot be given through Shizuku (it is a user consent
 * toggle), so the row exposes an action that opens the system screen and the tweak
 * reports unsupported until the access is granted.
 */
class DndTweak(private val context: Context) : Tweak {

    override val id: String = "dnd"

    override val labelRes: Int = R.string.game_tweak_dnd

    override val defaultValueId: String = VALUE_OFF

    override val requiresGameRestart: Boolean = false

    private val notificationManager: NotificationManager?
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    override fun values(context: Context): List<TweakValue> = listOf(
        TweakValue(VALUE_OFF, context.getString(R.string.game_tweak_off)),
        TweakValue(VALUE_ON, context.getString(R.string.game_tweak_on))
    )

    private fun hasAccess(): Boolean {
        val manager = notificationManager ?: return false
        return try {
            manager.isNotificationPolicyAccessGranted
        } catch (t: Throwable) {
            false
        }
    }

    override fun isSupported(context: Context): SupportResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return SupportResult(false, context.getString(R.string.ios_not_supported))
        }
        if (!hasAccess()) {
            return SupportResult(false, context.getString(R.string.game_tweak_dnd_grant))
        }
        return SupportResult(true)
    }

    override fun footnote(context: Context): CharSequence =
        context.getString(R.string.game_tweak_dnd_footnote)

    override fun actionLabel(context: Context): CharSequence? =
        if (hasAccess()) null else context.getString(R.string.game_tweak_dnd_grant)

    override fun runAction(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (t: Throwable) {
            false
        }
    }

    override fun read(context: Context): String? {
        val manager = notificationManager ?: return null
        return try {
            if (manager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE) {
                VALUE_ON
            } else {
                VALUE_OFF
            }
        } catch (t: Throwable) {
            null
        }
    }

    override fun write(context: Context, valueId: String?): TweakResult {
        val manager = notificationManager ?: return TweakResult.fail("Notification manager unavailable")
        if (!hasAccess()) {
            return TweakResult.fail(context.getString(R.string.game_tweak_dnd_grant))
        }
        return try {
            val filter = if (valueId == VALUE_ON) {
                NotificationManager.INTERRUPTION_FILTER_NONE
            } else {
                NotificationManager.INTERRUPTION_FILTER_ALL
            }
            manager.setInterruptionFilter(filter)
            TweakResult.ok()
        } catch (t: Throwable) {
            TweakResult.fail(t.message ?: t.javaClass.simpleName)
        }
    }

    private companion object {
        const val VALUE_OFF = "off"
        const val VALUE_ON = "on"
    }
}
