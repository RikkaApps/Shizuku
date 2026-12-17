package moe.shizuku.manager.settingdb

import android.content.Context
import moe.shizuku.manager.R
import moe.shizuku.manager.data.SettingsChange
import moe.shizuku.manager.design.IosBottomSheet
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SettingsRow

/**
 * Local change history with one-tap undo.
 */
class SettingsHistorySheet(
    context: Context,
    changes: List<SettingsChange>,
    private val onUndo: (SettingsChange) -> Unit,
    private val onClear: () -> Unit
) : IosBottomSheet(context) {

    init {
        setTitleText(context.getString(R.string.settingdb_history_title))

        if (changes.isEmpty()) {
            setMessageText(context.getString(R.string.settingdb_history_empty))
        }

        if (changes.isNotEmpty()) {
            val group = addGroup()
            for (change in changes) {
                val row = SettingsRow(context)
                row.setTitle(
                    context.getString(R.string.settingdb_history_item, change.tableName, change.key)
                )
                row.setTitleFont(IosFont.SUBHEAD)
                row.setSubtitleMonospace(true)
                row.setSubtitle(
                    context.getString(
                        R.string.settingdb_history_values,
                        change.oldValue ?: context.getString(R.string.settingdb_value_unset),
                        change.newValue ?: context.getString(R.string.settingdb_value_unset)
                    )
                )
                row.setValueFont(IosFont.SUBHEAD)
                row.setValue(context.getString(R.string.ios_undo))
                row.setValueColor(R.color.ios_accent)
                row.setOnRowClickListener {
                    dismiss()
                    onUndo.invoke(change)
                }
                group.addRow(row)
            }
        }

        if (changes.isNotEmpty()) {
            addAction(context.getString(R.string.settingdb_history_clear), destructive = true) {
                onClear.invoke()
            }
        }
        addAction(context.getString(R.string.ios_close)) { }
    }
}
