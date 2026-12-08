package rikka.shizuku.server.api;

import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.ServiceManager;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;

import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.server.util.Logger;

/**
 * Android 17 (API 37) changed {@code IPackageManager.getInstalledPackages(long, int)} to return
 * {@code PackageInfoList} instead of {@code ParceledListSlice}. The hidden API stubs used by
 * {@link PackageManagerApis} still declare the old return type, so the call fails with
 * {@link NoSuchMethodError} and {@code getInstalledPackagesNoThrow} silently returns an empty list.
 *
 * <p>Call the method reflectively on API 37+ so the actual runtime signature is used.</p>
 */
public class PackageManagerCompat {

    private static final Logger LOGGER = new Logger("PackageManagerCompat");

    // Build.VERSION_CODES for Android 17 is not available in the compile SDK yet.
    private static final int API_37 = 37;

    private static Object sPackageManager;
    private static Method sGetInstalledPackages;
    private static Method sGetList;

    private PackageManagerCompat() {
    }

    private static synchronized void ensureInitialized() throws Exception {
        if (sGetInstalledPackages != null) {
            return;
        }

        IBinder binder = ServiceManager.getService("package");
        Object packageManager = Class.forName("android.content.pm.IPackageManager$Stub")
                .getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
        sGetInstalledPackages = packageManager.getClass()
                .getMethod("getInstalledPackages", long.class, int.class);
        sPackageManager = packageManager;
    }

    @SuppressWarnings("unchecked")
    public static List<PackageInfo> getInstalledPackages(long flags, int userId) {
        if (Build.VERSION.SDK_INT < API_37) {
            return PackageManagerApis.getInstalledPackagesNoThrow(flags, userId);
        }

        try {
            ensureInitialized();

            Object result = sGetInstalledPackages.invoke(sPackageManager, flags, userId);
            if (result == null) {
                return Collections.emptyList();
            }

            Method getList;
            synchronized (PackageManagerCompat.class) {
                if (sGetList == null) {
                    sGetList = result.getClass().getMethod("getList");
                }
                getList = sGetList;
            }

            List<PackageInfo> list = (List<PackageInfo>) getList.invoke(result);
            return list != null ? list : Collections.emptyList();
        } catch (Throwable tr) {
            LOGGER.w(tr, "getInstalledPackages");
            return Collections.emptyList();
        }
    }
}
