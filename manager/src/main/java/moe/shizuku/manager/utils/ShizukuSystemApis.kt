package moe.shizuku.manager.utils

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import rikka.hidden.compat.PackageManagerApis
import rikka.hidden.compat.PermissionManagerApis
import rikka.hidden.compat.util.SystemServiceBinder
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import rikka.shizuku.server.util.InstalledPackagesCompat
import rikka.shizuku.server.util.UsersCompat
import java.lang.reflect.Method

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
            // Every spelling of getUsers the platforms have had, not only the three-boolean one:
            // where it is missing, nothing was cached and each row asked again.
            UsersCompat.getUsersFromService(ShizukuBinderWrapper(SystemServiceHelper.getSystemService("user")))
                .map { ui -> UserInfoCompat(ui.id, ui.name) }
                .takeIf { it.isNotEmpty() }
        } catch (tr: Throwable) {
            null
        }
    }

    /** The name of [userId] as last read, without asking the server: for the main thread. */
    fun cachedUserName(userId: Int): String? {
        synchronized(users) {
            return users.firstOrNull { it.id == userId }?.name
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
            // Read by reflection: Android 17 changed the return type of this call, which the
            // library's own call, compiled against the old one, does not link to.
            InstalledPackagesCompat.getInstalledPackagesFromService(
                ShizukuBinderWrapper(SystemServiceHelper.getSystemService("package")), flags, userId
            )
        } catch (tr: ReflectiveOperationException) {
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
            // The throwing call: the no-throw one catches a missing method too, and the other
            // spelling below was never tried.
            PackageManagerApis.getApplicationInfo(packageName, 0, userId)
        } catch (e: LinkageError) {
            // Android 17 added a device id to this call on some builds.
            applicationInfoWithDeviceId(packageName, userId)
        } catch (tr: Throwable) {
            null
        }
    }

    /** The 4-argument getApplicationInfo, with a device id, looked up once; null if there is none. */
    private val getApplicationInfoWithDeviceId: Method? by lazy {
        runCatching {
            Class.forName("android.content.pm.IPackageManager").methods.firstOrNull {
                val types = it.parameterTypes
                it.name == "getApplicationInfo" && types.size == 4 &&
                    types[0] == String::class.java && types[1] == Long::class.javaPrimitiveType &&
                    types[2] == Int::class.javaPrimitiveType && types[3] == Int::class.javaPrimitiveType
            }
        }.getOrNull()
    }

    private val packageManagerAsInterface: Method? by lazy {
        runCatching {
            Class.forName("android.content.pm.IPackageManager\$Stub").getMethod("asInterface", IBinder::class.java)
        }.getOrNull()
    }

    private fun applicationInfoWithDeviceId(packageName: String, userId: Int): ApplicationInfo? {
        return try {
            val method = getApplicationInfoWithDeviceId ?: return null
            val pm = packageManagerAsInterface?.invoke(null, ShizukuBinderWrapper(SystemServiceHelper.getSystemService("package")))
                ?: return null
            method.invoke(pm, packageName, 0L, 0 /* default device */, userId) as? ApplicationInfo
        } catch (tr: Throwable) {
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
