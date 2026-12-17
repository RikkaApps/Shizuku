package moe.shizuku.manager.appmgr

import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import moe.shizuku.manager.R
import moe.shizuku.manager.core.ShizukuGate
import moe.shizuku.manager.core.ShizukuShell
import moe.shizuku.manager.utils.UserHandleCompat
import java.io.File

/**
 * All app management actions, executed with Shizuku privileges.
 *
 * Every action returns [Outcome] with the real stderr/stdout of the command:
 * a failing `pm` call is reported to the user, never treated as success.
 */
class AppManagerRepository(private val context: Context) {

    data class Outcome(val success: Boolean, val message: String?) {
        companion object {
            fun ok() = Outcome(true, null)
            fun fail(message: String?) = Outcome(false, message)
        }
    }

    enum class CacheClearResult { CLEARED, UNSUPPORTED, FAILED }

    data class CacheOutcome(val result: CacheClearResult, val message: String?)

    private val sizeCache = HashMap<String, Long>()

    // ------------------------------------------------------------ listing

    fun loadApps(includeSystem: Boolean): List<AppEntry> {
        val packageManager = context.packageManager
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS or
            PackageManager.MATCH_UNINSTALLED_PACKAGES or
            PackageManager.GET_META_DATA
        val packages = try {
            packageManager.getInstalledPackages(flags)
        } catch (t: Throwable) {
            emptyList()
        }

        val lastUsed = lastUsedMap()
        val result = ArrayList<AppEntry>(packages.size)
        for (packageInfo in packages) {
            val info = packageInfo.applicationInfo ?: continue
            val entry = AppEntry.from(context, info).copy(
                lastUsed = lastUsed[packageInfo.packageName] ?: 0L
            )
            if (!includeSystem && entry.isSystem) {
                continue
            }
            result.add(entry)
        }
        return result
    }

    /**
     * Last used time per package. Requires the usage access app-op; when it is not
     * granted every entry stays at 0 and the UI shows the grant banner.
     */
    private fun lastUsedMap(): Map<String, Long> {
        if (!ShizukuGate.hasUsageStatsAccess(context)) {
            return emptyMap()
        }
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return emptyMap()
        val end = System.currentTimeMillis()
        val begin = end - 30L * 24 * 60 * 60 * 1000
        val stats = try {
            manager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, begin, end)
        } catch (t: Throwable) {
            null
        } ?: return emptyMap()

        val map = HashMap<String, Long>(stats.size)
        for (stat in stats) {
            val existing = map[stat.packageName]
            if (existing == null || existing < stat.lastTimeUsed) {
                map[stat.packageName] = stat.lastTimeUsed
            }
        }
        return map
    }

    fun grantUsageAccess(): ShizukuShell.Result = ShizukuGate.grantUsageStatsAccess(context)

    // ------------------------------------------------------------ sizes

    /**
     * APK size per package in two shell calls: `pm list packages -f` for the paths,
     * then a single `stat -c %s <paths...>` for all sizes. The app process cannot
     * stat /data/app itself, so this has to go through Shizuku.
     */
    fun loadSizes(): Map<String, Long> {
        val listing = ShizukuShell.execute("pm list packages -f")
        if (!listing.isSuccess) {
            return emptyMap()
        }

        val paths = ArrayList<String>()
        val packages = ArrayList<String>()
        for (line in listing.stdout.lineSequence()) {
            val trimmed = line.trim().removePrefix("package:")
            val separator = trimmed.lastIndexOf('=')
            if (separator <= 0) {
                continue
            }
            paths.add(trimmed.substring(0, separator))
            packages.add(trimmed.substring(separator + 1))
        }
        if (paths.isEmpty()) {
            return emptyMap()
        }

        val command = StringBuilder("stat -c %s")
        for (path in paths) {
            command.append(' ').append(quote(path))
        }
        val statResult = ShizukuShell.execute(command.toString())
        if (!statResult.isSuccess) {
            return emptyMap()
        }
        val sizes = statResult.stdout.lineSequence()
            .mapNotNull { it.trim().toLongOrNull() }
            .toList()

        val result = HashMap<String, Long>(paths.size)
        for (index in paths.indices) {
            if (index >= sizes.size) {
                break
            }
            val packageName = packages[index]
            result[packageName] = (result[packageName] ?: 0L) + sizes[index]
        }
        sizeCache.clear()
        sizeCache.putAll(result)
        return result
    }

    fun clearSizeCache() = sizeCache.clear()

    private fun quote(raw: String): String {
        if (raw.isEmpty()) {
            return "''"
        }
        if (!raw.contains(' ') && !raw.contains('\'') && !raw.contains(';') && !raw.contains('$')) {
            return raw
        }
        return "'" + raw.replace("'", "'\\''") + "'"
    }

    // ------------------------------------------------------------ actions

    private fun userId(): Int = UserHandleCompat.myUserId()

    fun forceStop(entry: AppEntry): Outcome {
        val result = ShizukuShell.execute("am force-stop ${entry.packageName}")
        return toOutcome(result)
    }

    fun setEnabled(entry: AppEntry, enabled: Boolean): Outcome {
        val command = if (enabled) {
            "pm enable --user ${userId()} ${entry.packageName}"
        } else {
            "pm disable-user --user ${userId()} ${entry.packageName}"
        }
        return toOutcome(ShizukuShell.execute(command))
    }

    fun uninstallForUser(entry: AppEntry): Outcome {
        val result = ShizukuShell.execute("pm uninstall --user ${userId()} ${entry.packageName}")
        if (result.isSuccess && result.stdout.contains("Failure", true)) {
            return Outcome.fail(result.stdout.trim())
        }
        return toOutcome(result)
    }

    fun clearData(entry: AppEntry): Outcome {
        val result = ShizukuShell.execute("pm clear ${entry.packageName}")
        if (result.stdout.contains("Failed", true) || result.stdout.contains("Failure", true)) {
            return Outcome.fail(result.stdout.trim().ifEmpty { result.errorMessage() })
        }
        return toOutcome(result)
    }

    /**
     * `pm clear --cache-only` (API 30+). If the ROM rejects the flag we report
     * UNSUPPORTED instead of silently falling back to clearing all user data.
     */
    fun clearCache(entry: AppEntry): CacheOutcome {
        val result = ShizukuShell.execute("pm clear --cache-only ${entry.packageName}")
        val output = (result.stdout + "\n" + result.stderr)
        if (!result.isSuccess || output.contains("Unknown option", true) ||
            output.contains("Error: ", true) || output.contains("Failed", true)
        ) {
            return CacheOutcome(CacheClearResult.UNSUPPORTED, result.errorMessage())
        }
        if (output.contains("Success", true)) {
            return CacheOutcome(CacheClearResult.CLEARED, null)
        }
        return CacheOutcome(CacheClearResult.FAILED, output.trim().ifEmpty { result.errorMessage() })
    }

    /** Revokes every granted dangerous permission reported by PackageManager. */
    fun revokePermissions(entry: AppEntry): Outcome {
        val revoked = ArrayList<String>()
        val failed = ArrayList<String>()
        val permissions = try {
            context.packageManager.getPackageInfo(entry.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions
        } catch (t: Throwable) {
            null
        } ?: return Outcome.fail(context.getString(R.string.appmgr_revoke_failed))

        for (permission in permissions) {
            if (!isRuntimePermission(permission)) {
                continue
            }
            val granted = context.packageManager.checkPermission(permission, entry.packageName)
            if (granted != PackageManager.PERMISSION_GRANTED) {
                continue
            }
            val result = ShizukuShell.execute(
                "pm revoke ${entry.packageName} $permission"
            )
            if (result.isSuccess) revoked.add(permission) else failed.add(permission)
        }

        if (revoked.isEmpty() && failed.isEmpty()) {
            return Outcome.fail(context.getString(R.string.appmgr_revoke_failed))
        }
        if (failed.isNotEmpty()) {
            return Outcome.fail(failed.joinToString(", "))
        }
        return Outcome.ok()
    }

    private fun isRuntimePermission(permission: String): Boolean = try {
        val info = context.packageManager.getPermissionInfo(permission, 0)
        val base = info.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE
        base == android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
    } catch (t: Throwable) {
        false
    }

    /** Copies the base APK to the app specific external folder by streaming it. */
    fun backupApk(entry: AppEntry): Outcome {
        val path = ShizukuShell.execute("pm path ${entry.packageName}").stdout
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("package:") }
            ?.removePrefix("package:")
            ?: return Outcome.fail(
                context.getString(
                    R.string.appmgr_backup_failed,
                    context.getString(R.string.ios_error_generic)
                )
            )

        val directory = File(context.getExternalFilesDir(null), "apk-backup")
        if (!directory.exists() && !directory.mkdirs()) {
            return Outcome.fail(
                context.getString(
                    R.string.appmgr_backup_failed,
                    context.getString(R.string.ios_error_generic)
                )
            )
        }
        val fileName = entry.packageName + "-" + (entry.versionName ?: "unknown") + ".apk"
        val target = File(directory, fileName)

        val remote = ShizukuShell.startProcess(arrayOf("cat", path))
            ?: return Outcome.fail(
                context.getString(
                    R.string.appmgr_backup_failed,
                    context.getString(R.string.ios_shizuku_not_running)
                )
            )

        var copied = false
        try {
            target.outputStream().use { output ->
                copied = ShizukuShell.stream(remote, output)
            }
        } catch (t: Throwable) {
            return Outcome.fail(
                context.getString(
                    R.string.appmgr_backup_failed,
                    t.message ?: context.getString(R.string.ios_error_generic)
                )
            )
        } finally {
            try {
                remote.destroy()
            } catch (ignored: Throwable) {
            }
        }

        if (!copied || target.length() == 0L) {
            target.delete()
            return Outcome.fail(
                context.getString(
                    R.string.appmgr_backup_failed,
                    context.getString(R.string.ios_error_generic)
                )
            )
        }
        return Outcome(true, target.absolutePath)
    }

    fun openAppInfo(entry: AppEntry) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", entry.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(intent)
        } catch (t: Throwable) {
            // no app info activity on this ROM, nothing else to open
        }
    }

    private fun toOutcome(result: ShizukuShell.Result): Outcome {
        if (!result.isSuccess) {
            return Outcome.fail(result.errorMessage())
        }
        val output = result.stdout.trim()
        if (output.contains("Error", true) || output.contains("Failure", true)) {
            return Outcome.fail(output)
        }
        return Outcome.ok()
    }

    /** True when the shell is usable, used by the UI to disable every action. */
    fun isReady(): Boolean = ShizukuGate.state(context).isReady
}
