package moe.shizuku.manager.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Local store for the new features (settings change history, per-game profiles).
 *
 * SQLite instead of Room: see DECISIONS.md D3 — no annotation processor / new
 * dependency, the schema is three small tables, and everything is accessed
 * through repositories on Dispatchers.IO.
 */
class AppDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE_HISTORY (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "table_name TEXT NOT NULL, " +
                "key_name TEXT NOT NULL, " +
                "old_value TEXT, " +
                "new_value TEXT, " +
                "created_at INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_history_created ON $TABLE_HISTORY (created_at DESC)")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE_GAME_PROFILE (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "package_name TEXT NOT NULL UNIQUE, " +
                "label TEXT NOT NULL, " +
                "enabled INTEGER NOT NULL DEFAULT 1, " +
                "revert_on_exit INTEGER NOT NULL DEFAULT 1, " +
                "created_at INTEGER NOT NULL)"
        )

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS $TABLE_GAME_VALUE (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "package_name TEXT NOT NULL, " +
                "tweak_id TEXT NOT NULL, " +
                "value_id TEXT NOT NULL, " +
                "revert INTEGER NOT NULL DEFAULT 1, " +
                "UNIQUE (package_name, tweak_id) ON CONFLICT REPLACE)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 is the first schema; future migrations go here.
    }

    companion object {

        const val TABLE_HISTORY = "settings_history"
        const val TABLE_GAME_PROFILE = "game_profile"
        const val TABLE_GAME_VALUE = "game_profile_value"

        private const val NAME = "shizukulkm.db"
        private const val VERSION = 1

        @Volatile
        private var instance: AppDatabase? = null

        fun get(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: AppDatabase(context).also { instance = it }
            }
        }
    }
}
