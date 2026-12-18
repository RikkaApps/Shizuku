package rikka.shizuku.server;

import rikka.shizuku.server.util.Android17Compat;
import rikka.shizuku.server.util.UsersCompat;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.util.ArrayMap;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import moe.shizuku.starter.ServiceStarter;
import rikka.shizuku.server.util.UserHandleCompat;

public class ShizukuUserServiceManager extends UserServiceManager {

    private final Map<UserServiceRecord, ApkChangedListener> apkChangedListeners = new ArrayMap<>();
    private final Map<String, List<UserServiceRecord>> userServiceRecords = Collections.synchronizedMap(new ArrayMap<>());

    public ShizukuUserServiceManager() {
        super();
    }

    @Override
    protected PackageInfo getPackageInfo(String packageName, long flags, int userId) {
        return Android17Compat.getPackageInfo(packageName, flags, userId);
    }

    @Override
    public ProcessBuilder newUserServiceProcess(
            UserServiceRecord record, String key, String packageName,
            String classname, String processNameSuffix, int callingUid, boolean use32Bits, boolean debug) {

        String appProcess = "/system/bin/app_process";
        if (use32Bits && new File("/system/bin/app_process32").exists()) {
            appProcess = "/system/bin/app_process32";
        }
        ApplicationInfo manager = ShizukuService.getManagerApplicationInfo();
        if (manager == null || manager.sourceDir == null) {
            throw new IllegalStateException("the manager's APK cannot be found");
        }
        return ServiceStarter.processForUserService(
                appProcess,
                manager.sourceDir,
                manager.uid,
                packageName, classname, processNameSuffix, callingUid, debug);
    }

    @Override
    public void onUserServiceRecordCreated(UserServiceRecord record, PackageInfo packageInfo) {
        super.onUserServiceRecordCreated(record, packageInfo);

        String packageName = packageInfo.packageName;
        ApkChangedListener listener = new ApkChangedListener() {
            @Override
            public void onApkChanged() {
                String newSourceDir = null;

                // In the user the service runs for: an app still installed in another user keeps
                // the APK, and was found there, which left this user's service running.
                if (record.userId >= 0) {
                    PackageInfo pi = Android17Compat.getPackageInfo(packageName, 0, record.userId);
                    if (pi != null && pi.applicationInfo != null && pi.applicationInfo.sourceDir != null) {
                        newSourceDir = pi.applicationInfo.sourceDir;
                    }
                } else {
                    for (int userId : UsersCompat.getUserIdsNoThrow()) {
                        PackageInfo pi = Android17Compat.getPackageInfo(packageName, 0, userId);
                        if (pi != null && pi.applicationInfo != null && pi.applicationInfo.sourceDir != null) {
                            newSourceDir = pi.applicationInfo.sourceDir;
                            break;
                        }
                    }
                }

                if (newSourceDir == null) {
                    LOGGER.v("remove record %s because package %s has been removed", record.logId(), packageName);
                    record.removeSelf();
                } else {
                    synchronized (ShizukuUserServiceManager.this) {
                        // Not for a record removed meanwhile: nothing would stop that watch again.
                        if (apkChangedListeners.get(record) != this) {
                            return;
                        }
                        LOGGER.v("update apk listener for record %s since package %s is upgrading", record.logId(), packageName);
                        ApkChangedObservers.stop(this);
                        ApkChangedObservers.start(newSourceDir, this);
                    }
                }
            }
        };

        ApkChangedObservers.start(packageInfo.applicationInfo.sourceDir, listener);
        apkChangedListeners.put(record, listener);
    }

    @Override
    public void onUserServiceRecordRemoved(UserServiceRecord record) {
        super.onUserServiceRecordRemoved(record);
        ApkChangedListener listener = apkChangedListeners.get(record);
        if (listener != null) {
            ApkChangedObservers.stop(listener);
            apkChangedListeners.remove(record);
        }
    }
}
