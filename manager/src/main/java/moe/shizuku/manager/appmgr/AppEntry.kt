package moe.shizuku.manager.appmgr

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.annotation.StringRes
import moe.shizuku.manager.R

/** Enabled state as reported by PackageManager, rendered as a badge in the list. */
enum class AppStatus(@StringRes val labelRes: Int) {
    ENABLED(R.string.appmgr_status_enabled),
    DISABLED(R.string.appmgr_status_disabled),
    FROZEN(R.string.appmgr_status_frozen)
}

/** One installed application, as shown in the app manager. */
data class AppEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val isSystem: Boolean,
    val status: AppStatus,
    val versionName: String?,
    val lastUsed: Long,
    val sizeBytes: Long?,
    val icon: android.graphics.drawable.Drawable?,
    val enabledSetting: Int
) {
    val isEnabled: Boolean
        get() = status == AppStatus.ENABLED

    fun matches(query: String): Boolean {
        if (query.isEmpty()) {
            return true
        }
        return label.contains(query, true) || packageName.contains(query, true)
    }

    companion object {

        fun from(context: android.content.Context, info: ApplicationInfo): AppEntry {
            val packageManager = context.packageManager
            val enabledSetting = try {
                packageManager.getApplicationEnabledSetting(info.packageName)
            } catch (t: Throwable) {
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            }
            val status = when (enabledSetting) {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> AppStatus.DISABLED
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> AppStatus.FROZEN
                else -> AppStatus.ENABLED
            }
            val label = try {
                packageManager.getApplicationLabel(info).toString()
            } catch (t: Throwable) {
                info.packageName
            }
            val versionName = try {
                packageManager.getPackageInfo(info.packageName, 0).versionName
            } catch (t: Throwable) {
                null
            }
            val icon = try {
                info.loadIcon(packageManager)
            } catch (t: Throwable) {
                null
            }
            return AppEntry(
                packageName = info.packageName,
                label = label,
                uid = info.uid,
                isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                status = status,
                versionName = versionName,
                lastUsed = 0L,
                sizeBytes = null,
                icon = icon,
                enabledSetting = enabledSetting
            )
        }
    }
}
