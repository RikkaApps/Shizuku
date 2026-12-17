package moe.shizuku.manager.utils

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ParceledListSlice
import android.os.RemoteException
import rikka.hidden.compat.PackageManagerApis
import rikka.hidden.compat.PermissionManagerApis
import rikka.hidden.compat.UserManagerApis
import rikka.hidden.compat.util.SystemServiceBinder
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper

object ShizukuSystemApis {

    init {
        SystemServiceBinder.setOnGetBinderListener {
            return@setOnGetBinderListener ShizukuBinderWrapper(it)
        }
    }

    private val users = arrayListOf<UserInfoCompat>()

    private fun fetchUsersOrNull(): List<UserInfoCompat>? {
        if (!Shizuku.pingBinder()) return null
        return try {
            UserManagerApis.getUsers(true, true, true).map { ui -> UserInfoCompat(ui.id, ui.name) }
        } catch (tr: Throwable) {
            null
        }
    }

    fun getUsers(useCache: Boolean = true): List<UserInfoCompat> {
        synchronized(users) {
            if (!useCache || users.isEmpty()) {
                // The stand-in for a server that cannot answer is not cached, or the list would
                // stay at one user after the server came back.
                val fetched = fetchUsersOrNull() ?: return listOf(
                    UserInfoCompat(UserHandleCompat.myUserId(), "Owner")
                )
                users.clear()
                users.addAll(fetched)
            }
            // A copy: the cache is changed under the lock, and the caller reads it outside.
            return users.toList()
        }
    }

    fun getUserInfo(userId: Int): UserInfoCompat {
        return getUsers(useCache = true).firstOrNull { it.id == userId } ?: UserInfoCompat(
            UserHandleCompat.myUserId(),
            "Unknown"
        )
    }

    fun getInstalledPackages(flags: Long, userId: Int): List<PackageInfo> {
        return if (!Shizuku.pingBinder()) {
            ArrayList()
        } else try {
            val listSlice: ParceledListSlice<PackageInfo>? =
                PackageManagerApis.getInstalledPackages(
                    flags,
                    userId
                )
            return if (listSlice != null) {
                listSlice.list
            } else ArrayList()
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        }
    }

    /** The packages of [uid], as the package manager says through the server; empty if unknown. */
    fun getPackagesForUid(uid: Int): List<String> {
        if (!Shizuku.pingBinder()) return emptyList()
        return try {
            PackageManagerApis.getPackagesForUidNoThrow(uid)
        } catch (tr: Throwable) {
            emptyList()
        }
    }

    /** [packageName]'s application info in [userId], through the server; null if unknown. */
    fun getApplicationInfo(packageName: String, userId: Int): ApplicationInfo? {
        if (!Shizuku.pingBinder()) return null
        return try {
            PackageManagerApis.getApplicationInfoNoThrow(packageName, 0, userId)
        } catch (tr: Throwable) {
            // Android 17 changed this call on some builds.
            null
        }
    }

    fun checkPermission(permName: String, pkgName: String, userId: Int): Int {
        return if (!Shizuku.pingBinder()) {
            PackageManager.PERMISSION_DENIED
        } else try {
            PermissionManagerApis.checkPermission(permName, pkgName, userId)
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        }
    }

    fun grantRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        if (!Shizuku.pingBinder()) {
            return
        }
        try {
            PermissionManagerApis.grantRuntimePermission(packageName, permissionName, userId)
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        }
    }

    fun revokeRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        if (!Shizuku.pingBinder()) {
            return
        }
        try {
            PermissionManagerApis.revokeRuntimePermission(packageName, permissionName, userId)
        } catch (tr: RemoteException) {
            throw RuntimeException(tr.message, tr)
        }
    }
}
