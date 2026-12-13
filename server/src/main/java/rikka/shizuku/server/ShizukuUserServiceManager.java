package rikka.shizuku.server;

import android.content.ComponentName;
import android.content.pm.PackageInfo;
import android.os.Binder;
import android.os.Bundle;
import android.util.ArrayMap;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import moe.shizuku.server.IShizukuServiceConnection;
import moe.shizuku.starter.ServiceStarter;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.ShizukuApiConstants;
import rikka.shizuku.server.api.UserManagerCompat;
import rikka.shizuku.server.util.UserHandleCompat;

public class ShizukuUserServiceManager extends UserServiceManager {

    private final Map<UserServiceRecord, ApkChangedListener> apkChangedListeners = new ArrayMap<>();
    private final Map<String, List<UserServiceRecord>> userServiceRecords = Collections.synchronizedMap(new ArrayMap<>());

    public ShizukuUserServiceManager() {
        super();

        // The previous server has already been killed by the starter at this point. Any helper
        // process that is still alive is an orphan of the old server and will never be reaped.
        UserServiceProcess.killOrphans();
    }

    @Override
    public String getUserServiceStartCmd(
            UserServiceRecord record, String key, String token, String packageName,
            String classname, String processNameSuffix, int callingUid, boolean use32Bits, boolean debug) {

        String appProcess = "/system/bin/app_process";
        if (use32Bits && new File("/system/bin/app_process32").exists()) {
            appProcess = "/system/bin/app_process32";
        }
        return ServiceStarter.commandForUserService(
                appProcess,
                ShizukuService.getManagerApplicationInfo().sourceDir,
                token, packageName, classname, processNameSuffix, callingUid, debug);
    }

    @Override
    public void onUserServiceRecordCreated(UserServiceRecord record, PackageInfo packageInfo) {
        super.onUserServiceRecordCreated(record, packageInfo);

        String packageName = packageInfo.packageName;
        ApkChangedListener listener = new ApkChangedListener() {
            @Override
            public void onApkChanged() {
                String newSourceDir = null;

                for (int userId : UserManagerCompat.getUserIdsNoThrow()) {
                    PackageInfo pi = PackageManagerApis.getPackageInfoNoThrow(packageName, 0, userId);
                    if (pi != null && pi.applicationInfo != null && pi.applicationInfo.sourceDir != null) {
                        newSourceDir = pi.applicationInfo.sourceDir;
                        break;
                    }
                }

                if (newSourceDir == null) {
                    LOGGER.v("remove record %s because package %s has been removed", record.token, packageName);
                    record.removeSelf();
                } else {
                    LOGGER.v("update apk listener for record %s since package %s is upgrading", record.token, packageName);
                    ApkChangedObservers.stop(this);
                    ApkChangedObservers.start(newSourceDir, this);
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

        // destroy() only talks to the client's service binder, it does not stop the app_process
        // helper. Kill the helper explicitly so a client death / unbind / server restart cannot
        // leave it running forever.
        UserServiceProcess.killByToken(record.token);
    }

    @Override
    public int addUserService(IShizukuServiceConnection conn, Bundle options, int callingApiVersion) {
        return super.addUserService(conn, optionsForCallingUser(options), callingApiVersion);
    }

    @Override
    public int removeUserService(IShizukuServiceConnection conn, Bundle options) {
        return super.removeUserService(conn, optionsForCallingUser(options));
    }

    /**
     * UserServiceManager identifies a user service by its package and class (or tag) only, and
     * binds the helper process to the user of the client that created it. A clone of the same app
     * in another user (for example a dual app in XSpace on user 999) is a different client, with
     * its own uid and data, but would be handed that helper, which it cannot use: every bind of
     * one instance then tears down the service the other instance is connected to.
     *
     * <p>Give every user but the primary one its own service by adding the user to the tag. The
     * key of the primary user stays what it has always been.</p>
     */
    private static Bundle optionsForCallingUser(Bundle options) {
        int userId = UserHandleCompat.getUserId(Binder.getCallingUid());
        if (options == null || userId == 0) {
            return options;
        }

        String identity = options.getString(ShizukuApiConstants.USER_SERVICE_ARG_TAG);
        if (identity == null) {
            ComponentName component = options.getParcelable(ShizukuApiConstants.USER_SERVICE_ARG_COMPONENT);
            identity = component != null ? component.getClassName() : null;
        }
        if (identity == null) {
            // Without a tag and a component the call is invalid; let UserServiceManager report it.
            return options;
        }

        Bundle copy = new Bundle(options);
        copy.putString(ShizukuApiConstants.USER_SERVICE_ARG_TAG, identity + "@user" + userId);
        return copy;
    }
}
