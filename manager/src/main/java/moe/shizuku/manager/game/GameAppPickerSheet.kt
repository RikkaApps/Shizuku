package moe.shizuku.manager.game

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import moe.shizuku.manager.R
import moe.shizuku.manager.design.InsetGroupedList
import moe.shizuku.manager.design.IosBottomSheet
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SearchBar
import moe.shizuku.manager.design.SettingsRow
import moe.shizuku.manager.design.Tokens

/**
 * Picker for the game to profile: every app with a launcher activity, filtered by the
 * search field. Rows are listed in a bounded container (no nested scrolling inside the
 * sheet's ScrollView) — the search keeps the list short.
 */
class GameAppPickerSheet(
    context: Context,
    private val onPicked: (packageName: String, label: String) -> Unit
) : IosBottomSheet(context) {

    private val searchBar = SearchBar(context)
    private val listContainer = LinearLayout(context)
    private val emptyView = android.widget.TextView(context)

    private val apps: List<Pair<String, String>> = loadLaunchableApps(context)

    init {
        setTitleText(context.getString(R.string.game_pick_title))

        searchBar.setHint(context.getString(R.string.game_pick_search_hint))
        searchBar.setOnQueryChangedListener { query -> render(query) }
        content.addView(searchBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = Tokens.dimen(context, R.dimen.ios_space_4)
            marginEnd = Tokens.dimen(context, R.dimen.ios_space_4)
        })

        listContainer.orientation = LinearLayout.VERTICAL
        content.addView(listContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_2)
        })

        Tokens.applyFont(emptyView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        emptyView.gravity = Gravity.CENTER
        emptyView.text = context.getString(R.string.game_pick_empty)
        emptyView.visibility = View.GONE
        content.addView(emptyView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = Tokens.dimen(context, R.dimen.ios_space_4)
        })

        addAction(context.getString(R.string.ios_cancel)) { }

        render("")
    }

    private fun render(query: String) {
        listContainer.removeAllViews()

        val filtered = apps.filter { (packageName, label) ->
            query.isEmpty() || label.contains(query, true) || packageName.contains(query, true)
        }
        emptyView.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE

        val group = InsetGroupedList(context)
        for ((packageName, label) in filtered.take(MAX_ROWS)) {
            val row = SettingsRow(context)
            row.setTitle(label)
            row.setTitleFont(IosFont.SUBHEAD)
            row.setSubtitle(packageName)
            row.setSubtitleMonospace(true)
            row.setShowChevron(true)
            row.setOnRowClickListener {
                dismiss()
                onPicked.invoke(packageName, label)
            }
            group.addRow(row)
        }
        listContainer.addView(group, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    private fun loadLaunchableApps(context: Context): List<Pair<String, String>> {
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolved = try {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (t: Throwable) {
            emptyList()
        }
        val result = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        for (info in resolved) {
            val activityInfo = info.activityInfo ?: continue
            val packageName = activityInfo.packageName ?: continue
            if (packageName == context.packageName || !seen.add(packageName)) {
                continue
            }
            val label = try {
                info.loadLabel(packageManager).toString()
            } catch (t: Throwable) {
                packageName
            }
            result.add(packageName to label)
        }
        result.sortBy { it.second.lowercase() }
        return result
    }

    private companion object {
        const val MAX_ROWS = 40
    }
}
