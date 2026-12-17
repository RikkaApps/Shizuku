package moe.shizuku.manager.game

import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.core.GateAction
import moe.shizuku.manager.core.GateUi
import moe.shizuku.manager.core.ShizukuGate
import moe.shizuku.manager.design.BannerSeverity
import moe.shizuku.manager.design.BannerView
import moe.shizuku.manager.design.ConfirmSheet
import moe.shizuku.manager.design.InsetGroupedList
import moe.shizuku.manager.design.IosActivity
import moe.shizuku.manager.design.IosBottomSheet
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SettingsRow
import moe.shizuku.manager.design.Tokens
import moe.shizuku.manager.starter.StarterActivity

/**
 * Profile editor. The tweak rows are generated from [TweakRegistry], so adding a tweak
 * never requires touching this screen.
 */
class GameProfileEditActivity : IosActivity() {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var store: GameProfileStore
    private lateinit var tweaks: List<Tweak>

    private lateinit var gateBanner: BannerView
    private lateinit var messageBanner: BannerView
    private lateinit var profileGroup: InsetGroupedList
    private lateinit var tweakGroup: InsetGroupedList
    private lateinit var footnoteView: TextView

    private var packageName: String = ""
    private var profile: GameProfile? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        packageName = intent?.getStringExtra(EXTRA_PACKAGE).orEmpty()
        if (packageName.isEmpty()) {
            finish()
            return
        }

        store = GameProfileStore(this)
        tweaks = TweakRegistry.all(this)

        scaffold.setLargeTitle(getString(R.string.game_profile_title))
        scaffold.setPage(buildPage())
        refreshGate()
        loadProfile()
    }

    override fun onResume() {
        super.onResume()
        refreshGate()
        loadProfile()
    }

    override fun onDestroy() {
        super.onDestroy()
        ioScope.cancel()
    }

    // ---------------------------------------------------------------- page

    private fun buildPage(): android.view.View {
        val scroll = ScrollView(this)
        val page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL

        gateBanner = BannerView(this)
        messageBanner = BannerView(this)
        page.addView(gateBanner, pageParams())
        page.addView(messageBanner, pageParams())

        profileGroup = InsetGroupedList(this)
        page.addView(profileGroup, pageParams())

        tweakGroup = InsetGroupedList(this)
        tweakGroup.setHeader(getString(R.string.game_tweaks_title))
        page.addView(tweakGroup, pageParams())

        footnoteView = TextView(this)
        Tokens.applyFont(footnoteView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        footnoteView.text = getString(R.string.game_footnote)
        val horizontal = Tokens.dimen(this, R.dimen.ios_page_margin)
        footnoteView.setPadding(
            horizontal,
            Tokens.dimen(this, R.dimen.ios_space_2),
            horizontal,
            Tokens.dimen(this, R.dimen.ios_space_6)
        )
        page.addView(footnoteView)

        scroll.addView(page)
        return scroll
    }

    private fun pageParams(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        val horizontal = Tokens.dimen(this, R.dimen.ios_page_margin)
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = horizontal
            marginEnd = horizontal
            topMargin = Tokens.dp(this@GameProfileEditActivity, top.toFloat())
            bottomMargin = Tokens.dp(this@GameProfileEditActivity, bottom.toFloat())
        }
    }

    // ---------------------------------------------------------------- state

    private fun refreshGate() {
        val state = ShizukuGate.state(this)
        GateUi.show(this, gateBanner, state) { action ->
            when (action) {
                GateAction.GRANT_PERMISSION -> ShizukuGate.requestPermission(REQUEST_PERMISSION)
                GateAction.START_SERVICE ->
                    startActivity(Intent(this, StarterActivity::class.java))
            }
        }
    }

    private fun loadProfile() {
        ioScope.launch {
            val loaded = store.find(packageName)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                if (loaded == null) {
                    finish()
                    return@withContext
                }
                profile = loaded
                scaffold.setNavTitle(loaded.label)
                render()
            }
        }
    }

    private fun render() {
        val current = profile ?: return
        renderProfileRows(current)
        renderTweakRows(current)
    }

    private fun renderProfileRows(current: GameProfile) {
        profileGroup.clearRows()

        val enabledRow = SettingsRow(this)
        enabledRow.setIcon(R.drawable.ic_ios_gamepad, R.color.ios_indigo)
        enabledRow.setTitle(getString(R.string.game_profile_enabled))
        enabledRow.setShowSwitch(true, current.enabled) { checked ->
            ioScope.launch {
                store.setEnabled(current.packageName, checked)
                withContext(Dispatchers.Main) { loadProfile() }
            }
        }
        profileGroup.addRow(enabledRow)

        val revertRow = SettingsRow(this)
        revertRow.setIcon(R.drawable.ic_ios_undo, R.color.ios_teal)
        revertRow.setTitle(getString(R.string.game_profile_revert))
        revertRow.setShowSwitch(true, current.revertOnExit) { checked ->
            ioScope.launch {
                store.setRevertOnExit(current.packageName, checked)
                withContext(Dispatchers.Main) { loadProfile() }
            }
        }
        profileGroup.addRow(revertRow)

        val deleteRow = SettingsRow(this)
        deleteRow.setIcon(R.drawable.ic_ios_trash, R.color.ios_destructive)
        deleteRow.setTitle(getString(R.string.game_delete))
        deleteRow.setTitleColor(R.color.ios_destructive)
        deleteRow.setSubtitle(current.packageName)
        deleteRow.setSubtitleMonospace(true)
        deleteRow.setOnRowClickListener {
            ConfirmSheet.show(
                this,
                getString(R.string.game_delete),
                getString(R.string.game_delete_confirm, current.label),
                getString(R.string.game_delete)
            ) {
                ioScope.launch {
                    store.delete(current.packageName)
                    withContext(Dispatchers.Main) {
                        finish()
                    }
                }
            }
        }
        profileGroup.addRow(deleteRow)
    }

    private fun renderTweakRows(current: GameProfile) {
        tweakGroup.clearRows()

        for (tweak in tweaks) {
            val row = SettingsRow(this)
            row.setTitle(tweak.label(this))
            row.setTitleFont(IosFont.SUBHEAD)
            row.setIcon(iconFor(tweak.id), colorFor(tweak.id))

            val support = tweak.isSupported(this)
            val footnote = tweak.footnote(this)
            val selectedValueId = current.valueFor(tweak.id)
            val selectedLabel = tweak.values(this).firstOrNull { it.id == selectedValueId }?.label

            if (!support.supported) {
                val action = tweak.actionLabel(this)
                if (action != null) {
                    row.setSubtitle(support.reason)
                    row.setValueFont(IosFont.FOOTNOTE)
                    row.setValue(action)
                    row.setValueColor(R.color.ios_accent)
                    row.setOnRowClickListener {
                        tweak.runAction(this)
                    }
                } else {
                    row.setRowEnabled(
                        false,
                        getString(R.string.game_not_supported_reason, support.reason.orEmpty())
                    )
                }
            } else {
                val subtitle = StringBuilder()
                if (footnote != null) {
                    subtitle.append(footnote)
                }
                if (selectedValueId != null && tweak.requiresGameRestart) {
                    if (subtitle.isNotEmpty()) {
                        subtitle.append(" · ")
                    }
                    subtitle.append(getString(R.string.game_requires_restart))
                }
                val subtitleText = subtitle.toString()
                row.setSubtitle(if (subtitleText.isEmpty()) null else subtitleText)
                row.setValueFont(IosFont.FOOTNOTE)
                row.setValue(selectedLabel ?: tweak.currentLabel(this))
                row.setShowChevron(true)
                row.setOnRowClickListener { openValueSheet(tweak, current) }
            }

            tweakGroup.addRow(row)
        }
    }

    private fun openValueSheet(tweak: Tweak, current: GameProfile) {
        val sheet = IosBottomSheet(this)
        sheet.setTitleText(tweak.label(this))
        tweak.footnote(this)?.let { sheet.setMessageText(it) }

        val group = sheet.addGroup()
        val selectedId = current.valueFor(tweak.id)
        for (value in tweak.values(this)) {
            val row = SettingsRow(this)
            row.setTitle(value.label)
            row.setTitleFont(IosFont.SUBHEAD)
            row.setShowChevron(false)
            row.setValueFont(IosFont.FOOTNOTE)
            if (value.id == selectedId) {
                row.setValueColor(R.color.ios_accent)
                row.setValue(ACTION_SELECTED_MARK)
                row.setHighlighted(true)
            }
            row.setOnRowClickListener {
                sheet.dismiss()
                saveValue(tweak, value.id, current)
            }
            group.addRow(row)
        }

        val revertRow = SettingsRow(this)
        revertRow.setTitle(getString(R.string.game_profile_revert))
        revertRow.setTitleFont(IosFont.SUBHEAD)
        revertRow.setShowSwitch(true, current.revertFor(tweak.id)) { checked ->
            saveValue(tweak, selectedId ?: tweak.defaultValueId, current, checked)
        }
        group.addRow(revertRow)

        sheet.addAction(getString(R.string.ios_close)) { }
        sheet.show()
    }

    private fun saveValue(
        tweak: Tweak,
        valueId: String,
        current: GameProfile,
        revert: Boolean? = null
    ) {
        val revertFlag = revert ?: current.revertFor(tweak.id)
        ioScope.launch {
            store.setValue(current.packageName, tweak.id, valueId, revertFlag)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                loadProfile()
                messageBanner.showTransient(
                    BannerSeverity.SUCCESS,
                    null,
                    getString(R.string.settingdb_edit_write_ok)
                )
            }
        }
    }

    private fun iconFor(tweakId: String): Int = when (tweakId) {
        "touch_speed" -> R.drawable.ic_ios_tune
        "refresh_rate" -> R.drawable.ic_ios_refresh
        "msaa" -> R.drawable.ic_ios_apps
        "dnd" -> R.drawable.ic_outline_notifications_active_24
        else -> R.drawable.ic_ios_gamepad
    }

    private fun colorFor(tweakId: String): Int = when (tweakId) {
        "touch_speed" -> R.color.ios_teal
        "refresh_rate" -> R.color.ios_indigo
        "msaa" -> R.color.ios_purple
        "dnd" -> R.color.ios_orange
        else -> R.color.ios_gray
    }

    companion object {
        const val EXTRA_PACKAGE = "moe.shizuku.manager.extra.GAME_PACKAGE"
        private const val REQUEST_PERMISSION = 4302
        private const val ACTION_SELECTED_MARK = "✓"
    }
}
