package moe.shizuku.manager.settingdb

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import moe.shizuku.manager.data.SettingsChange
import moe.shizuku.manager.data.SettingsHistoryStore
import moe.shizuku.manager.design.BannerSeverity
import moe.shizuku.manager.design.BannerView
import moe.shizuku.manager.design.EmptyStateView
import moe.shizuku.manager.design.IosActivity
import moe.shizuku.manager.design.IosBottomSheet
import moe.shizuku.manager.design.IosFont
import moe.shizuku.manager.design.SearchBar
import moe.shizuku.manager.design.SegmentedControl
import moe.shizuku.manager.design.SeparatorDecoration
import moe.shizuku.manager.design.Tokens
import moe.shizuku.manager.starter.StarterActivity
import rikka.shizuku.Shizuku

/**
 * Settings database editor (SetEdit style) for the `system`, `secure` and `global`
 * tables: realtime search, per-table filter, type detection + validation,
 * dangerous-key warnings, local history with undo, JSON export / import.
 */
class SettingsDbActivity : IosActivity() {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var repository: SettingsRepository
    private lateinit var historyStore: SettingsHistoryStore
    private lateinit var adapter: SettingsEntryAdapter

    private lateinit var gateBanner: BannerView
    private lateinit var writeBanner: BannerView
    private lateinit var messageBanner: BannerView
    private lateinit var searchBar: SearchBar
    private lateinit var segmented: SegmentedControl
    private lateinit var summaryView: TextView
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyState: EmptyStateView
    private lateinit var progress: ProgressBar

    private var table = SettingsTable.SYSTEM
    private var entries: List<SettingsEntry> = emptyList()
    private var query = ""
    private var sourceLabel = SettingsRepository.Source.CONTENT_PROVIDER

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        refreshGate()
        loadEntries(table)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        repository = SettingsRepository(this)
        historyStore = SettingsHistoryStore(this)
        ShizukuGate.addPermissionListener(permissionListener)
        adapter = SettingsEntryAdapter({ entry -> openEditor(entry) }, { entry -> copyValue(entry) })

        if (savedInstanceState != null) {
            table = SettingsTable.fromId(savedInstanceState.getString(STATE_TABLE))
        }

        scaffold.setLargeTitle(getString(R.string.settingdb_title))
        val actions = scaffold.navBar.createActionButton(
            R.drawable.ic_ios_history,
            getString(R.string.settingdb_history_title)
        )
        actions.setOnClickListener { showActions() }
        scaffold.navBar.setRightView(actions)
        scaffold.setPage(buildPage())

        segmented.setSelected(table.ordinal)
        refreshGate()
        loadEntries(table)
    }

    override fun onResume() {
        super.onResume()
        if (ShizukuGate.state(this).isReady && entries.isEmpty()) {
            loadEntries(table)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TABLE, table.id)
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
        writeBanner = BannerView(this)
        messageBanner = BannerView(this)
        page.addView(gateBanner, pageParams())
        page.addView(writeBanner, pageParams())
        page.addView(messageBanner, pageParams())

        searchBar = SearchBar(this)
        searchBar.setHint(getString(R.string.settingdb_search_hint))
        searchBar.setOnQueryChangedListener { value ->
            query = value
            applyFilter()
        }
        page.addView(searchBar, pageParams(top = 8, bottom = 8))

        segmented = SegmentedControl(this)
        segmented.setItems(
            listOf(
                getString(R.string.settingdb_table_system),
                getString(R.string.settingdb_table_secure),
                getString(R.string.settingdb_table_global)
            )
        )
        segmented.onSelectedListener = { index ->
            if (index in SettingsTable.values().indices) {
                loadEntries(SettingsTable.values()[index])
            }
        }
        page.addView(segmented, pageParams(bottom = 8))

        summaryView = TextView(this)
        Tokens.applyFont(summaryView, IosFont.FOOTNOTE, R.color.ios_label_secondary)
        val horizontal = Tokens.dimen(this, R.dimen.ios_page_margin)
        summaryView.setPadding(horizontal, 0, horizontal, Tokens.dimen(this, R.dimen.ios_space_1))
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
            topMargin = Tokens.dp(this@SettingsDbActivity, top.toFloat())
            bottomMargin = Tokens.dp(this@SettingsDbActivity, bottom.toFloat())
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
        segmented.isEnabled = state.isReady
        searchBar.textField.isEnabled = state.isReady
        if (state.isReady) {
            refreshWriteBanner()
        } else {
            writeBanner.hide()
        }
    }

    private fun refreshWriteBanner() {
        if (repository.isWritable()) {
            writeBanner.hide()
            return
        }
        writeBanner.show(
            BannerSeverity.INFO,
            getString(R.string.settingdb_grant_title),
            getString(R.string.settingdb_grant_message),
            getString(R.string.settingdb_grant_action)
        ) { grantWriteAccess() }
    }

    private fun grantWriteAccess() {
        ioScope.launch {
            val result = repository.grantWriteAccess()
            withContext(Dispatchers.Main) {
                if (isFinishing) {
                    return@withContext
                }
                if (repository.isWritable()) {
                    showStatus(BannerSeverity.SUCCESS, getString(R.string.settingdb_grant_ok))
                } else {
                    showStatus(
                        BannerSeverity.ERROR,
                        getString(R.string.settingdb_grant_failed, result.errorMessage())
                    )
                }
                refreshWriteBanner()
            }
        }
    }

    // ---------------------------------------------------------------- data

    private fun loadEntries(newTable: SettingsTable, keepMessage: Boolean = false) {
        table = newTable
        val state = ShizukuGate.state(this)
        if (!state.isReady) {
            entries = emptyList()
            adapter.submit(emptyList())
            summaryView.text = ""
            emptyState.show(
                R.drawable.ic_ios_shield,
                state.describe(this),
                getString(R.string.gate_explanation)
            )
            progress.visibility = View.GONE
            return
        }

        progress.visibility = View.VISIBLE
        emptyState.hide()
        if (!keepMessage) {
            messageBanner.hide()
        }

        ioScope.launch {
            val result = repository.read(newTable)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                progress.visibility = View.GONE
                entries = result.entries
                sourceLabel = result.source
                if (result.error != null) {
                    messageBanner.show(
                        BannerSeverity.ERROR,
                        null,
                        getString(R.string.settingdb_read_failed, result.error)
                    )
                }
                applyFilter()
            }
        }
    }

    private fun applyFilter() {
        val filtered = entries.filter { it.matches(query) }
        adapter.submit(filtered)

        val source = if (sourceLabel == SettingsRepository.Source.SHELL) {
            getString(R.string.settingdb_source_shell)
        } else {
            getString(R.string.settingdb_source_content_provider)
        }
        summaryView.text = getString(R.string.settingdb_entries_count, filtered.size) + " · " + source

        if (filtered.isEmpty()) {
            emptyState.show(
                R.drawable.ic_ios_search,
                getString(R.string.settingdb_empty),
                getString(R.string.settingdb_empty_hint)
            )
        } else {
            emptyState.hide()
        }
    }

    // ---------------------------------------------------------------- actions

    private fun openEditor(entry: SettingsEntry) {
        SettingsEditSheet(
            this,
            entry,
            repository.isWritable(),
            onSave = { value -> saveEntry(entry, value) },
            onReset = { confirmReset(entry) },
            onCopy = {
                copyToClipboard(entry.value.orEmpty())
                showStatus(BannerSeverity.SUCCESS, getString(R.string.ios_copied))
            }
        ).show()
    }

    private fun saveEntry(entry: SettingsEntry, value: String) {
        ioScope.launch {
            val oldValue = repository.readValue(entry.table, entry.key)
            val result = repository.write(entry, value)
            if (result.success) {
                historyStore.record(entry.table.id, entry.key, oldValue, value)
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                if (result.success) {
                    showStatus(BannerSeverity.SUCCESS, getString(R.string.settingdb_edit_write_ok))
                    loadEntries(table, keepMessage = true)
                } else {
                    showStatus(
                        BannerSeverity.ERROR,
                        getString(
                            R.string.settingdb_edit_write_failed,
                            result.message ?: getString(R.string.ios_error_generic)
                        )
                    )
                }
            }
        }
    }

    private fun confirmReset(entry: SettingsEntry) {
        val sheet = IosBottomSheet(this)
        sheet.setTitleText(getString(R.string.settingdb_edit_reset))
        sheet.setMessageText(getString(R.string.settingdb_edit_reset_confirm))
        sheet.addAction(getString(R.string.settingdb_edit_reset), destructive = true) {
            resetEntry(entry)
        }
        sheet.addAction(getString(R.string.ios_cancel)) { }
        sheet.show()
    }

    private fun resetEntry(entry: SettingsEntry) {
        ioScope.launch {
            val oldValue = repository.readValue(entry.table, entry.key)
            val result = repository.delete(entry)
            if (result.success) {
                historyStore.record(entry.table.id, entry.key, oldValue, null)
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                if (result.success) {
                    showStatus(BannerSeverity.SUCCESS, getString(R.string.settingdb_edit_write_ok))
                    loadEntries(table, keepMessage = true)
                } else {
                    showStatus(
                        BannerSeverity.ERROR,
                        getString(
                            R.string.settingdb_edit_write_failed,
                            result.message ?: getString(R.string.ios_error_generic)
                        )
                    )
                }
            }
        }
    }

    private fun copyValue(entry: SettingsEntry) {
        val value = entry.value
        if (value == null) {
            showStatus(BannerSeverity.WARNING, getString(R.string.settingdb_value_unset))
            return
        }
        copyToClipboard(value)
        showStatus(BannerSeverity.SUCCESS, getString(R.string.ios_copied))
    }

    private fun copyToClipboard(value: String) {
        val manager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText("settings", value))
    }

    private fun showActions() {
        val sheet = IosBottomSheet(this)
        sheet.setTitleText(getString(R.string.settingdb_title))
        sheet.addAction(getString(R.string.settingdb_history_title)) { showHistory() }
        sheet.addAction(getString(R.string.settingdb_export)) { startExport() }
        sheet.addAction(getString(R.string.settingdb_import)) { startImport() }
        sheet.addAction(getString(R.string.settingdb_history_clear), destructive = true) {
            ioScope.launch {
                historyStore.clear()
                withContext(Dispatchers.Main) {
                    showStatus(BannerSeverity.SUCCESS, getString(R.string.settingdb_history_empty))
                }
            }
        }
        sheet.addAction(getString(R.string.ios_cancel)) { }
        sheet.show()
    }

    private fun showHistory() {
        ioScope.launch {
            val changes = historyStore.recent()
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                SettingsHistorySheet(
                    this@SettingsDbActivity,
                    changes,
                    onUndo = { change -> undo(change) },
                    onClear = {
                        ioScope.launch { historyStore.clear() }
                    }
                ).show()
            }
        }
    }

    private fun undo(change: SettingsChange) {
        val changeTable = SettingsTable.fromId(change.tableName)
        ioScope.launch {
            val entry = SettingsEntry(
                changeTable,
                change.key,
                repository.readValue(changeTable, change.key)
            )
            val result = if (change.oldValue == null) {
                repository.delete(entry)
            } else {
                repository.write(entry, change.oldValue)
            }
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) {
                    return@withContext
                }
                if (result.success) {
                    showStatus(BannerSeverity.SUCCESS, getString(R.string.settingdb_history_undo_ok))
                    loadEntries(table, keepMessage = true)
                } else {
                    showStatus(
                        BannerSeverity.ERROR,
                        getString(
                            R.string.settingdb_history_undo_failed,
                            result.message ?: getString(R.string.ios_error_generic)
                        )
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- transfer

    private fun startExport() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "shizuku-settings-${table.id}.json")
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_EXPORT)
    }

    private fun startImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_IMPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) {
            return
        }
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_EXPORT -> exportTo(uri)
            REQUEST_IMPORT -> importFrom(uri)
        }
    }

    private fun exportTo(uri: android.net.Uri) {
        ioScope.launch {
            try {
                val count = SettingsTransfer.export(this@SettingsDbActivity, uri, entries)
                withContext(Dispatchers.Main) {
                    showStatus(
                        BannerSeverity.SUCCESS,
                        getString(R.string.settingdb_export_ok, count)
                    )
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    showStatus(
                        BannerSeverity.ERROR,
                        getString(
                            R.string.settingdb_export_failed,
                            t.message ?: t.javaClass.simpleName
                        )
                    )
                }
            }
        }
    }

    private fun importFrom(uri: android.net.Uri) {
        ioScope.launch {
            try {
                val imported = SettingsTransfer.import(this@SettingsDbActivity, uri)
                var success = 0
                var failure: String? = null
                for (entry in imported) {
                    val current = repository.readValue(entry.table, entry.key)
                    val result = repository.write(entry, entry.value.orEmpty())
                    if (result.success) {
                        success++
                        historyStore.record(entry.table.id, entry.key, current, entry.value)
                    } else if (failure == null) {
                        failure = result.message
                    }
                }
                val finalSuccess = success
                withContext(Dispatchers.Main) {
                    if (failure == null) {
                        showStatus(
                            BannerSeverity.SUCCESS,
                            getString(R.string.settingdb_import_ok, finalSuccess)
                        )
                        loadEntries(table, keepMessage = true)
                    } else {
                        showStatus(
                            BannerSeverity.ERROR,
                            getString(R.string.settingdb_import_failed, failure)
                        )
                    }
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    showStatus(
                        BannerSeverity.ERROR,
                        getString(
                            R.string.settingdb_import_failed,
                            t.message ?: t.javaClass.simpleName
                        )
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun showStatus(severity: BannerSeverity, message: CharSequence) {
        messageBanner.show(severity, null, message)
        messageBanner.postDelayed({
            if (!isFinishing) {
                messageBanner.hide()
            }
        }, 4_000L)
    }

    companion object {
        private const val REQUEST_PERMISSION = 4101
        private const val REQUEST_EXPORT = 4102
        private const val REQUEST_IMPORT = 4103
        private const val STATE_TABLE = "settings_db_table"
    }
}
