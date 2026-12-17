package moe.shizuku.manager.settingdb

import android.content.Context
import android.net.Uri
import android.provider.Settings
import androidx.annotation.StringRes
import moe.shizuku.manager.R

/** The three settings tables that `settings list|get|put` expose. */
enum class SettingsTable(val id: String) {

    SYSTEM("system"),
    SECURE("secure"),
    GLOBAL("global");

    val contentUri: Uri
        get() = when (this) {
            SYSTEM -> Settings.System.CONTENT_URI
            SECURE -> Settings.Secure.CONTENT_URI
            GLOBAL -> Settings.Global.CONTENT_URI
        }

    @StringRes
    fun labelRes(): Int = when (this) {
        SYSTEM -> R.string.settingdb_table_system
        SECURE -> R.string.settingdb_table_secure
        GLOBAL -> R.string.settingdb_table_global
    }

    fun label(context: Context): String = context.getString(labelRes())

    fun getString(context: Context, key: String): String? = when (this) {
        SYSTEM -> Settings.System.getString(context.contentResolver, key)
        SECURE -> Settings.Secure.getString(context.contentResolver, key)
        GLOBAL -> Settings.Global.getString(context.contentResolver, key)
    }

    /** Passing a null value deletes the key so the system falls back to its default. */
    fun putString(context: Context, key: String, value: String?): Boolean = when (this) {
        SYSTEM -> Settings.System.putString(context.contentResolver, key, value)
        SECURE -> Settings.Secure.putString(context.contentResolver, key, value)
        GLOBAL -> Settings.Global.putString(context.contentResolver, key, value)
    }

    companion object {
        fun fromId(id: String?): SettingsTable = values().firstOrNull { it.id == id } ?: SYSTEM
    }
}

/** Detected value type, used to validate input before writing. */
enum class SettingsValueType(@StringRes val labelRes: Int) {

    BOOL(R.string.settingdb_type_bool),
    INT(R.string.settingdb_type_int),
    FLOAT(R.string.settingdb_type_float),
    URI(R.string.settingdb_type_uri),
    STRING(R.string.settingdb_type_string);

    fun validate(raw: String): Boolean = when (this) {
        BOOL -> raw == "0" || raw == "1" || raw.equals("true", true) || raw.equals("false", true)
        INT -> raw.trim().toIntOrNull() != null
        FLOAT -> raw.trim().toFloatOrNull() != null
        URI -> raw.contains("://")
        STRING -> true
    }

    companion object {

        private val BOOLEAN_HINTS = listOf(
            "enabled", "_on", "allowed", "provisioned", "airplane", "auto_", "_mode",
            "show_", "use_", "vibrate", "silent", "wifi", "bluetooth", "nfc"
        )

        fun detect(key: String, value: String?): SettingsValueType {
            if (value == null) {
                return STRING
            }
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                return STRING
            }
            if (trimmed.equals("true", true) || trimmed.equals("false", true)) {
                return BOOL
            }
            if (trimmed == "0" || trimmed == "1") {
                return if (looksBoolean(key)) BOOL else INT
            }
            if (trimmed.contains("://")) {
                return URI
            }
            if (trimmed.toIntOrNull() != null) {
                return INT
            }
            if (trimmed.toFloatOrNull() != null) {
                return FLOAT
            }
            return STRING
        }

        private fun looksBoolean(key: String): Boolean {
            val lower = key.lowercase()
            return BOOLEAN_HINTS.any { lower.contains(it) }
        }
    }
}

/** A single `key` in one settings table. */
data class SettingsEntry(
    val table: SettingsTable,
    val key: String,
    val value: String?
) {
    val type: SettingsValueType
        get() = SettingsValueType.detect(key, value)

    fun matches(query: String): Boolean {
        if (query.isEmpty()) {
            return true
        }
        return key.contains(query, true) || (value?.contains(query, true) == true)
    }
}
