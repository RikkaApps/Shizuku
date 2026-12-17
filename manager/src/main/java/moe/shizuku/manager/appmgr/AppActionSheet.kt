package moe.shizuku.manager.appmgr

import android.content.Context
import moe.shizuku.manager.R
import moe.shizuku.manager.design.IosBottomSheet

/** Actions offered for one package. */
enum class AppAction {
    FORCE_STOP,
    DISABLE,
    ENABLE,
    UNINSTALL,
    CLEAR_DATA,
    CLEAR_CACHE,
    REVOKE,
    BACKUP,
    APP_INFO
}

/**
 * iOS style action sheet for a single app. The sheet only reports the chosen
 * action; confirmation (for destructive ones) and execution happen in the activity
 * so that the package name is always visible in the confirmation message.
 */
class AppActionSheet(
    context: Context,
    entry: AppEntry,
    onAction: (AppAction) -> Unit
) : IosBottomSheet(context) {

    init {
        setTitleText(entry.label)
        setMessageText(entry.packageName)

        addAction(context.getString(R.string.appmgr_action_force_stop)) {
            onAction.invoke(AppAction.FORCE_STOP)
        }
        if (entry.isEnabled) {
            addAction(context.getString(R.string.appmgr_action_disable)) {
                onAction.invoke(AppAction.DISABLE)
            }
        } else {
            addAction(context.getString(R.string.appmgr_action_enable)) {
                onAction.invoke(AppAction.ENABLE)
            }
        }
        addAction(context.getString(R.string.appmgr_action_clear_cache)) {
            onAction.invoke(AppAction.CLEAR_CACHE)
        }
        addAction(context.getString(R.string.appmgr_action_revoke)) {
            onAction.invoke(AppAction.REVOKE)
        }
        addAction(context.getString(R.string.appmgr_action_backup)) {
            onAction.invoke(AppAction.BACKUP)
        }
        addAction(context.getString(R.string.appmgr_action_app_info)) {
            onAction.invoke(AppAction.APP_INFO)
        }
        addAction(context.getString(R.string.appmgr_action_clear_data), destructive = true) {
            onAction.invoke(AppAction.CLEAR_DATA)
        }
        addAction(context.getString(R.string.appmgr_action_uninstall), destructive = true) {
            onAction.invoke(AppAction.UNINSTALL)
        }
        addAction(context.getString(R.string.ios_cancel)) { }
    }
}
