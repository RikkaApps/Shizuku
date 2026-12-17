package moe.shizuku.manager.settingdb

import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import moe.shizuku.manager.R
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SettingsRow

/**
 * Flat list of settings entries. Rows are [SettingsRow] so the density and
 * separators match the rest of the design system.
 */
class SettingsEntryAdapter(
    private val onClick: (SettingsEntry) -> Unit,
    private val onLongClick: (SettingsEntry) -> Unit
) : RecyclerView.Adapter<SettingsEntryAdapter.Holder>() {

    private val items = ArrayList<SettingsEntry>()

    fun submit(entries: List<SettingsEntry>) {
        items.clear()
        items.addAll(entries)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val row = SettingsRow(parent.context)
        row.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        return Holder(row)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class Holder(private val row: SettingsRow) : RecyclerView.ViewHolder(row) {

        fun bind(entry: SettingsEntry) {
            val context = row.context
            row.setTitle(entry.key)
            row.setTitleFont(IosFont.SUBHEAD)
            row.setSubtitle(entry.value ?: context.getString(R.string.settingdb_value_unset))
            row.setSubtitleMonospace(true)
            row.setValueFont(IosFont.CAPTION)
            row.setValue(context.getString(entry.type.labelRes))
            row.setShowChevron(true)
            if (DangerousKeys.isDangerous(entry.key)) {
                row.setTitleColor(R.color.ios_orange)
            } else {
                row.setTitleColor(R.color.ios_label_primary)
            }
            row.setOnRowClickListener { onClick(entry) }
            row.setOnLongClickListener {
                onLongClick(entry)
                true
            }
        }
    }
}
