package moe.shizuku.manager.home

import android.content.Intent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import moe.shizuku.manager.R
import moe.shizuku.manager.appmgr.AppManagerActivity
import moe.shizuku.manager.databinding.HomeItemContainerBinding
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SettingsRow
import moe.shizuku.manager.design.Tokens
import moe.shizuku.manager.game.GameProfilesActivity
import moe.shizuku.manager.model.ServiceStatus
import moe.shizuku.manager.settingdb.SettingsDbActivity
import rikka.recyclerview.BaseViewHolder
import rikka.recyclerview.BaseViewHolder.Creator

/**
 * Home card with the entry points of the three new features.
 *
 * The rows are [SettingsRow]s from the design system; they are disabled with an
 * explicit reason while the Shizuku service is not running, instead of failing later.
 */
class ToolsViewHolder(private val binding: HomeItemContainerBinding) :
    BaseViewHolder<ServiceStatus>(binding.root) {

    companion object {

        val CREATOR = Creator<ServiceStatus> { inflater: LayoutInflater, parent: ViewGroup? ->
            val outer = HomeItemContainerBinding.inflate(inflater, parent, false)
            buildContent(inflater, outer)
            ToolsViewHolder(outer)
        }

        private fun buildContent(inflater: LayoutInflater, outer: HomeItemContainerBinding) {
            val context = inflater.context
            val card = outer.root
            card.setContentPadding(0, 0, 0, 0)
            card.setCardBackgroundColor(Tokens.color(context, R.color.ios_bg_card))
            card.radius = Tokens.dimenF(context, R.dimen.ios_radius_card)

            val column = LinearLayout(context)
            column.orientation = LinearLayout.VERTICAL

            val title = TextView(context)
            Tokens.applyFont(title, IosFont.HEADLINE, R.color.ios_label_primary)
            val horizontal = Tokens.dimen(context, R.dimen.ios_space_4)
            title.setPadding(
                horizontal,
                Tokens.dimen(context, R.dimen.ios_space_3),
                horizontal,
                Tokens.dimen(context, R.dimen.ios_space_1)
            )
            title.text = context.getString(R.string.tools_title)
            column.addView(title, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))

            column.addView(createRow(context, R.drawable.ic_ios_tune, R.color.ios_teal,
                R.string.tools_settings_db, R.string.tools_settings_db_summary, SettingsDbActivity::class.java))
            column.addView(createRow(context, R.drawable.ic_ios_apps, R.color.ios_indigo,
                R.string.tools_app_manager, R.string.tools_app_manager_summary, AppManagerActivity::class.java))
            column.addView(createRow(context, R.drawable.ic_ios_gamepad, R.color.ios_purple,
                R.string.tools_game_tweaks, R.string.tools_game_tweaks_summary, GameProfilesActivity::class.java))

            card.addView(column, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        private fun createRow(
            context: android.content.Context,
            iconRes: Int,
            colorRes: Int,
            titleRes: Int,
            summaryRes: Int,
            activity: Class<*>
        ): SettingsRow {
            val row = SettingsRow(context)
            row.setIcon(iconRes, colorRes)
            row.setTitle(context.getString(titleRes))
            row.setSubtitle(context.getString(summaryRes))
            row.setShowChevron(true)
            row.tag = activity
            return row
        }
    }

    override fun onBind() {
        val running = data.isRunning
        val column = (binding.root.getChildAt(0) as? LinearLayout) ?: return
        for (index in 0 until column.childCount) {
            val child = column.getChildAt(index)
            if (child !is SettingsRow) {
                continue
            }
            val target = child.tag as? Class<*>
            child.setRowEnabled(
                running,
                if (running) null else itemView.context.getString(R.string.ios_shizuku_not_running)
            )
            child.setOnRowClickListener(
                if (!running || target == null) {
                    null
                } else {
                    {
                        itemView.context.startActivity(Intent(itemView.context, target))
                    }
                }
            )
        }
    }
}
