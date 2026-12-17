package moe.shizuku.manager.settingdb

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON export / import of the entries currently visible in the editor.
 * `org.json` is part of the platform, so no extra dependency is needed.
 */
object SettingsTransfer {

    private const val VERSION = 1

    fun export(context: Context, uri: Uri, entries: List<SettingsEntry>): Int {
        val root = JSONObject()
        root.put("version", VERSION)
        root.put("exportedAt", System.currentTimeMillis())
        val array = JSONArray()
        for (entry in entries) {
            val item = JSONObject()
            item.put("table", entry.table.id)
            item.put("key", entry.key)
            item.put("value", entry.value ?: JSONObject.NULL)
            array.put(item)
        }
        root.put("entries", array)

        context.contentResolver.openOutputStream(uri)?.use { stream ->
            stream.write(root.toString(2).toByteArray(Charsets.UTF_8))
        } ?: throw IllegalStateException("Cannot open the destination file")

        return entries.size
    }

    fun import(context: Context, uri: Uri): List<SettingsEntry> {
        val text = context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        } ?: throw IllegalStateException("Cannot open the source file")

        val root = JSONObject(text)
        val array = root.optJSONArray("entries") ?: JSONArray()
        val result = ArrayList<SettingsEntry>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val table = SettingsTable.fromId(item.optString("table"))
            val key = item.optString("key")
            if (key.isEmpty()) {
                continue
            }
            val value = if (item.isNull("value")) null else item.optString("value")
            if (value != null) {
                result.add(SettingsEntry(table, key, value))
            }
        }
        return result
    }
}
