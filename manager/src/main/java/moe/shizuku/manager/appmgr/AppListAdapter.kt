package moe.shizuku.manager.appmgr

import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import moe.shizuku.manager.R
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SettingsRow
import moe.shizuku.manager.design.Tokens

enum class AppSort { NAME, SIZE, LAST_USED }

sealed class AppListItem {
    data class Header(val title: String) : AppListItem()
    data class Row(val entry: AppEntry) : AppListItem()
}

/**
 * Flat list with section headers (active apps / disabled apps) and multi-select.
 * Rows are [SettingsRow]s so icons, density and separators match the design system.
 */
class AppListAdapter(
    private val onClick: (AppEntry) -> Unit,
    private val onLongClick: (AppEntry) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = ArrayList<AppListItem>()
    private val selected = LinkedHashSet<String>()

    var selectionMode: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            if (!value) {
                selected.clear()
            }
            notifyDataSetChanged()
        }

    fun submit(newItems: List<AppListItem>) {
        items.clear()
        items.addAll(newItems)
        notifyDataSetChanged()
    }

    fun selectedPackages(): Set<String> = LinkedHashSet(selected)

    fun selectionCount(): Int = selected.size

    fun toggleSelection(entry: AppEntry) {
        if (!selected.remove(entry.packageName)) {
            selected.add(entry.packageName)
        }
        notifyDataSetChanged()
    }

    fun clearSelection() {
        selected.clear()
        selectionMode = false
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is AppListItem.Header -> TYPE_HEADER
        is AppListItem.Row -> TYPE_ROW
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == TYPE_HEADER) {
            val context = parent.context
            val header = TextView(context)
            Tokens.applyFont(header, IosFont.FOOTNOTE, R.color.ios_label_secondary)
            header.letterSpacing = 0.03f
            header.gravity = Gravity.START
            val horizontal = Tokens.dimen(context, R.dimen.ios_page_margin)
            header.setPadding(
                horizontal,
                Tokens.dimen(context, R.dimen.ios_space_4),
                horizontal,
                Tokens.dimen(context, R.dimen.ios_space_2)
            )
            header.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            HeaderHolder(header)
        } else {
            val row = SettingsRow(parent.context)
            row.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            RowHolder(row)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is AppListItem.Header -> (holder as HeaderHolder).bind(item.title)
            is AppListItem.Row -> (holder as RowHolder).bind(item.entry)
        }
    }

    override fun getItemCount(): Int = items.size

    private class HeaderHolder(private val textView: TextView) : RecyclerView.ViewHolder(textView) {
        fun bind(title: String) {
            textView.text = title.uppercase()
        }
    }

    private inner class RowHolder(private val row: SettingsRow) : RecyclerView.ViewHolder(row) {

        fun bind(entry: AppEntry) {
            val context = row.context
            row.setIconDrawable(entry.icon)
            row.setTitle(entry.label)
            row.setTitleFont(IosFont.SUBHEAD)

            val subtitle = StringBuilder(entry.packageName)
            if (entry.status != AppStatus.ENABLED) {
                subtitle.append(" · ").append(context.getString(entry.status.labelRes))
            }
            row.setSubtitle(subtitle.toString())
            row.setSubtitleMonospace(true)

            row.setValueFont(IosFont.FOOTNOTE)
            row.setValue(
                entry.sizeBytes?.let { Formatter.formatShortFileSize(context, it) }
                    ?: context.getString(R.string.appmgr_size_unknown)
            )
            row.setShowChevron(!selectionMode)
            row.setHighlighted(selectionMode && selected.contains(entry.packageName))

            row.setOnRowClickListener {
                if (selectionMode) {
                    toggleSelection(entry)
                } else {
                    onClick.invoke(entry)
                }
            }
            row.setOnLongClickListener {
                onLongClick.invoke(entry)
                true
            }
        }
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_ROW = 1
    }
}
