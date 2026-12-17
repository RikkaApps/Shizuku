package moe.shizuku.manager.settingdb

import android.content.Context
import moe.shizuku.manager.R
import moe.shizuku.manager.core.ShizukuGate
import moe.shizuku.manager.core.ShizukuShell

/**
 * Reads and writes the `system`, `secure` and `global` settings tables.
 *
 * Read:  ContentResolver first, `settings list <table>` through Shizuku when the
 *        provider refuses (many ROMs hide secure/global rows from normal apps).
 * Write: ContentResolver first (needs WRITE_SECURE_SETTINGS), then
 *        `settings put <table> <key> <value>` through Shizuku. Every write is
 *        verified by reading the value back; a mismatch is reported, never hidden.
 */
class SettingsRepository(private val context: Context) {

    enum class Source { CONTENT_PROVIDER, SHELL }

    data class ReadResult(val entries: List<SettingsEntry>, val source: Source, val error: String?)

    data class WriteResult(val success: Boolean, val message: String?, val verified: Boolean)

    fun isWritable(): Boolean = ShizukuGate.hasWriteSecureSettings(context)

    fun grantWriteAccess(): ShizukuShell.Result = ShizukuGate.grantWriteSecureSettings(context)

    fun read(table: SettingsTable, forceShell: Boolean = false): ReadResult {
        if (!forceShell) {
            try {
                val entries = readFromProvider(table)
                if (entries.isNotEmpty()) {
                    return ReadResult(entries, Source.CONTENT_PROVIDER, null)
                }
            } catch (t: Throwable) {
                // SecurityException on secure/global for normal apps -> shell fallback
            }
        }
        return readFromShell(table)
    }

    private fun readFromProvider(table: SettingsTable): List<SettingsEntry> {
        val entries = ArrayList<SettingsEntry>()
        val cursor = context.contentResolver.query(
            table.contentUri,
            arrayOf("name", "value"),
            null,
            null,
            "name ASC"
        ) ?: return entries

        cursor.use { c ->
            val nameIndex = c.getColumnIndex("name")
            val valueIndex = c.getColumnIndex("value")
            if (nameIndex < 0) {
                return entries
            }
            while (c.moveToNext()) {
                val name = c.getString(nameIndex) ?: continue
                val value = if (valueIndex >= 0 && !c.isNull(valueIndex)) c.getString(valueIndex) else null
                entries.add(SettingsEntry(table, name, value))
            }
        }
        return entries
    }

    private fun readFromShell(table: SettingsTable): ReadResult {
        if (!ShizukuShell.isAvailable()) {
            return ReadResult(
                emptyList(),
                Source.SHELL,
                context.getString(R.string.ios_shizuku_not_running)
            )
        }

        val result = ShizukuShell.execute("settings list ${table.id}")
        if (!result.isSuccess) {
            return ReadResult(emptyList(), Source.SHELL, result.errorMessage())
        }

        val entries = ArrayList<SettingsEntry>()
        for (line in result.stdout.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                continue
            }
            val separator = trimmed.indexOf('=')
            if (separator <= 0) {
                continue
            }
            entries.add(
                SettingsEntry(
                    table,
                    trimmed.substring(0, separator),
                    trimmed.substring(separator + 1)
                )
            )
        }
        entries.sortBy { it.key }
        return ReadResult(entries, Source.SHELL, null)
    }

    fun readValue(table: SettingsTable, key: String): String? = try {
        table.getString(context, key)
    } catch (t: Throwable) {
        null
    }

    fun write(entry: SettingsEntry, newValue: String): WriteResult {
        val viaProvider = try {
            entry.table.putString(context, entry.key, newValue)
        } catch (t: Throwable) {
            false
        }

        if (viaProvider && entry.table.getString(context, entry.key) == newValue) {
            return WriteResult(true, null, true)
        }

        return shellWrite(entry, newValue)
    }

    private fun shellWrite(entry: SettingsEntry, newValue: String): WriteResult {
        if (!ShizukuShell.isAvailable()) {
            return WriteResult(false, context.getString(R.string.ios_shizuku_not_running), false)
        }

        val result = ShizukuShell.execute(
            "settings put ${entry.table.id} ${quote(entry.key)} ${quote(newValue)}"
        )
        if (!result.isSuccess) {
            return WriteResult(false, result.errorMessage(), false)
        }

        val readBack = entry.table.getString(context, entry.key)
        return if (readBack == newValue) {
            WriteResult(true, null, true)
        } else {
            WriteResult(
                false,
                context.getString(R.string.settingdb_edit_write_verified_failed),
                false
            )
        }
    }

    /** Deletes the key, which makes the system fall back to the built-in default. */
    fun delete(entry: SettingsEntry): WriteResult {
        try {
            entry.table.putString(context, entry.key, null)
        } catch (t: Throwable) {
            // fall through to shell
        }
        if (entry.table.getString(context, entry.key) == null) {
            return WriteResult(true, null, true)
        }

        if (!ShizukuShell.isAvailable()) {
            return WriteResult(false, context.getString(R.string.ios_shizuku_not_running), false)
        }
        val result = ShizukuShell.execute("settings delete ${entry.table.id} ${quote(entry.key)}")
        if (!result.isSuccess) {
            return WriteResult(false, result.errorMessage(), false)
        }
        val deleted = entry.table.getString(context, entry.key) == null
        return if (deleted) {
            WriteResult(true, null, true)
        } else {
            WriteResult(false, context.getString(R.string.settingdb_edit_write_verified_failed), false)
        }
    }

    /** Convenience used by the tweak engine. */
    fun writeKey(table: SettingsTable, key: String, value: String): WriteResult =
        write(SettingsEntry(table, key, readValue(table, key)), value)

    /** Convenience used by the tweak engine; deletes the key again. */
    fun deleteKey(table: SettingsTable, key: String): WriteResult =
        delete(SettingsEntry(table, key, readValue(table, key)))

    private fun quote(raw: String): String {
        if (raw.isEmpty()) {
            return "''"
        }
        if (!raw.contains(' ') && !raw.contains('\'') && !raw.contains(';') && !raw.contains('$')) {
            return raw
        }
        return "'" + raw.replace("'", "'\\''") + "'"
    }
}
