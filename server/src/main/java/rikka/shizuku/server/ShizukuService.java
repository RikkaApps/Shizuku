package rikka.shizuku.server;

import rikka.shizuku.server.util.Android17Compat;
import rikka.shizuku.server.util.InstalledPackagesCompat;
import rikka.shizuku.server.util.UsersCompat;
import static android.Manifest.permission.ACCESS_LOCAL_NETWORK;
import static android.Manifest.permission.WRITE_SECURE_SETTINGS;
import static rikka.shizuku.ShizukuApiConstants.ATTACH_APPLICATION_API_VERSION;
import static rikka.shizuku.ShizukuApiConstants.ATTACH_APPLICATION_PACKAGE_NAME;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_PERMISSION_GRANTED;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_PATCH_VERSION;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_SECONTEXT;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_UID;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SERVER_VERSION;
import static rikka.shizuku.ShizukuApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE;
import static rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED;
import static rikka.shizuku.ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME;
import static rikka.shizuku.server.ServerConstants.MANAGER_APPLICATION_ID;
import static rikka.shizuku.server.ServerConstants.PERMISSION;

import android.content.Context;
import android.content.IContentProvider;
import android.content.Intent;
import android.app.ActivityManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.UserInfo;
import android.ddm.DdmHandleAppName;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Objects;

import kotlin.collections.ArraysKt;
import moe.shizuku.api.BinderContainer;
import moe.shizuku.common.util.BuildUtils;
import moe.shizuku.common.util.OsUtils;
import moe.shizuku.server.IShizukuApplication;
import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.DeviceIdleControllerApis;
import rikka.hidden.compat.PackageManagerApis;
import rikka.hidden.compat.UserManagerApis;
import rikka.parcelablelist.ParcelableListSlice;
import rikka.rish.RishConfig;
import rikka.shizuku.ShizukuApiConstants;
import rikka.shizuku.server.api.IContentProviderUtils;
import rikka.shizuku.server.util.HandlerUtil;
import rikka.shizuku.server.util.UserHandleCompat;

public class ShizukuService extends Service<ShizukuUserServiceManager, ShizukuClientManager, ShizukuConfigManager> {

    public static void main(String[] args) {
        DdmHandleAppName.setAppName("shizuku_server", 0);
        RishConfig.setLibraryPath(System.getProperty("shizuku.library.path"));

        Looper.prepareMainLooper();
        new ShizukuService();
        Looper.loop();
    }

    private static void waitSystemService(String name) {
        while (ServiceManager.getService(name) == null) {
            try {
                LOGGER.i("service " + name + " is not started, wait 1s.");
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                LOGGER.w(e.getMessage(), e);
            }
        }
    }

    public static ApplicationInfo getManagerApplicationInfo() {
        return Android17Compat.getApplicationInfo(MANAGER_APPLICATION_ID, 0, 0);
    }

    @SuppressWarnings({"FieldCanBeLocal"})
    private final Handler mainHandler = new Handler(Looper.myLooper());
    //private final Context systemContext = HiddenApiBridge.getSystemContext();
    private final ShizukuClientManager clientManager;
    private final ShizukuConfigManager configManager;
    private final int managerAppId;

    public ShizukuService() {
        super();

        HandlerUtil.setMainHandler(mainHandler);

        LOGGER.i("starting server...");

        waitSystemService("package");
        waitSystemService(Context.ACTIVITY_SERVICE);
        waitSystemService(Context.USER_SERVICE);
        waitSystemService(Context.APP_OPS_SERVICE);

        ApplicationInfo ai = getManagerApplicationInfo();
        if (ai == null) {
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
        }

        assert ai != null;
        managerAppId = ai.uid;

        configManager = getConfigManager();
        clientManager = getClientManager();

        watchManagerApk();
        mainHandler.postDelayed(managerCheck, MANAGER_CHECK_MS);

        BinderSender.register(this);

        mainHandler.post(() -> {
            sendBinderToClient();
            sendBinderToManager();
        });
    }

    /** How long to let an update or uninstall settle before the manager is looked up again. */
    private static final long MANAGER_APK_SETTLE_MS = 1500;
    /** Looks at an APK that is still being replaced for this many settle periods at most. */
    private static final int MANAGER_APK_MAX_TRIES = 40;

    private final ApkChangedListener managerApkListener = () ->
            mainHandler.postDelayed(() -> watchManagerApk(0), MANAGER_APK_SETTLE_MS);

    /**
     * How often the server makes sure the manager is still installed. The APK watch is not enough
     * on its own: SELinux does not let a server started over ADB watch the APK's folder on every
     * device (Android 17 on a Pixel denies it), and then nothing else would notice an uninstall.
     * One package manager call a minute, and none while the device sleeps.
     */
    private static final long MANAGER_CHECK_MS = 60 * 1000;

    private final Runnable managerCheck = new Runnable() {
        /** A lookup that failed also answers null: it takes two in a row to stop the server. */
        private int misses;

        @Override
        public void run() {
            if (getManagerApplicationInfo() != null) {
                misses = 0;
            } else if (++misses >= 2) {
                LOGGER.w("manager app is uninstalled in user 0, exiting...");
                System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
                return;
            }
            mainHandler.postDelayed(this, misses > 0 ? 5000 : MANAGER_CHECK_MS);
        }
    };

    private void watchManagerApk() {
        watchManagerApk(0);
    }

    /**
     * Watches the manager's APK, so that the server exits when the manager is uninstalled.
     *
     * The watch ends once the APK is deleted, and an update deletes it too: the APK as it is now is
     * then watched again, which may be in another folder. Without that, an uninstall that came
     * after an update went unnoticed and the server kept running with nobody to manage it.
     */
    private void watchManagerApk(int tries) {
        ApplicationInfo ai = getManagerApplicationInfo();
        if (ai == null) {
            LOGGER.w("manager app is uninstalled in user 0, exiting...");
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
            return;
        }
        ApkChangedObservers.stop(managerApkListener);
        // The package manager may still name the APK that was just deleted.
        if (ai.sourceDir != null && new File(ai.sourceDir).exists()
                && ApkChangedObservers.start(ai.sourceDir, managerApkListener)) {
            return;
        }
        if (tries + 1 >= MANAGER_APK_MAX_TRIES) {
            LOGGER.w("can't watch the manager's APK %s", ai.sourceDir);
            return;
        }
        mainHandler.postDelayed(() -> watchManagerApk(tries + 1), MANAGER_APK_SETTLE_MS);
    }

    @Override
    public ShizukuUserServiceManager onCreateUserServiceManager() {
        return new ShizukuUserServiceManager();
    }

    @Override
    public ShizukuClientManager onCreateClientManager() {
        return new ShizukuClientManager(getConfigManager());
    }

    @Override
    public ShizukuConfigManager onCreateConfigManager() {
        return new ShizukuConfigManager();
    }

    @Override
    public boolean checkCallerManagerPermission(String func, int callingUid, int callingPid) {
        return UserHandleCompat.getAppId(callingUid) == managerAppId;
    }

    private int checkCallingPermission() {
        try {
            return ActivityManagerApis.checkPermission(ServerConstants.PERMISSION,
                    Binder.getCallingPid(),
                    Binder.getCallingUid());
        } catch (Throwable tr) {
            LOGGER.w(tr, "checkCallingPermission");
            return PackageManager.PERMISSION_DENIED;
        }
    }

    @Override
    public boolean checkCallerPermission(String func, int callingUid, int callingPid, @Nullable ClientRecord clientRecord) {
        if (UserHandleCompat.getAppId(callingUid) == managerAppId) {
            return true;
        }
        // A record without the allowed flag is a permission that was denied or taken away:
        // revoking in the manager clears both flags. The platform may still hold the permission
        // when its own revoke failed, and must not answer for an app whose record says otherwise.
        ShizukuConfig.PackageEntry entry = configManager.find(callingUid);
        if (entry != null && !entry.isAllowed()) {
            return false;
        }
        if (clientRecord == null && checkCallingPermission() == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        return false;
    }

    @Override
    public void exit() {
        enforceManagerPermission("exit");
        LOGGER.i("exit");
        configManager.flush();
        System.exit(0);
    }

    @Override
    public void attachUserService(IBinder binder, Bundle options) {
        enforceManagerPermission("func");

        super.attachUserService(binder, options);
    }

    @Override
    public void attachApplication(IShizukuApplication application, Bundle args) {
        if (application == null || args == null) {
            return;
        }

        String requestPackageName = args.getString(ATTACH_APPLICATION_PACKAGE_NAME);
        if (requestPackageName == null) {
            return;
        }
        int apiVersion = args.getInt(ATTACH_APPLICATION_API_VERSION, -1);

        int callingPid = Binder.getCallingPid();
        int callingUid = Binder.getCallingUid();
        boolean isManager;
        ClientRecord clientRecord = null;

        List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid);
        if (!packages.contains(requestPackageName)) {
            LOGGER.w("Request package " + requestPackageName + "does not belong to uid " + callingUid);
            throw new SecurityException("Request package " + requestPackageName + "does not belong to uid " + callingUid);
        }

        // The name and the uid, not the name alone: right after the manager is replaced, an app
        // with its package name and another signature owns that name.
        isManager = MANAGER_APPLICATION_ID.equals(requestPackageName)
                && UserHandleCompat.getAppId(callingUid) == managerAppId;

        // The existing client is taken, not just looked for: a second attach from the same process
        // left clientRecord null, and the reply below dereferences it. Looked for and added under
        // one lock, or two attaches at once from one process would both add a record.
        synchronized (this) {
            clientRecord = clientManager.findClient(callingUid, callingPid);
            if (clientRecord == null) {
                clientRecord = clientManager.addClient(callingUid, callingPid, application, requestPackageName, apiVersion);
            }
        }
        if (clientRecord == null) {
            LOGGER.w("Add client failed");
            return;
        }

        LOGGER.d("attachApplication: %s %d %d", requestPackageName, callingUid, callingPid);

        int replyServerVersion = ShizukuApiConstants.SERVER_VERSION;
        if (apiVersion == -1) {
            // ShizukuBinderWrapper has adapted API v13 in dev.rikka.shizuku:api 12.2.0, however
            // attachApplication in 12.2.0 is still old, so that server treat the client as pre 13.
            // This finally cause transactRemote fails.
            // So we can pass 12 here to pretend we are v12 server.
            replyServerVersion = 12;
        }

        Bundle reply = new Bundle();
        reply.putInt(BIND_APPLICATION_SERVER_UID, OsUtils.getUid());
        reply.putInt(BIND_APPLICATION_SERVER_VERSION, replyServerVersion);
        reply.putString(BIND_APPLICATION_SERVER_SECONTEXT, OsUtils.getSELinuxContext());
        reply.putInt(BIND_APPLICATION_SERVER_PATCH_VERSION, ShizukuApiConstants.SERVER_PATCH_VERSION);
        if (!isManager) {
            reply.putBoolean(BIND_APPLICATION_PERMISSION_GRANTED, Objects.requireNonNull(clientRecord).allowed);
            reply.putBoolean(BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE, false);
        } else {
            if (!Android17Compat.grantRuntimePermission(MANAGER_APPLICATION_ID,
                    WRITE_SECURE_SETTINGS, UserHandleCompat.getUserId(callingUid))) {
                LOGGER.w("could not grant WRITE_SECURE_SETTINGS to the manager");
            }
            // Android 17: lets the manager find wireless debugging, on boot included, without
            // a device picker.
            if (Build.VERSION.SDK_INT >= 37 && !Android17Compat.grantRuntimePermission(MANAGER_APPLICATION_ID,
                    ACCESS_LOCAL_NETWORK, UserHandleCompat.getUserId(callingUid))) {
                LOGGER.w("could not grant ACCESS_LOCAL_NETWORK to the manager");
            }
        }
        try {
            application.bindApplication(reply);
        } catch (Throwable e) {
            LOGGER.w(e, "attachApplication");
        }
    }

    @Override
    public void showPermissionConfirmation(int requestCode, @NonNull ClientRecord clientRecord, int callingUid, int callingPid, int userId) {
        ApplicationInfo ai = Android17Compat.getApplicationInfo(clientRecord.packageName, 0, userId);
        if (ai == null) {
            // Answered, or the app waits for a dialog that is not coming.
            LOGGER.w("cannot find package %s of user %d to ask about", clientRecord.packageName, userId);
            clientRecord.dispatchRequestPermissionResult(requestCode, false);
            return;
        }

        PackageInfo pi = Android17Compat.getPackageInfo(MANAGER_APPLICATION_ID, 0, userId);
        UserInfo userInfo = UserManagerApis.getUserInfo(userId);
        boolean isWorkProfileUser = userInfo != null && (BuildUtils.atLeast30() ?
                "android.os.usertype.profile.MANAGED".equals(userInfo.userType) :
                (userInfo.flags & UserInfo.FLAG_MANAGED_PROFILE) != 0);
        if (pi == null && !isWorkProfileUser) {
            LOGGER.w("Manager not found in non work profile user %d. Revoke permission", userId);
            clientRecord.dispatchRequestPermissionResult(requestCode, false);
            return;
        }

        Intent intent = new Intent(ServerConstants.REQUEST_PERMISSION_ACTION)
                .setPackage(MANAGER_APPLICATION_ID)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                .putExtra("uid", callingUid)
                .putExtra("pid", callingPid)
                .putExtra("requestCode", requestCode)
                .putExtra("applicationInfo", ai);
        ActivityManagerApis.startActivityNoThrow(intent, null, isWorkProfileUser ? 0 : userId);
    }

    @Override
    public void dispatchPermissionConfirmationResult(int requestUid, int requestPid, int requestCode, Bundle data) throws RemoteException {
        if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
            LOGGER.w("dispatchPermissionConfirmationResult called not from the manager package");
            return;
        }

        if (data == null) {
            return;
        }

        boolean allowed = data.getBoolean(REQUEST_PERMISSION_REPLY_ALLOWED);
        boolean onetime = data.getBoolean(REQUEST_PERMISSION_REPLY_IS_ONETIME);

        LOGGER.i("dispatchPermissionConfirmationResult: uid=%d, pid=%d, requestCode=%d, allowed=%s, onetime=%s",
                requestUid, requestPid, requestCode, Boolean.toString(allowed), Boolean.toString(onetime));

        List<ClientRecord> records = clientManager.findClients(requestUid);

        if (!onetime) {
            // Written down before the attached processes are told: a process that attaches in
            // between reads the record, and reads the answer instead of the state before it.
            List<String> packages = new ArrayList<>();
            for (ClientRecord record : records) {
                packages.add(record.packageName);
            }
            configManager.update(requestUid, packages, ConfigManager.MASK_PERMISSION, allowed ? ConfigManager.FLAG_ALLOWED : ConfigManager.FLAG_DENIED);
            if (!allowed) {
                // Saved now and not in a while: a server that died before would come back with the
                // old record and give the permission back.
                configManager.flush();
            }
        }

        if (records.isEmpty()) {
            LOGGER.w("dispatchPermissionConfirmationResult: no client for uid %d was found", requestUid);
        } else {
            for (ClientRecord record : records) {
                record.allowed = allowed;
                if (record.pid == requestPid) {
                    record.dispatchRequestPermissionResult(requestCode, allowed);
                }
            }
        }

        if (!onetime) {
            int userId = UserHandleCompat.getUserId(requestUid);

            for (String packageName : PackageManagerApis.getPackagesForUidNoThrow(requestUid)) {
                PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
                if (pi == null || pi.requestedPermissions == null || !ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                    continue;
                }

                // A denial has to reach the platform as well: only a grant was ever made here, so
                // an app denied after an earlier grant kept the runtime permission.
                try {
                    if (allowed) {
                        Android17Compat.grantRuntimePermission(packageName, PERMISSION, userId);
                    } else {
                        Android17Compat.revokeRuntimePermission(packageName, PERMISSION, userId);
                    }
                } catch (Throwable e) {
                    LOGGER.w(e, "could not %s %s for %s", allowed ? "grant" : "revoke", PERMISSION, packageName);
                }
                if (!allowed) {
                    onPermissionRevoked(userId, packageName);
                }
            }
        }
    }

    private int  getFlagsForUidInternal(int uid, int mask, boolean allowRuntimePermission) {
        ShizukuConfig.PackageEntry entry = configManager.find(uid);
        if (entry != null) {
            return entry.flags & mask;
        }

        if (allowRuntimePermission && (mask & ConfigManager.MASK_PERMISSION) != 0) {
            int userId = UserHandleCompat.getUserId(uid);
            for (String packageName : PackageManagerApis.getPackagesForUidNoThrow(uid)) {
                PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
                if (pi == null || pi.requestedPermissions == null || !ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                    continue;
                }

                try {
                    if (Android17Compat.checkPermission(PERMISSION, uid) == PackageManager.PERMISSION_GRANTED) {
                        return ConfigManager.FLAG_ALLOWED;
                    }
                } catch (Throwable e) {
                    LOGGER.w("getFlagsForUid");
                }
            }
        }
        return 0;
    }

    @Override
    public int getFlagsForUid(int uid, int mask) {
        if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
            LOGGER.w("updateFlagsForUid is allowed to be called only from the manager");
            return 0;
        }
        return getFlagsForUidInternal(uid, mask, true);
    }

    @Override
    public void updateFlagsForUid(int uid, int mask, int value) throws RemoteException {
        if (UserHandleCompat.getAppId(Binder.getCallingUid()) != managerAppId) {
            LOGGER.w("updateFlagsForUid is allowed to be called only from the manager");
            return;
        }

        int userId = UserHandleCompat.getUserId(uid);

        if ((mask & ConfigManager.MASK_PERMISSION) != 0) {
            boolean allowed = (value & ConfigManager.FLAG_ALLOWED) != 0;

            List<String> packages = new ArrayList<>();
            for (String packageName : PackageManagerApis.getPackagesForUidNoThrow(uid)) {
                PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
                if (pi != null && pi.requestedPermissions != null && ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                    packages.add(packageName);
                }
            }

            // Written down before anything acts on it: a process that attaches in between reads
            // the record, and a revoked app that did so kept what it had. A revoke is saved at
            // once, or a server that died before the delayed write would give it back.
            configManager.update(uid, packages, mask, value);
            if (!allowed) {
                configManager.flush();
            }

            List<ClientRecord> records = clientManager.findClients(uid);
            for (ClientRecord record : records) {
                if (allowed) {
                    record.allowed = true;
                } else {
                    record.allowed = false;
                    ActivityManagerApis.forceStopPackageNoThrow(record.packageName, userId);
                    onPermissionRevoked(userId, record.packageName);
                }
            }

            for (String packageName : packages) {
                try {
                    if (allowed) {
                        Android17Compat.grantRuntimePermission(packageName, PERMISSION, userId);
                    } else {
                        Android17Compat.revokeRuntimePermission(packageName, PERMISSION, userId);
                    }
                } catch (Throwable e) {
                    LOGGER.w(e, "could not %s %s for %s", allowed ? "grant" : "revoke", PERMISSION, packageName);
                }
                // User services are stopped for every package of the uid, not only for those
                // with a process attached right now: a daemon service outlives its client.
                if (!allowed) {
                    onPermissionRevoked(userId, packageName);
                }
            }
            // And the processes and rish sessions it started, with all they started in turn:
            // force-stopping the app leaves those running.
            if (!allowed) {
                destroyProcessesOfUid(uid);
            }
        } else {
            configManager.update(uid, null, mask, value);
        }
    }

    private void onPermissionRevoked(int userId, String packageName) {
        // TODO add runtime permission listener
        getUserServiceManager().removeUserServicesForPackage(userId, packageName);
    }

    /**
     * The apps that use Shizuku, for the manager's list, and in [flagsOut] (when not null) each
     * one's permission flags as getFlagsForUid gives them: sent with the list, so the manager
     * does not ask again once per app.
     */
    private ParcelableListSlice<PackageInfo> getApplications(int userId, @Nullable List<Integer> flagsOut) {
        List<PackageInfo> list = new ArrayList<>();
        Map<Integer, Integer> flagsByUid = new HashMap<>();
        List<Integer> users = new ArrayList<>();
        if (userId == -1) {
            users.addAll(UsersCompat.getUserIdsNoThrow());
        } else {
            users.add(userId);
        }

        for (int user : users) {
            for (PackageInfo pi : InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_META_DATA | PackageManager.GET_PERMISSIONS, user)) {
                if (Objects.equals(MANAGER_APPLICATION_ID, pi.packageName)) continue;
                if (pi.applicationInfo == null) continue;

                int uid = pi.applicationInfo.uid;
                int flags = 0;
                ShizukuConfig.PackageEntry entry = configManager.find(uid);
                if (entry != null) {
                    if (entry.packages != null && !entry.packages.contains(pi.packageName))
                        continue;
                    flags = entry.flags & ConfigManager.MASK_PERMISSION;
                }

                boolean listed = flags != 0 || (pi.applicationInfo.metaData != null
                        && pi.applicationInfo.metaData.getBoolean("moe.shizuku.client.V3_SUPPORT", false)
                        && pi.requestedPermissions != null
                        && ArraysKt.contains(pi.requestedPermissions, PERMISSION));
                if (!listed) continue;
                list.add(pi);
                if (flagsOut != null) {
                    Integer uidFlags = flagsByUid.get(uid);
                    if (uidFlags == null) {
                        uidFlags = getFlagsForUidInternal(uid, ConfigManager.MASK_PERMISSION, true);
                        flagsByUid.put(uid, uidFlags);
                    }
                    flagsOut.add(uidFlags);
                }
            }

        }
        return new ParcelableListSlice<>(list);
    }

    @Override
    public boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        //LOGGER.d("transact: code=%d, calling uid=%d", code, Binder.getCallingUid());
        if (code == ServerConstants.BINDER_TRANSACTION_getApplications) {
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR);
            // The list of every app that uses Shizuku, with its permissions, is the manager's.
            enforceManagerPermission("getApplications");
            int userId = data.readInt();
            List<Integer> appFlags = new ArrayList<>();
            ParcelableListSlice<PackageInfo> result = getApplications(userId, appFlags);
            reply.writeNoException();
            result.writeToParcel(reply, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            // After the list, where an older manager does not read: one per app, in its order.
            int[] flagArray = new int[appFlags.size()];
            for (int i = 0; i < flagArray.length; i++) flagArray[i] = appFlags.get(i);
            reply.writeIntArray(flagArray);
            return true;
        }
        return super.onTransact(code, data, reply, flags);
    }

    void sendBinderToClient() {
        for (int userId : UsersCompat.getUserIdsNoThrow()) {
            sendBinderToClient(this, userId);
        }
    }

    /**
     * Sends the binder to every app of [userId] that asks for it and is running now.
     *
     * An app that is not running is left alone: sending would start its process, and
     * [BinderSender] sends the binder to each app when one of its processes starts.
     */
    private static void sendBinderToClient(Binder binder, int userId) {
        try {
            int nonexistent = processStateNonexistent();
            for (PackageInfo pi : InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_PERMISSIONS, userId)) {
                if (pi == null || pi.requestedPermissions == null)
                    continue;

                if (ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                    if (!isRunning(pi.packageName, userId, nonexistent)) {
                        LOGGER.v("not sending binder to %s in user %d, which is not running", pi.packageName, userId);
                        continue;
                    }
                    sendBinderToUserApp(binder, pi.packageName, userId);
                }
            }
        } catch (Throwable tr) {
            LOGGER.e("exception when call getInstalledPackages", tr);
        }
    }

    /** ActivityManager's state for an app without a process, or -1 when it can't be read. */
    private static int processStateNonexistent() {
        try {
            return ActivityManager.class.getField("PROCESS_STATE_NONEXISTENT").getInt(null);
        } catch (Throwable tr) {
            LOGGER.w(tr, "PROCESS_STATE_NONEXISTENT");
            return -1;
        }
    }

    /** Whether the app has a process now. True when that can't be told, which sends as before. */
    private static boolean isRunning(String packageName, int userId, int nonexistent) {
        if (nonexistent == -1) {
            return true;
        }
        try {
            return ActivityManagerApis.getPackageProcessState(packageName, userId, "com.android.shell") != nonexistent;
        } catch (Throwable tr) {
            LOGGER.w(tr, "getPackageProcessState %s", packageName);
            return true;
        }
    }

    void sendBinderToManager() {
        sendBinderToManger(this);
    }

    private static void sendBinderToManger(Binder binder) {
        for (int userId : UsersCompat.getUserIdsNoThrow()) {
            sendBinderToManger(binder, userId);
        }
    }

    static void sendBinderToManger(Binder binder, int userId) {
        if (sendBinderToUserApp(binder, MANAGER_APPLICATION_ID, userId) != SEND_PROVIDER_DEAD) {
            return;
        }
        // For unknown reason, sometimes this could happens. Kill Shizuku app and try again could
        // work. Only Shizuku itself is stopped like that: for any other app, a force stop cancels
        // its alarms and jobs, which it would not get back until it is opened again.
        ActivityManagerApis.forceStopPackageNoThrow(MANAGER_APPLICATION_ID, userId);
        LOGGER.e("kill %s in user %d and try again", MANAGER_APPLICATION_ID, userId);
        try {
            Thread.sleep(1000);
        } catch (InterruptedException ignored) {
        }
        if (sendBinderToUserApp(binder, MANAGER_APPLICATION_ID, userId) == SEND_OK) {
            LOGGER.e("retry works");
        }
    }

    private static final int SEND_OK = 0;
    private static final int SEND_FAILED = 1;
    private static final int SEND_PROVIDER_DEAD = 2;

    /**
     * Sends the binder to the app's provider, once.
     *
     * An app whose provider is dead is skipped: its process is going away, and [BinderSender]
     * sends the binder again when the next one starts.
     */
    static int sendBinderToUserApp(Binder binder, String packageName, int userId) {
        try {
            DeviceIdleControllerApis.addPowerSaveTempWhitelistApp(packageName, 30 * 1000, userId,
                    316/* PowerExemptionManager#REASON_SHELL */, "shell");
            LOGGER.v("Add %d:%s to power save temp whitelist for 30s", userId, packageName);
        } catch (Throwable tr) {
            LOGGER.e(tr, "Failed to add %d:%s to power save temp whitelist", userId, packageName);
        }

        String name = packageName + ".shizuku";
        IContentProvider provider = null;

        /*
         When we pass IBinder through binder (and really crossed process), the receive side (here is system_server process)
         will always get a new instance of android.os.BinderProxy.

         In the implementation of getContentProviderExternal and removeContentProviderExternal, received
         IBinder is used as the key of a HashMap. But hashCode() is not implemented by BinderProxy, so
         removeContentProviderExternal will never work.

         Luckily, we can pass null. When token is token, count will be used.
         */
        IBinder token = null;

        try {
            provider = ActivityManagerApis.getContentProviderExternal(name, userId, token, name);
            if (provider == null) {
                LOGGER.e("provider is null %s %d", name, userId);
                return SEND_FAILED;
            }
            if (!provider.asBinder().pingBinder()) {
                LOGGER.e("provider is dead %s %d", name, userId);
                return SEND_PROVIDER_DEAD;
            }

            Bundle extra = new Bundle();
            extra.putParcelable("moe.shizuku.privileged.api.intent.extra.BINDER", new BinderContainer(binder));

            Bundle reply = IContentProviderUtils.callCompat(provider, null, name, "sendBinder", null, extra);
            if (reply != null) {
                LOGGER.i("send binder to user app %s in user %d", packageName, userId);
                return SEND_OK;
            }
            LOGGER.w("failed to send binder to user app %s in user %d", packageName, userId);
            return SEND_FAILED;
        } catch (Throwable tr) {
            LOGGER.e(tr, "failed send binder to user app %s in user %d", packageName, userId);
            return SEND_FAILED;
        } finally {
            if (provider != null) {
                try {
                    ActivityManagerApis.removeContentProviderExternal(name, token);
                } catch (Throwable tr) {
                    LOGGER.w(tr, "removeContentProviderExternal");
                }
            }
        }
    }

    // ------ Sui only ------

    @Override
    public void dispatchPackageChanged(Intent intent) throws RemoteException {

    }

    @Override
    public boolean isHidden(int uid) throws RemoteException {
        return false;
    }
}
