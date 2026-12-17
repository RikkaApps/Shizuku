package moe.shizuku.manager.data

import android.content.ContentValues
import android.content.Context

/** One recorded write or delete of a settings key. */
data class SettingsChange(
    val id: Long,
    val tableName: String,
    val key: String,
    val oldValue: String?,
    val newValue: String?,
    val createdAt: Long
)

/**
 * Local history of settings writes, used by the one-click undo.
 * Bounded to [MAX_ENTRIES]; synchronous, call from Dispatchers.IO.
 */
class SettingsHistoryStore(context: Context) {

    private val helper = AppDatabase.get(context)

    fun record(tableName: String, key: String, oldValue: String?, newValue: String?): Long {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("table_name", tableName)
            put("key_name", key)
            put("old_value", oldValue)
            put("new_value", newValue)
            put("created_at", System.currentTimeMillis())
        }
        val id = db.insert(AppDatabase.TABLE_HISTORY, null, values)
        trim()
        return id
    }

    private fun trim() {
        helper.writableDatabase.execSQL(
            "DELETE FROM ${AppDatabase.TABLE_HISTORY} WHERE id NOT IN " +
                "(SELECT id FROM ${AppDatabase.TABLE_HISTORY} ORDER BY created_at DESC LIMIT $MAX_ENTRIES)"
        )
    }

    fun recent(limit: Int = 100): List<SettingsChange> {
        val result = ArrayList<SettingsChange>()
        helper.readableDatabase.rawQuery(
            "SELECT id, table_name, key_name, old_value, new_value, created_at " +
                "FROM ${AppDatabase.TABLE_HISTORY} ORDER BY created_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    SettingsChange(
                        id = cursor.getLong(0),
                        tableName = cursor.getString(1),
                        key = cursor.getString(2),
                        oldValue = if (cursor.isNull(3)) null else cursor.getString(3),
                        newValue = if (cursor.isNull(4)) null else cursor.getString(4),
                        createdAt = cursor.getLong(5)
                    )
                )
            }
        }
        return result
    }

    fun find(id: Long): SettingsChange? {
        helper.readableDatabase.rawQuery(
            "SELECT id, table_name, key_name, old_value, new_value, created_at " +
                "FROM ${AppDatabase.TABLE_HISTORY} WHERE id = ?",
            arrayOf(id.toString())
        ).use { cursor ->
            if (!cursor.moveToNext()) {
                return null
            }
            return SettingsChange(
                id = cursor.getLong(0),
                tableName = cursor.getString(1),
                key = cursor.getString(2),
                oldValue = if (cursor.isNull(3)) null else cursor.getString(3),
                newValue = if (cursor.isNull(4)) null else cursor.getString(4),
                createdAt = cursor.getLong(5)
            )
        }
    }

    fun clear() {
        helper.writableDatabase.delete(AppDatabase.TABLE_HISTORY, null, null)
    }

    companion object {
        private const val MAX_ENTRIES = 200
    }
}
