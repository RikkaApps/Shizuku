package moe.shizuku.manager.game

import android.content.ContentValues
import android.content.Context
import moe.shizuku.manager.data.AppDatabase

/**
 * A per-game profile: which tweak gets which value, plus the revert preference.
 * Stored in SQLite (DECISIONS.md D3).
 */
data class GameProfile(
    val packageName: String,
    val label: String,
    val enabled: Boolean,
    val revertOnExit: Boolean,
    val values: Map<String, String>,
    val revertFlags: Map<String, Boolean>
) {
    fun valueFor(tweakId: String): String? = values[tweakId]

    fun revertFor(tweakId: String): Boolean = revertFlags[tweakId] ?: revertOnExit

    fun hasAnyValue(): Boolean = values.isNotEmpty()
}

class GameProfileStore(context: Context) {

    private val helper = AppDatabase.get(context)

    fun list(): List<GameProfile> {
        val result = ArrayList<GameProfile>()
        helper.readableDatabase.rawQuery(
            "SELECT package_name, label, enabled, revert_on_exit FROM ${AppDatabase.TABLE_GAME_PROFILE} " +
                "ORDER BY label COLLATE NOCASE ASC",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val packageName = cursor.getString(0)
                val stored = valuesOf(packageName)
                result.add(
                    GameProfile(
                        packageName = packageName,
                        label = cursor.getString(1),
                        enabled = cursor.getInt(2) == 1,
                        revertOnExit = cursor.getInt(3) == 1,
                        values = stored.mapValues { it.value.first },
                        revertFlags = stored.mapValues { it.value.second }
                    )
                )
            }
        }
        return result
    }

    fun find(packageName: String): GameProfile? = list().firstOrNull { it.packageName == packageName }

    fun add(packageName: String, label: String): GameProfile {
        val db = helper.writableDatabase
        db.execSQL(
            "INSERT OR IGNORE INTO ${AppDatabase.TABLE_GAME_PROFILE} " +
                "(package_name, label, enabled, revert_on_exit, created_at) VALUES (?, ?, 1, 1, ?)",
            arrayOf(packageName, label, System.currentTimeMillis())
        )
        return find(packageName) ?: GameProfile(packageName, label, true, true, emptyMap(), emptyMap())
    }

    fun delete(packageName: String) {
        val db = helper.writableDatabase
        db.delete(AppDatabase.TABLE_GAME_PROFILE, "package_name = ?", arrayOf(packageName))
        db.delete(AppDatabase.TABLE_GAME_VALUE, "package_name = ?", arrayOf(packageName))
    }

    fun setEnabled(packageName: String, enabled: Boolean) {
        updateProfile(packageName, "enabled", if (enabled) 1 else 0)
    }

    fun setRevertOnExit(packageName: String, revert: Boolean) {
        updateProfile(packageName, "revert_on_exit", if (revert) 1 else 0)
    }

    private fun updateProfile(packageName: String, column: String, value: Int) {
        val contentValues = ContentValues().apply {
            put(column, value)
        }
        helper.writableDatabase.update(
            AppDatabase.TABLE_GAME_PROFILE,
            contentValues,
            "package_name = ?",
            arrayOf(packageName)
        )
    }

    fun setValue(packageName: String, tweakId: String, valueId: String, revert: Boolean) {
        val contentValues = ContentValues().apply {
            put("package_name", packageName)
            put("tweak_id", tweakId)
            put("value_id", valueId)
            put("revert", if (revert) 1 else 0)
        }
        helper.writableDatabase.insertWithOnConflict(
            AppDatabase.TABLE_GAME_VALUE,
            null,
            contentValues,
            android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun removeValue(packageName: String, tweakId: String) {
        helper.writableDatabase.delete(
            AppDatabase.TABLE_GAME_VALUE,
            "package_name = ? AND tweak_id = ?",
            arrayOf(packageName, tweakId)
        )
    }

    /** tweakId -> (valueId, revert) */
    private fun valuesOf(packageName: String): Map<String, Pair<String, Boolean>> {
        val result = HashMap<String, Pair<String, Boolean>>()
        helper.readableDatabase.rawQuery(
            "SELECT tweak_id, value_id, revert FROM ${AppDatabase.TABLE_GAME_VALUE} WHERE package_name = ?",
            arrayOf(packageName)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result[cursor.getString(0)] = cursor.getString(1) to (cursor.getInt(2) == 1)
            }
        }
        return result
    }
}
