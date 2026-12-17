package moe.shizuku.manager.settingdb

import androidx.annotation.StringRes
import moe.shizuku.manager.R

/**
 * Keys that are known to break a device when changed carelessly.
 * They are never blocked (the user is in an advanced tool) but the edit sheet
 * always shows a warning with the exact consequence for known keys.
 */
object DangerousKeys {

    private val KNOWN: Map<String, Int> = mapOf(
        "adb_enabled" to R.string.settingdb_danger_adb_enabled,
        "device_provisioned" to R.string.settingdb_danger_device_provisioned,
        "development_settings_enabled" to R.string.settingdb_danger_development_settings_enabled,
        "install_non_market_apps" to R.string.settingdb_danger_install_non_market_apps,
        "location_providers_allowed" to R.string.settingdb_danger_location_providers_allowed,
        "http_proxy" to R.string.settingdb_danger_http_proxy,
        "global_http_proxy_host" to R.string.settingdb_danger_http_proxy,
        "global_http_proxy_port" to R.string.settingdb_danger_http_proxy
    )

    @StringRes
    fun warningFor(key: String): Int? = KNOWN[key]

    fun isDangerous(key: String): Boolean = KNOWN.containsKey(key)
}
