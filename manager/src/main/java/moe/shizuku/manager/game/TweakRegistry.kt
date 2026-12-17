package moe.shizuku.manager.game

import android.content.Context
import moe.shizuku.manager.game.tweak.DndTweak
import moe.shizuku.manager.game.tweak.MsaaTweak
import moe.shizuku.manager.game.tweak.PerformanceModeTweak
import moe.shizuku.manager.game.tweak.RefreshRateTweak
import moe.shizuku.manager.game.tweak.TouchSpeedTweak
import moe.shizuku.manager.settingdb.SettingsRepository

/**
 * Single place that knows the available tweaks. Adding a tweak here is enough for
 * it to appear in the profile editor and to be applied by the watcher service.
 */
object TweakRegistry {

    fun all(context: Context): List<Tweak> {
        val repository = SettingsRepository(context.applicationContext)
        return listOf(
            TouchSpeedTweak(repository),
            RefreshRateTweak(repository),
            MsaaTweak(),
            DndTweak(context.applicationContext),
            PerformanceModeTweak()
        )
    }

    /** Tweaks are stateless enough to be recreated per use; kept for symmetry. */
    fun find(context: Context, id: String): Tweak? = all(context).firstOrNull { it.id == id }
}
