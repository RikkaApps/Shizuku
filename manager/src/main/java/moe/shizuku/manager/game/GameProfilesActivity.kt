package moe.shizuku.manager.game

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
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
import moe.shizuku.manager.design.EmptyStateView
import moe.shizuku.manager.design.InsetGroupedList
import moe.shizuku.manager.design.IosActivity
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SettingsRow
import moe.shizuku.manager.design.Tokens
import moe.shizuku.manager.starter.StarterActivity
import rikka.shizuku.Shizuku

/**
 * List of per-game profiles plus the watcher switch and the usage-access gate.
 */
class GameProfilesActivity : IosActivity() {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var store: GameProfileStore
    private lateinit var detector: GameDetector

    private lateinit var gateBanner: BannerView
    private lateinit var usageBanner: BannerView
    private lateinit var messageBanner: BannerView
    private lateinit var watcherRow: SettingsRow
    private lateinit var addRow: SettingsRow
    private lateinit var profileList: InsetGroupedList
    private lateinit var footnoteView: TextView
    private lateinit var emptyState: EmptyStateView

    private var profiles: List<GameProfile> = emptyList()

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshGate()
        loadProfiles()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        store = GameProfileStore(this)
        detector = GameDetector(this)
        ShizukuGate.addPermissionListener(permissionListener)

        scaffold.setLargeTitle(getString(R.string.game_title))
        scaffold.setPage(buildPage())
        refreshGate()
        loadProfiles()
    }

    override fun onResume() {
        super.onResume()
        refreshGate()
        syncWatcherRow()
        loadProfiles()
    }

    override fun onDestroy() {
        super.onDestroy()
        ShizukuGate.removePermissionListener(permissionListener)
        ioScope.cancel()
    }

    // ---------------------------------------------------------------- page

    private fun buildPage(): View {
        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL

        val scroll = android.widget.ScrollView(this)
        val page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL

        gateBanner = BannerView(this)
        usageBanner = BannerView(this)
        messageBanner = BannerView(this)
        page.addView(gateBanner, pageParams())
        page.addView(usageBanner, pageParams())
        page.addView(messageBanner, pageParams())

        val watcherGroup = InsetGroupedList(this)
        watcherRow = SettingsRow(this)
        watcherRow.setIcon(R.drawable.ic_ios_shield, R.color.ios_teal)
        watcherRow.setTitle(getString(R.string.game_watcher_title))
        watcherRow.setSubtitle(getString(R.string.game_watcher_running))
        watcherRow.setShowSwitch(true, GameWatcherService.running) { checked ->
            if (checked) {
                startWatcher()
            } else {
                GameWatcherService.stop(this)
                syncWatcherRow()
            }
        }
        watcherGroup.addRow(watcherRow)
        page.addView(watcherGroup, pageParams())

        val addGroup = InsetGroupedList(this)
        addRow = SettingsRow(this)
        addRow.setIcon(R.drawable.ic_ios_gamepad, R.color.ios_indigo)
        addRow.setTitle(getString(R.string.game_add))
        addRow.setShowChevron(true)
        addRow.setOnRowClickListener { showAppPicker() }
        addGroup.addRow(addRow)
        page.addView(addGroup, pageParams(top = 8))

        footnoteView = TextView(this)
        Tokens.applyFont(footnoteView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        footnoteView.text = getString(R.string.game_footnote)
        val horizontal = Tokens.dimen(this, R.dimen.ios_page_margin)
        footnoteView.setPadding(
            horizontal,
            Tokens.dimen(this, R.dimen.ios_space_2),
            horizontal,
            Tokens.dimen(this, R.dimen.ios_space_2)
        )
        page.addView(footnoteView)

        val sectionHeader = TextView(this)
        Tokens.applyFont(sectionHeader, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        sectionHeader.letterSpacing = 0.03f
        sectionHeader.text = getString(R.string.game_title).uppercase()
        sectionHeader.setPadding(
            horizontal,
            Tokens.dimen(this, R.dimen.ios_space_4),
            horizontal,
            Tokens.dimen(this, R.dimen.ios_space_2)
        )
        page.addView(sectionHeader)

        profileList = InsetGroupedList(this)
        page.addView(profileList, pageParams())

        emptyState = EmptyStateView(this)
        emptyState.show(
            R.drawable.ic_ios_gamepad,
            getString(R.string.game_empty),
            getString(R.string.game_empty_hint)
        )
        page.addView(emptyState, pageParams(top = 16))

        scroll.addView(page)
        container.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.MATCH_PARENT
        ))
        return container
    }

    private fun pageParams(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        val horizontal = Tokens.dimen(this, R.dimen.ios_page_margin)
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = horizontal
            marginEnd = horizontal
            topMargin = Tokens.dp(this@GameProfilesActivity, top.toFloat())
            bottomMargin = Tokens.dp(this@GameProfilesActivity, bottom.toFloat())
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
        if (detector.hasUsageAccess()) {
            usageBanner.hide()
        } else {
            usageBanner.show(
                BannerSeverity.INFO,
                getString(R.string.game_usage_access_title),
                getString(R.string.game_usage_access_message),
                getString(R.string.game_usage_access_action)
            ) { grantUsageAccess() }
        }
    }

    private fun grantUsageAccess() {
        ioScope.launch {
            detector.grantUsageAccess()
            val granted = detector.hasUsageAccess()
            withContext(Dispatchers.Main) {
                if (isFinishing) {
                    return@withContext
                }
                if (granted) {
                    messageBanner.showTransient(
                        BannerSeverity.SUCCESS,
                        null,
                        getString(R.string.settingdb_grant_ok)
                    )
                } else {
                    messageBanner.showTransient(
                        BannerSeverity.ERROR,
                        null,
                        getString(R.string.game_usage_access_message)
                    )
                }
                refreshGate()
            }
        }
    }

    private fun syncWatcherRow() {
        watcherRow.setShowSwitch(true, GameWatcherService.running) { checked ->
            if (checked) {
                startWatcher()
            } else {
                GameWatcherService.stop(this)
                syncWatcherRow()
            }
        }
        watcherRow.setSubtitle(
            getString(
                if (GameWatcherService.running) R.string.game_watcher_running
                else R.string.game_watcher_paused
            )
        )
    }

    private fun startWatcher() {
        if (!detector.hasUsageAccess()) {
            messageBanner.showTransient(
                BannerSeverity.WARNING,
                getString(R.string.game_usage_access_title),
                getString(R.string.game_usage_access_message)
            )
            syncWatcherRow()
            return
        }
        GameWatcherService.start(this)
        messageBanner.showTransient(
            BannerSeverity.SUCCESS,
            null,
            getString(R.string.game_watcher_running)
        )
        watcherRow.postDelayed({ syncWatcherRow() }, 500L)
    }

    private fun loadProfiles() {
        ioScope.launch {
            val loaded = store.list()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                profiles = loaded
                renderProfiles()
            }
        }
    }

    private fun renderProfiles() {
        profileList.clearRows()
        if (profiles.isEmpty()) {
            emptyState.visibility = View.VISIBLE
            return
        }
        emptyState.visibility = View.GONE

        for (profile in profiles) {
            val row = SettingsRow(this)
            row.setIcon(R.drawable.ic_ios_gamepad, R.color.ios_purple)
            row.setTitle(profile.label)
            row.setSubtitle(profile.packageName)
            row.setSubtitleMonospace(true)
            row.setValueFont(IosFont.FOOTNOTE)
            row.setValue(
                if (profile.enabled) {
                    getString(R.string.appmgr_status_enabled)
                } else {
                    getString(R.string.appmgr_status_disabled)
                }
            )
            row.setShowChevron(true)
            row.setOnRowClickListener { openProfile(profile.packageName) }
            row.setOnLongClickListener {
                ConfirmSheet.show(
                    this,
                    getString(R.string.game_delete),
                    getString(R.string.game_delete_confirm, profile.label),
                    getString(R.string.game_delete)
                ) {
                    ioScope.launch {
                        store.delete(profile.packageName)
                        withContext(Dispatchers.Main) { loadProfiles() }
                    }
                }
                true
            }
            profileList.addRow(row)
        }
    }

    private fun showAppPicker() {
        GameAppPickerSheet(this) { packageName, label ->
            ioScope.launch {
                store.add(packageName, label)
                withContext(Dispatchers.Main) {
                    loadProfiles()
                    openProfile(packageName)
                }
            }
        }.show()
    }

    private fun openProfile(packageName: String) {
        startActivity(
            Intent(this, GameProfileEditActivity::class.java)
                .putExtra(GameProfileEditActivity.EXTRA_PACKAGE, packageName)
        )
    }

    companion object {
        private const val REQUEST_PERMISSION = 4301
    }
}
