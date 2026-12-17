package moe.shizuku.manager.appmgr

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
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
import moe.shizuku.manager.design.SearchBar
import moe.shizuku.manager.design.SegmentedControl
import moe.shizuku.manager.design.SeparatorDecoration
import moe.shizuku.manager.design.SettingsRow
import moe.shizuku.manager.design.Tokens
import moe.shizuku.manager.starter.StarterActivity
import rikka.shizuku.Shizuku

/**
 * App manager: list, search, sort, per-app and batch privileged actions.
 * Destructive actions always go through an iOS style confirmation sheet that shows
 * the package name.
 */
class AppManagerActivity : IosActivity() {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var repository: AppManagerRepository
    private lateinit var adapter: AppListAdapter

    private lateinit var gateBanner: BannerView
    private lateinit var usageBanner: BannerView
    private lateinit var messageBanner: BannerView
    private lateinit var searchBar: SearchBar
    private lateinit var sortControl: SegmentedControl
    private lateinit var systemRow: SettingsRow
    private lateinit var summaryView: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyState: EmptyStateView
    private lateinit var progress: ProgressBar
    private lateinit var batchBar: BatchActionBar

    private var apps: List<AppEntry> = emptyList()
    private var query = ""
    private var includeSystem = false
    private var sort = AppSort.NAME

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshGate()
        loadApps()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        repository = AppManagerRepository(this)
        adapter = AppListAdapter({ entry -> onAppClicked(entry) }, { entry -> enterSelection(entry) })
        ShizukuGate.addPermissionListener(permissionListener)

        if (savedInstanceState != null) {
            sort = AppSort.valueOf(savedInstanceState.getString(STATE_SORT) ?: AppSort.NAME.name)
            includeSystem = savedInstanceState.getBoolean(STATE_SYSTEM, false)
        }

        scaffold.setLargeTitle(getString(R.string.appmgr_title))
        val refresh = scaffold.navBar.createActionButton(
            R.drawable.ic_ios_refresh,
            getString(R.string.ios_retry)
        )
        refresh.setOnClickListener {
            repository.clearSizeCache()
            loadApps()
        }
        scaffold.navBar.setRightView(refresh)
        scaffold.setPage(buildPage())
        scaffold.setBottomBar(batchBar)

        sortControl.setSelected(sort.ordinal)
        systemRow.setShowSwitch(true, includeSystem) { checked ->
            includeSystem = checked
            loadApps()
        }
        refreshGate()
        loadApps()
    }

    override fun onResume() {
        super.onResume()
        refreshGate()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SORT, sort.name)
        outState.putBoolean(STATE_SYSTEM, includeSystem)
    }

    override fun onDestroy() {
        super.onDestroy()
        ShizukuGate.removePermissionListener(permissionListener)
        ioScope.cancel()
    }

    // ---------------------------------------------------------------- page

    private fun buildPage(): View {
        val page = LinearLayout(this)
        page.orientation = LinearLayout.VERTICAL

        gateBanner = BannerView(this)
        usageBanner = BannerView(this)
        messageBanner = BannerView(this)
        page.addView(gateBanner, pageParams())
        page.addView(usageBanner, pageParams())
        page.addView(messageBanner, pageParams())

        searchBar = SearchBar(this)
        searchBar.setHint(getString(R.string.appmgr_search_hint))
        searchBar.setOnQueryChangedListener { value ->
            query = value
            applyFilterAndSort()
        }
        page.addView(searchBar, pageParams(top = 8, bottom = 8))

        sortControl = SegmentedControl(this)
        sortControl.setItems(
            listOf(
                getString(R.string.appmgr_sort_name),
                getString(R.string.appmgr_sort_size),
                getString(R.string.appmgr_sort_last_used)
            )
        )
        sortControl.onSelectedListener = { index ->
            sort = AppSort.values().getOrElse(index) { AppSort.NAME }
            refreshUsageBanner()
            applyFilterAndSort()
        }
        page.addView(sortControl, pageParams(bottom = 8))

        val systemGroup = InsetGroupedList(this)
        systemRow = SettingsRow(this)
        systemRow.setTitle(getString(R.string.appmgr_show_system))
        systemRow.setTitleFont(IosFont.SUBHEAD)
        systemGroup.addRow(systemRow)
        page.addView(systemGroup, pageParams())

        summaryView = TextView(this)
        Tokens.applyFont(summaryView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        val horizontal = Tokens.dimen(this, R.dimen.ios_page_margin)
        summaryView.setPadding(horizontal, Tokens.dimen(this, R.dimen.ios_space_2), horizontal, 0)
        page.addView(summaryView)

        val content = FrameLayout(this)
        content.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )

        recyclerView = RecyclerView(this)
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter
        recyclerView.clipToPadding = false
        recyclerView.setPadding(0, 0, 0, Tokens.dp(this, 72f))
        recyclerView.addItemDecoration(SeparatorDecoration())
        content.addView(recyclerView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        emptyState = EmptyStateView(this)
        content.addView(emptyState, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER })

        progress = ProgressBar(this)
        progress.visibility = View.GONE
        content.addView(progress, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.CENTER })

        page.addView(content)

        batchBar = BatchActionBar(this)
        batchBar.onForceStop = { confirmBatch(AppAction.FORCE_STOP) }
        batchBar.onDisable = { confirmBatch(AppAction.DISABLE) }
        batchBar.onClearCache = { confirmBatch(AppAction.CLEAR_CACHE) }
        batchBar.onClearSelection = {
            adapter.clearSelection()
            updateBatchBar()
        }

        return page
    }

    private fun pageParams(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        val horizontal = Tokens.dimen(this, R.dimen.ios_page_margin)
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = horizontal
            marginEnd = horizontal
            topMargin = Tokens.dp(this@AppManagerActivity, top.toFloat())
            bottomMargin = Tokens.dp(this@AppManagerActivity, bottom.toFloat())
        }
    }

    // ---------------------------------------------------------------- gate

    private fun refreshGate() {
        val state = ShizukuGate.state(this)
        GateUi.show(this, gateBanner, state) { action ->
            when (action) {
                GateAction.GRANT_PERMISSION -> ShizukuGate.requestPermission(REQUEST_PERMISSION)
                GateAction.START_SERVICE ->
                    startActivity(Intent(this, StarterActivity::class.java))
            }
        }
        sortControl.isEnabled = state.isReady
        searchBar.textField.isEnabled = state.isReady
        if (!state.isReady) {
            apps = emptyList()
            adapter.submit(emptyList())
            summaryView.text = ""
            emptyState.show(
                R.drawable.ic_ios_apps,
                state.describe(this),
                getString(R.string.gate_explanation)
            )
        }
    }

    private fun refreshUsageBanner() {
        if (sort != AppSort.LAST_USED) {
            usageBanner.hide()
            return
        }
        if (ShizukuGate.hasUsageStatsAccess(this)) {
            usageBanner.hide()
            return
        }
        usageBanner.show(
            BannerSeverity.INFO,
            getString(R.string.game_usage_access_title),
            getString(R.string.game_usage_access_message),
            getString(R.string.game_usage_access_action)
        ) { grantUsageAccess() }
    }

    private fun grantUsageAccess() {
        ioScope.launch {
            val result = repository.grantUsageAccess()
            val granted = ShizukuGate.hasUsageStatsAccess(this@AppManagerActivity)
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
                    loadApps()
                } else {
                    messageBanner.showTransient(
                        BannerSeverity.ERROR,
                        null,
                        getString(R.string.settingdb_grant_failed, result.errorMessage())
                    )
                }
                refreshUsageBanner()
            }
        }
    }

    // ---------------------------------------------------------------- data

    private fun loadApps() {
        if (!ShizukuGate.state(this).isReady) {
            refreshGate()
            return
        }
        progress.visibility = View.VISIBLE
        emptyState.hide()

        ioScope.launch {
            val sizes = repository.loadSizes()
            val loaded = repository.loadApps(includeSystem).map { entry ->
                entry.copy(sizeBytes = sizes[entry.packageName])
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                progress.visibility = View.GONE
                apps = loaded
                refreshUsageBanner()
                applyFilterAndSort()
            }
        }
    }

    private fun comparator(): Comparator<AppEntry> = when (sort) {
        AppSort.NAME -> Comparator { first, second ->
            first.label.compareTo(second.label, true)
        }
        AppSort.SIZE -> Comparator { first, second ->
            (second.sizeBytes ?: 0L).compareTo(first.sizeBytes ?: 0L)
        }
        AppSort.LAST_USED -> Comparator { first, second ->
            second.lastUsed.compareTo(first.lastUsed)
        }
    }

    private fun applyFilterAndSort() {
        val filtered = apps.filter { it.matches(query) }.sortedWith(comparator())
        val active = filtered.filter { it.status == AppStatus.ENABLED }
        val inactive = filtered.filter { it.status != AppStatus.ENABLED }

        val items = ArrayList<AppListItem>()
        items.add(AppListItem.Header(getString(R.string.appmgr_section_user)))
        for (entry in active) {
            items.add(AppListItem.Row(entry))
        }
        if (inactive.isNotEmpty()) {
            items.add(AppListItem.Header(getString(R.string.appmgr_section_disabled)))
            for (entry in inactive) {
                items.add(AppListItem.Row(entry))
            }
        }
        adapter.submit(items)

        summaryView.text = getString(R.string.appmgr_apps_count, filtered.size)
        if (filtered.isEmpty()) {
            emptyState.show(
                R.drawable.ic_ios_apps,
                getString(R.string.appmgr_empty),
                getString(R.string.settingdb_empty_hint)
            )
        } else {
            emptyState.hide()
        }
    }

    // ---------------------------------------------------------------- selection

    private fun enterSelection(entry: AppEntry) {
        adapter.selectionMode = true
        adapter.toggleSelection(entry)
        updateBatchBar()
    }

    private fun updateBatchBar() {
        val count = adapter.selectionCount()
        batchBar.setCount(count)
        if (count == 0) {
            adapter.selectionMode = false
        }
    }

    // ---------------------------------------------------------------- actions

    private fun onAppClicked(entry: AppEntry) {
        if (adapter.selectionMode) {
            adapter.toggleSelection(entry)
            updateBatchBar()
            return
        }
        AppActionSheet(this, entry) { action -> handleAction(entry, action) }.show()
    }

    private fun handleAction(entry: AppEntry, action: AppAction) {
        when (action) {
            AppAction.APP_INFO -> repository.openAppInfo(entry)
            AppAction.BACKUP -> backup(entry)
            AppAction.FORCE_STOP, AppAction.ENABLE -> runSingle(entry, action)
            AppAction.CLEAR_CACHE -> runSingle(entry, action)
            AppAction.DISABLE, AppAction.UNINSTALL, AppAction.CLEAR_DATA, AppAction.REVOKE ->
                confirmSingle(entry, action)
        }
    }

    private fun actionLabel(action: AppAction): String = when (action) {
        AppAction.FORCE_STOP -> getString(R.string.appmgr_action_force_stop)
        AppAction.DISABLE -> getString(R.string.appmgr_action_disable)
        AppAction.ENABLE -> getString(R.string.appmgr_action_enable)
        AppAction.UNINSTALL -> getString(R.string.appmgr_action_uninstall)
        AppAction.CLEAR_DATA -> getString(R.string.appmgr_action_clear_data)
        AppAction.CLEAR_CACHE -> getString(R.string.appmgr_action_clear_cache)
        AppAction.REVOKE -> getString(R.string.appmgr_action_revoke)
        AppAction.BACKUP -> getString(R.string.appmgr_action_backup)
        AppAction.APP_INFO -> getString(R.string.appmgr_action_app_info)
    }

    private fun confirmSingle(entry: AppEntry, action: AppAction) {
        val destructive = action == AppAction.UNINSTALL ||
            action == AppAction.CLEAR_DATA ||
            action == AppAction.DISABLE ||
            action == AppAction.REVOKE
        val message = getString(
            R.string.appmgr_confirm_message,
            actionLabel(action),
            entry.packageName
        ) + if (destructive) "\n\n" + getString(R.string.appmgr_confirm_irreversible) else ""

        ConfirmSheet.show(
            this,
            getString(R.string.appmgr_confirm_title),
            message,
            actionLabel(action),
            destructive = destructive
        ) { runSingle(entry, action) }
    }

    private fun confirmBatch(action: AppAction) {
        val packages = adapter.selectedPackages()
        if (packages.isEmpty()) {
            return
        }
        val label = actionLabel(action)
        ConfirmSheet.show(
            this,
            getString(R.string.appmgr_confirm_title),
            getString(R.string.appmgr_confirm_message, label, packages.joinToString("\n")),
            label,
            destructive = action != AppAction.FORCE_STOP
        ) { runBatch(packages, action) }
    }

    private fun runSingle(entry: AppEntry, action: AppAction) {
        ioScope.launch {
            val outcome = execute(entry, action)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                report(entry, action, outcome)
                loadApps()
            }
        }
    }

    private fun runBatch(packages: Set<String>, action: AppAction) {
        ioScope.launch {
            var success = 0
            var failure = 0
            var firstError: String? = null
            for (entry in apps) {
                if (!packages.contains(entry.packageName)) {
                    continue
                }
                val outcome = execute(entry, action)
                if (outcome.success) {
                    success++
                } else {
                    failure++
                    if (firstError == null) {
                        firstError = outcome.message
                    }
                }
            }
            val summary = getString(R.string.appmgr_batch_summary, success, failure)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                adapter.clearSelection()
                updateBatchBar()
                if (failure == 0) {
                    messageBanner.showTransient(
                        BannerSeverity.SUCCESS,
                        null,
                        getString(R.string.appmgr_result_ok, actionLabel(action))
                    )
                } else {
                    messageBanner.showTransient(
                        BannerSeverity.ERROR,
                        null,
                        getString(
                            R.string.appmgr_result_failed,
                            summary,
                            firstError ?: getString(R.string.ios_error_generic)
                        )
                    )
                }
                loadApps()
            }
        }
    }

    private fun execute(entry: AppEntry, action: AppAction): AppManagerRepository.Outcome {
        return when (action) {
            AppAction.FORCE_STOP -> repository.forceStop(entry)
            AppAction.DISABLE -> repository.setEnabled(entry, false)
            AppAction.ENABLE -> repository.setEnabled(entry, true)
            AppAction.UNINSTALL -> repository.uninstallForUser(entry)
            AppAction.CLEAR_DATA -> repository.clearData(entry)
            AppAction.REVOKE -> repository.revokePermissions(entry)
            AppAction.CLEAR_CACHE -> {
                val result = repository.clearCache(entry)
                when (result.result) {
                    AppManagerRepository.CacheClearResult.CLEARED ->
                        AppManagerRepository.Outcome.ok()
                    AppManagerRepository.CacheClearResult.UNSUPPORTED ->
                        AppManagerRepository.Outcome.fail(getString(R.string.appmgr_cache_unsupported))
                    AppManagerRepository.CacheClearResult.FAILED ->
                        AppManagerRepository.Outcome.fail(
                            result.message ?: getString(R.string.ios_error_generic)
                        )
                }
            }
            AppAction.BACKUP, AppAction.APP_INFO -> AppManagerRepository.Outcome.ok()
        }
    }

    private fun report(
        entry: AppEntry,
        action: AppAction,
        outcome: AppManagerRepository.Outcome
    ) {
        if (outcome.success) {
            messageBanner.showTransient(
                BannerSeverity.SUCCESS,
                null,
                getString(R.string.appmgr_result_ok, actionLabel(action))
            )
        } else {
            messageBanner.showTransient(
                BannerSeverity.ERROR,
                null,
                getString(
                    R.string.appmgr_result_failed,
                    actionLabel(action),
                    outcome.message ?: getString(R.string.ios_error_generic)
                )
            )
        }
    }

    private fun backup(entry: AppEntry) {
        ioScope.launch {
            val outcome = repository.backupApk(entry)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                if (outcome.success) {
                    messageBanner.show(
                        BannerSeverity.SUCCESS,
                        null,
                        getString(R.string.appmgr_backup_ok, outcome.message.orEmpty())
                    )
                } else {
                    messageBanner.showTransient(
                        BannerSeverity.ERROR,
                        null,
                        outcome.message ?: getString(R.string.ios_error_generic)
                    )
                }
            }
        }
    }

    companion object {
        private const val REQUEST_PERMISSION = 4201
        private const val STATE_SORT = "appmgr_sort"
        private const val STATE_SYSTEM = "appmgr_system"
    }
}
