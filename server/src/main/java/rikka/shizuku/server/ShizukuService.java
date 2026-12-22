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
import android.os.SystemClock;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import android.os.ParcelFileDescriptor;
import android.system.Os;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;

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

        boolean debug = false;
        String tokenFd = null;
        for (String arg : args) {
            if (arg.startsWith("--token-fd=")) {
                tokenFd = arg.substring("--token-fd=".length());
            } else if ("--debug".equals(arg)) {
                debug = true;
            }
        }
        if (!debug) {
            // Not readable or traceable by other processes of the same uid, which an app's
            // processes are: the start token is in this memory from here on.
            try {
                Os.prctl(4 /* PR_SET_DUMPABLE */, 0, 0, 0, 0);
            } catch (Throwable tr) {
                LOGGER.w(tr, "prctl(PR_SET_DUMPABLE)");
            }
        }
        if (tokenFd != null) {
            sStartToken = readStartToken(tokenFd);
        }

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

    /**
     * The token the manager gave the starter for this start, or null when the server was started
     * some other way (by hand, from a computer). The manager checks with it that the binder it
     * holds is this server's, and not that of another process of the same uid sent in its place.
     */
    private static volatile byte[] sStartToken;

    /**
     * Asks the starter, at the other end of the socket [fd], for the token: 64 hex digits. It is
     * given only when asked for, which is done once this process can't be looked into anymore. The
     * socket has a time limit on it from the starter. Null when no token comes.
     */
    private static byte[] readStartToken(String fd) {
        byte[] buf = new byte[64];
        int len = 0;
        try (ParcelFileDescriptor pfd = ParcelFileDescriptor.adoptFd(Integer.parseInt(fd))) {
            Os.write(pfd.getFileDescriptor(), new byte[]{1}, 0, 1);
            int n;
            while (len < buf.length && (n = Os.read(pfd.getFileDescriptor(), buf, len, buf.length - len)) > 0) {
                len += n;
            }
        } catch (Throwable tr) {
            LOGGER.w(tr, "read start token");
            return null;
        }
        if (len != buf.length) {
            LOGGER.w("start token cut short");
            return null;
        }
        LOGGER.i("started by the manager, with a start token");
        return buf;
    }

    /** HMAC-SHA256 of [nonce] with the start token, or null when there is no token. */
    @Nullable
    private static byte[] answerChallenge(byte[] nonce) {
        byte[] token = sStartToken;
        if (token == null) return null;
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(token, "HmacSHA256"));
            return mac.doFinal(nonce);
        } catch (Throwable tr) {
            LOGGER.w(tr, "answer challenge");
            return null;
        }
    }

    /** The manager's uid and signature as the server found them at its start. */
    private static volatile int sManagerUid = -1;
    private static volatile byte[] sManagerSignature;

    @SuppressWarnings("deprecation")
    private static final int GET_SIGNATURES = PackageManager.GET_SIGNATURES;

    /**
     * The manager's application info, or null when it is not installed in user 0, or when what
     * is installed under its name is not the manager this server started with: another app
     * installed after it was uninstalled. That one is given nothing, and its APK is never loaded.
     */
    public static ApplicationInfo getManagerApplicationInfo() {
        PackageInfo pi = Android17Compat.getPackageInfo(MANAGER_APPLICATION_ID, GET_SIGNATURES, 0);
        if (pi == null || pi.applicationInfo == null) {
            return null;
        }
        return isStartedManager(pi) ? pi.applicationInfo : null;
    }

    /** Whether [pi] is the manager this server started with, by uid and signature. */
    private static boolean isStartedManager(PackageInfo pi) {
        int uid = sManagerUid;
        byte[] signature = sManagerSignature;
        if (uid == -1) {
            return true;
        }
        // By app id, which is the same in every user.
        if (UserHandleCompat.getAppId(pi.applicationInfo.uid) != UserHandleCompat.getAppId(uid)) {
            return false;
        }
        return signature == null || java.util.Arrays.equals(signature, signatureOf(pi));
    }

    @SuppressWarnings("deprecation")
    private static byte[] signatureOf(PackageInfo pi) {
        if (pi.signatures == null || pi.signatures.length == 0 || pi.signatures[0] == null) {
            return null;
        }
        return pi.signatures[0].toByteArray();
    }

    /**
     * Whether an app other than the one this server started with is installed under the
     * manager's name. A lookup that fails is not proof of that.
     */
    private static boolean isManagerReplaced() {
        PackageInfo pi = Android17Compat.getPackageInfo(MANAGER_APPLICATION_ID, GET_SIGNATURES, 0);
        return pi != null && pi.applicationInfo != null && !isStartedManager(pi);
    }

    /**
     * Whether the package manager says the manager is not installed in user 0: its uid answers,
     * without the manager among its packages. Not a lookup that failed.
     */
    private static boolean isManagerUninstalled() {
        if (sManagerUid == -1) {
            return false;
        }
        List<String> packages = ShizukuConfigManager.packagesForUid(UserHandleCompat.getAppId(sManagerUid));
        return packages != null && !packages.contains(MANAGER_APPLICATION_ID);
    }

    /** Exits when the manager is not the one this server started with anymore. */
    private static void exitIfManagerReplaced() {
        if (isManagerReplaced()) {
            LOGGER.w("another app is installed as the manager in user 0, exiting...");
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
        }
    }

    /** The manager's app id, which is the same in every user. */
    int getManagerAppId() {
        return managerAppId;
    }

    /** How long a uid found to be the manager's is taken as such before it is looked at again. */
    private static final long MANAGER_CALLER_CHECK_MS = 10 * 1000;

    /** The uids found to be the manager's, each with when that is to be looked at again. */
    private final Map<Integer, Long> managerCallers = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Whether [uid] is the manager's. Its app id alone is not enough: once the manager is
     * uninstalled, the next app installed can be given the same app id, and until the server
     * notices the uninstall that app would be the manager, and allowed everything without being
     * asked. So the uid must also still have the manager's package, and the manager must not have
     * been replaced; that is asked again every few seconds.
     */
    boolean isManagerUid(int uid) {
        if (UserHandleCompat.getAppId(uid) != managerAppId) {
            return false;
        }
        long now = SystemClock.elapsedRealtime();
        Long until = managerCallers.get(uid);
        if (until != null && now < until) {
            return true;
        }
        List<String> packages = ShizukuConfigManager.packagesForUid(uid);
        if (packages == null) {
            // Not known now: a uid that was the manager's is still taken as such, no other.
            return until != null;
        }
        if (!packages.contains(MANAGER_APPLICATION_ID)) {
            managerCallers.remove(uid);
            LOGGER.w("uid %d has the manager's app id without being the manager", uid);
            if (isManagerUninstalled()) {
                LOGGER.w("manager app is uninstalled in user 0, exiting...");
                System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
            }
            return false;
        }
        exitIfManagerReplaced();
        managerCallers.put(uid, now + MANAGER_CALLER_CHECK_MS);
        return true;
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

        PackageInfo managerInfo = Android17Compat.getPackageInfo(MANAGER_APPLICATION_ID, GET_SIGNATURES, 0);
        if (managerInfo == null || managerInfo.applicationInfo == null) {
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
        }

        assert managerInfo != null;
        managerAppId = managerInfo.applicationInfo.uid;
        sManagerSignature = signatureOf(managerInfo);
        sManagerUid = managerAppId;

        configManager = getConfigManager();
        clientManager = getClientManager();

        watchManagerApk();
        mainHandler.postDelayed(managerCheck, MANAGER_CHECK_MS);

        BinderSender.register(this);
        registerPackageRemovedReceiver();

        // The manager first, on its own thread, and the apps after on theirs: a call into an app's
        // provider waits for that app, and the main thread runs the manager check and the user
        // service timeouts, which no app may hold up.
        BinderSender.sendToManager(this::sendBinderToManager);
        new Thread(() -> {
            // Asked before the binder is sent: unlocked in between, it is sent once more in vain.
            Set<Integer> locked = new HashSet<>();
            for (int userId : UsersCompat.getUserIdsNoThrow()) {
                if (Boolean.FALSE.equals(UsersCompat.isUserUnlocked(userId))) {
                    locked.add(userId);
                }
            }
            sendBinderToClient();
            if (!locked.isEmpty()) {
                sendBinderAfterUnlock(locked);
            }
        }, "shizuku-binder-sender-start").start();
    }

    /**
     * Sends the binder to the apps of each of [locked] again once that user or profile has been
     * unlocked. An app that runs before that, through a part of it that may, has no provider yet
     * to send to, and [BinderSender] looks at an app when it starts and not again.
     */
    private void sendBinderAfterUnlock(Set<Integer> locked) {
        LOGGER.i("users %s are locked, apps that run already are sent the binder again after the unlock", locked);
        long wait = 1000;
        while (!locked.isEmpty()) {
            List<Integer> unlocked = new ArrayList<>();
            try {
                Thread.sleep(wait);
                for (int userId : locked) {
                    if (Boolean.TRUE.equals(UsersCompat.isUserUnlocked(userId))) {
                        unlocked.add(userId);
                    }
                }
                if (!unlocked.isEmpty()) {
                    // Their providers are made just after the unlock.
                    Thread.sleep(2000);
                }
            } catch (InterruptedException e) {
                return;
            }
            for (int userId : unlocked) {
                sendBinderToClient(this, userId);
                locked.remove(userId);
            }
            // The device's own unlock is waited for closely. A second user or a paused profile may
            // stay locked for days, and may be gone by then.
            if (!locked.contains(0)) {
                locked.retainAll(UsersCompat.getUserIdsNoThrow());
            }
            wait = Math.min(wait + 1000, locked.contains(0) ? 10_000 : 60_000);
        }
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
            exitIfManagerReplaced();
            if (!packageRemovedReceiverRegistered) {
                forgetUninstalledUids();
            }
            if (getManagerApplicationInfo() != null) {
                misses = 0;
            } else if (isManagerUninstalled() || ++misses >= 2) {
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
        exitIfManagerReplaced();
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
        return isManagerUid(callingUid);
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
        if (isManagerUid(callingUid)) {
            return true;
        }
        // A record without the allowed flag is a permission that was denied or taken away:
        // revoking in the manager clears both flags. The platform may still hold the permission
        // when its own revoke failed, and must not answer for an app whose record says otherwise.
        Integer recorded = configManager.flagsOf(callingUid);
        if (recorded != null && (recorded & ConfigManager.FLAG_ALLOWED) == 0) {
            return false;
        }
        if (clientRecord == null && checkCallingPermission() == PackageManager.PERMISSION_GRANTED) {
            // An app that holds the permission (granted in the system settings, or asked for
            // with the platform's own request) and uses the binder without attaching. Recorded,
            // or it would be allowed where the manager does not list it, cannot revoke it, and
            // nothing ends what it starts when it is uninstalled.
            if (recorded == null && configManager.recordIfAbsent(callingUid,
                    PackageManagerApis.getPackagesForUidNoThrow(callingUid),
                    ConfigManager.FLAG_ALLOWED | ShizukuConfigManager.FLAG_PLATFORM_GRANTED)) {
                LOGGER.i("uid %d holds %s without having attached, recorded as allowed", callingUid, PERMISSION);
            }
            return true;
        }
        return false;
    }

    @Override
    protected int checkServerPermission(String permission, int uid) {
        // The platform's own call changed in Android 17; this asks every spelling known.
        return Android17Compat.checkPermission(permission, uid);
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
        enforceManagerPermission("attachUserService");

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
                && isManagerUid(callingUid);

        // The existing client is taken, not just looked for: a second attach from the same process
        // left clientRecord null, and the reply below dereferences it. Looked for and added under
        // one lock, or two attaches at once from one process would both add a record.
        // Before the client's record is made, which reads whether it is allowed.
        if (!isManager) {
            revokeIfRevokedInSystemSettings(callingUid, packages);
        }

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
        // A profile of any kind, a work profile, cloned apps or the private space: the manager is
        // usually not in it, and its user sees the dialog of the user it belongs to.
        boolean isProfile = userInfo != null && (BuildUtils.atLeast30() ?
                userInfo.userType != null && userInfo.userType.startsWith("android.os.usertype.profile.") :
                (userInfo.flags & UserInfo.FLAG_MANAGED_PROFILE) != 0);
        int dialogUserId = userId;
        if (isProfile) {
            int parent = UsersCompat.getProfileParentId(userInfo);
            if (parent == 0 || pi == null
                    || Android17Compat.getPackageInfo(MANAGER_APPLICATION_ID, 0, parent) != null) {
                dialogUserId = parent;
            }
        }
        if (pi == null && !isProfile) {
            LOGGER.w("Manager not found in user %d, which is no profile. Revoke permission", userId);
            clientRecord.dispatchRequestPermissionResult(requestCode, false);
            return;
        }

        // The server may start an activity from the background, where an app may not: the
        // dialog is put on the screen only for an app the user is using, not over whatever else
        // the user is doing when an app in the background asks. Asked before each dialog is
        // shown, the first or one shown again.
        boolean foreground = isInForeground(clientRecord.packageName, userId);
        // The dialog is the manager's: with no process of it left, a dialog shown is gone, as
        // when it is swiped away from recents with the manager's last task, and never answers.
        boolean managerRunning = isRunning(MANAGER_APPLICATION_ID, dialogUserId, PROCESS_STATE_NONEXISTENT);

        // One dialog per app at a time: another request while it is open is answered with it.
        // Without this an app could open dialog over dialog, as fast as it liked, from the
        // background, since the server starts the activity.
        String token;
        PendingPrompt pending;
        List<Map.Entry<Integer, PendingPrompt>> expired = Collections.emptyList();
        try {
        synchronized (pendingPrompts) {
            long now = SystemClock.elapsedRealtime();
            expired = evictExpiredPromptsLocked(now);
            pending = pendingPrompts.get(callingUid);
            if (pending != null && pending.tokens.size() > 0 && !managerRunning) {
                // Taken as dismissed, which it was: its requests are denied this once, and the
                // wait after a dismissal begins, this request included.
                LOGGER.w("permission dialog for uid %d is gone without an answer", callingUid);
                pendingPrompts.remove(callingUid);
                startPromptCooldownLocked(callingUid, now);
                List<Map.Entry<Integer, PendingPrompt>> gone = new ArrayList<>(expired);
                gone.add(new java.util.AbstractMap.SimpleImmutableEntry<>(callingUid, pending));
                expired = gone;
                pending = null;
            }
            if (pending == null) {
                if (!foreground) {
                    LOGGER.w("uid %d asked for the permission from the background, refused", callingUid);
                    clientRecord.dispatchRequestPermissionResult(requestCode, false);
                    return;
                }
                long[] cooldown = promptCooldowns.get(callingUid);
                if (cooldown != null && now < cooldown[0]) {
                    LOGGER.w("uid %d asked again within %d ms of its dialog being dismissed, refused",
                            callingUid, cooldown[0] - now);
                    clientRecord.dispatchRequestPermissionResult(requestCode, false);
                    return;
                }
                pending = new PendingPrompt(now);
                pendingPrompts.put(callingUid, pending);
            }
            boolean dialogOpen = pending.tokens.size() > 0 && now - pending.shownAt < PENDING_PROMPT_MS;
            if (!dialogOpen && !foreground) {
                // The dialog shown before has had no answer for a while, and may not be there
                // anymore: it is not shown again over another app, and this request is answered
                // now rather than left waiting for it.
                LOGGER.w("uid %d asked again for the permission from the background, refused", callingUid);
                clientRecord.dispatchRequestPermissionResult(requestCode, false);
                token = null;
            } else if (!pending.add(callingPid, requestCode)) {
                // Past what one dialog answers: an app asking in a loop. Refused, not kept.
                clientRecord.dispatchRequestPermissionResult(requestCode, false);
                token = null;
            } else if (dialogOpen) {
                LOGGER.v("permission dialog for uid %d is open already, request %d waits for it", callingUid, requestCode);
                token = null;
            } else {
                // A dialog that has had no answer for a while is shown again, with its own
                // token; the requests that waited for the first one are answered by either.
                token = pending.newToken(now);
            }
        }
        } finally {
            // Once the lock is let go, whichever way this ends.
            answerExpiredPrompts(expired);
        }
        if (token == null) {
            return;
        }

        // NEW_DOCUMENT: one dialog per app, so that a second app's request does not replace the
        // first one's dialog. Each app has one at a time, as above.
        Intent intent = new Intent(ServerConstants.REQUEST_PERMISSION_ACTION)
                .setPackage(MANAGER_APPLICATION_ID)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                .putExtra("uid", callingUid)
                .putExtra("pid", callingPid)
                .putExtra("requestCode", requestCode)
                .putExtra("applicationInfo", ai)
                .putExtra(ServerConstants.REQUEST_PERMISSION_TOKEN, token);
        try {
            ActivityManagerApis.startActivity(intent, null, dialogUserId);
        } catch (Throwable tr) {
            // No dialog came: the requests waiting for one are answered now, and not after it
            // was due, when the app asking would have been kept waiting and refused another go.
            LOGGER.w(tr, "could not open the permission dialog for uid %d", callingUid);
            boolean answer;
            synchronized (pendingPrompts) {
                answer = pendingPrompts.get(callingUid) == pending;
                if (answer) {
                    pendingPrompts.remove(callingUid);
                }
            }
            if (answer) {
                dispatchPendingPermissionResults(pending, false, clientManager.findClients(callingUid));
            }
        }
    }

    /**
     * Listens for apps being uninstalled, in every user: one uninstalled from a work profile only
     * keeps its APK, which the user services' APK watch waits for, and its record and user
     * services would stay until the server started again.
     */
    private void registerPackageRemovedReceiver() {
        IntentFilter filter = new IntentFilter(Intent.ACTION_PACKAGE_REMOVED);
        filter.addDataScheme("package");
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || intent.getData() == null
                        || intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                    return;
                }
                String packageName = intent.getData().getSchemeSpecificPart();
                int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
                if (packageName == null || uid < 0) {
                    return;
                }
                mainHandler.post(() -> onPackageRemoved(packageName, uid));
            }
        };
        // The package that goes with the server's uid: shell's, or root's as app ops names it.
        String callingPackage = callingPackage();
        try {
            ActivityManagerApis.registerReceiver(callingPackage, null, null, receiver, filter,
                    null, -1 /* UserHandle.USER_ALL */, 0);
            packageRemovedReceiverRegistered = true;
            LOGGER.i("listening for removed packages");
        } catch (Throwable tr) {
            // Looked for instead with the manager check, once a minute.
            LOGGER.w(tr, "could not listen for removed packages, looking for them every minute instead");
        }
    }

    private volatile boolean packageRemovedReceiverRegistered;

    /** Forgets every recorded uid that has no package anymore. */
    private void forgetUninstalledUids() {
        for (int uid : configManager.uids()) {
            List<String> packages = ShizukuConfigManager.packagesForUid(uid);
            // Not known now is not uninstalled: what the user allowed and denied is kept.
            if (packages == null || !packages.isEmpty()) {
                continue;
            }
            ShizukuConfig.PackageEntry entry = configManager.find(uid);
            if (entry != null) {
                forgetUninstalledUid(uid, entry);
            }
        }
    }

    private void onPackageRemoved(String packageName, int uid) {
        int userId = UserHandleCompat.getUserId(uid);
        LOGGER.i("package %s of user %d was removed", packageName, userId);
        if (MANAGER_APPLICATION_ID.equals(packageName) && userId == 0) {
            LOGGER.w("manager app is uninstalled in user 0, exiting...");
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND);
            return;
        }
        getUserServiceManager().removeUserServicesForPackage(userId, packageName);
        List<String> packages = ShizukuConfigManager.packagesForUid(uid);
        if (packages == null || !packages.isEmpty()) {
            return;
        }
        ShizukuConfig.PackageEntry entry = configManager.find(uid);
        if (entry != null) {
            forgetUninstalledUid(uid, entry);
        } else {
            // Not recorded, which is no proof that it started nothing.
            destroyProcessesOfUid(uid);
        }
    }

    /** How long an open permission dialog holds back another one for the same app. */
    private static final long PENDING_PROMPT_MS = 60 * 1000;
    /** How long a dialog's answer is taken: past this, its requests are let go unanswered. */
    private static final long PROMPT_EXPIRY_MS = 30 * 60 * 1000;
    /** Requests one dialog answers at most; any more are refused at once. */
    private static final int MAX_PROMPT_REQUESTS = 32;
    /** Dialogs shown for one request at most, so tokens for it at most. */
    private static final int MAX_PROMPT_TOKENS = 8;

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    /**
     * A permission request waiting for the user. Only an answer that carries one of its tokens is
     * taken: the dialog is exported to callers the platform trusts, and without them it could be
     * opened with any uid and any app name, and its answer recorded for that uid.
     */
    private static final class PendingPrompt {
        /** When a dialog for it was shown last. */
        long shownAt;
        /** When it was asked first. */
        final long since;
        /** The pid and request code of each request the dialog answers. */
        final List<int[]> requests = new ArrayList<>();
        final List<String> tokens = new ArrayList<>();

        PendingPrompt(long since) {
            this.since = since;
            this.shownAt = since;
        }

        /** Adds a request once; returns whether it is waiting now. */
        boolean add(int pid, int requestCode) {
            for (int[] request : requests) {
                if (request[0] == pid && request[1] == requestCode) {
                    return true;
                }
            }
            if (requests.size() >= MAX_PROMPT_REQUESTS) {
                return false;
            }
            requests.add(new int[]{pid, requestCode});
            return true;
        }

        String newToken(long now) {
            byte[] bytes = new byte[16];
            RANDOM.nextBytes(bytes);
            StringBuilder token = new StringBuilder();
            for (byte b : bytes) {
                token.append(String.format(java.util.Locale.ROOT, "%02x", b));
            }
            if (tokens.size() >= MAX_PROMPT_TOKENS) {
                tokens.remove(0);
            }
            tokens.add(token.toString());
            shownAt = now;
            return token.toString();
        }

        boolean hasToken(String token) {
            if (token == null) {
                return false;
            }
            for (String t : tokens) {
                if (java.security.MessageDigest.isEqual(t.getBytes(), token.getBytes())) {
                    return true;
                }
            }
            return false;
        }
    }

    private final Map<Integer, PendingPrompt> pendingPrompts = new HashMap<>();

    /** The wait after a first dismissal; it doubles with each one after, up to the longest. */
    private static final long PROMPT_COOLDOWN_MS = 10 * 1000;
    private static final long MAX_PROMPT_COOLDOWN_MS = 10 * 60 * 1000;

    /**
     * Per uid, until when it may not open a dialog again, and how many of its dialogs in a row
     * were dismissed without an answer. Guarded by [pendingPrompts]. A dialog put away with Home
     * or swiped from recents answers "denied this once", which ends it: without this wait, an app
     * could open it again at once, and again, until the user tapped Deny.
     */
    private final Map<Integer, long[]> promptCooldowns = new HashMap<>();

    /**
     * The process state of the app on the screen: the top one. Not a foreground service, which
     * runs without being on the screen, behind whatever app the user is in.
     */
    private static final int PROCESS_STATE_TOP = processState("PROCESS_STATE_TOP");

    /** The state of a package with no process. */
    private static final int PROCESS_STATE_NONEXISTENT = processState("PROCESS_STATE_NONEXISTENT");

    /** ActivityManager's [name] state, or -1 when it can't be read. */
    private static int processState(String name) {
        try {
            return ActivityManager.class.getField(name).getInt(null);
        } catch (Throwable tr) {
            LOGGER.w(tr, name);
            return -1;
        }
    }

    /**
     * The package the server calls the activity manager as: one of its own uid, or the activity
     * manager refuses the call, root's as app ops names it.
     */
    static String callingPackage() {
        return OsUtils.getUid() == 0 ? "root" : "com.android.shell";
    }

    /**
     * Whether [packageName] of [userId] is on the screen. False when that can't be told: the
     * dialog is not put over whatever the user is doing on the word of a call that failed.
     */
    private static boolean isInForeground(String packageName, int userId) {
        if (PROCESS_STATE_TOP != -1) {
            try {
                int state = ActivityManagerApis.getPackageProcessState(packageName, userId, callingPackage());
                return state >= 0 && state <= PROCESS_STATE_TOP;
            } catch (Throwable tr) {
                LOGGER.w(tr, "getPackageProcessState %s", packageName);
            }
        }
        // The focused task's top activity, from Android 12: the app the user is in.
        if (BuildUtils.atLeast31()) {
            try {
                android.app.ActivityTaskManager.RootTaskInfo info = ActivityManagerApis.getFocusedRootTaskInfo();
                if (info != null && info.topActivity != null) {
                    // TaskInfo.userId is hidden from the stubs.
                    return packageName.equals(info.topActivity.getPackageName())
                            && android.app.TaskInfo.class.getField("userId").getInt(info) == userId;
                }
            } catch (Throwable tr) {
                LOGGER.w(tr, "getFocusedRootTaskInfo");
            }
        }
        LOGGER.w("Can't tell whether %s is on the screen: taken as not", packageName);
        return false;
    }

    /**
     * Takes away the dialogs asked for longer ago than they may wait, and the waits after a
     * dismissal long over. Returns the dialogs, whose requests the caller answers, once it no
     * longer holds the lock: one whose activity died without a word would keep its app waiting.
     */
    private List<Map.Entry<Integer, PendingPrompt>> evictExpiredPromptsLocked(long now) {
        List<Map.Entry<Integer, PendingPrompt>> expired = null;
        Iterator<Map.Entry<Integer, PendingPrompt>> it = pendingPrompts.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, PendingPrompt> entry = it.next();
            if (now - entry.getValue().since > PROMPT_EXPIRY_MS) {
                if (expired == null) expired = new ArrayList<>();
                expired.add(new java.util.AbstractMap.SimpleImmutableEntry<>(entry.getKey(), entry.getValue()));
                it.remove();
            }
        }
        promptCooldowns.values().removeIf(cooldown -> now - cooldown[0] > PROMPT_EXPIRY_MS);
        return expired != null ? expired : Collections.emptyList();
    }

    /** A dialog of [uid] dismissed, not answered: the next one waits, longer each time. */
    private void startPromptCooldownLocked(int uid, long now) {
        long[] cooldown = promptCooldowns.get(uid);
        long count = cooldown == null ? 1 : cooldown[1] + 1;
        long wait = Math.min(PROMPT_COOLDOWN_MS << Math.min(count - 1, 16), MAX_PROMPT_COOLDOWN_MS);
        promptCooldowns.put(uid, new long[]{now + wait, count});
    }

    /** Answers "denied" to the requests of dialogs taken away unanswered. Not under the lock. */
    private void answerExpiredPrompts(List<Map.Entry<Integer, PendingPrompt>> expired) {
        for (Map.Entry<Integer, PendingPrompt> entry : expired) {
            LOGGER.w("permission dialog for uid %d had no answer, its requests are denied", entry.getKey());
            dispatchPendingPermissionResults(entry.getValue(), false, clientManager.findClients(entry.getKey()));
        }
    }

    /** Answers the requests [pending] holds, the one the dialog was for among them. */
    private void dispatchPendingPermissionResults(PendingPrompt pending, boolean allowed, List<ClientRecord> records) {
        List<int[]> requests = new ArrayList<>(pending.requests);
        for (int[] request : requests) {
            for (ClientRecord record : records) {
                if (record.pid == request[0]) {
                    record.dispatchRequestPermissionResult(request[1], allowed);
                }
            }
        }
    }

    @Override
    public void dispatchPermissionConfirmationResult(int requestUid, int requestPid, int requestCode, Bundle data) throws RemoteException {
        if (!isManagerUid(Binder.getCallingUid())) {
            LOGGER.w("dispatchPermissionConfirmationResult called not from the manager package");
            return;
        }

        if (data == null) {
            return;
        }

        // Only the answer to a dialog this server opened for this very request is taken.
        PendingPrompt pending;
        List<Map.Entry<Integer, PendingPrompt>> expired;
        synchronized (pendingPrompts) {
            expired = evictExpiredPromptsLocked(SystemClock.elapsedRealtime());
            pending = pendingPrompts.get(requestUid);
            boolean asked = false;
            if (pending != null && pending.hasToken(data.getString(ServerConstants.REQUEST_PERMISSION_TOKEN))) {
                for (int[] request : pending.requests) {
                    if (request[0] == requestPid && request[1] == requestCode) {
                        asked = true;
                        break;
                    }
                }
            }
            if (!asked) {
                LOGGER.w("dispatchPermissionConfirmationResult: no permission dialog was opened for uid=%d, pid=%d, requestCode=%d", requestUid, requestPid, requestCode);
                pending = null;
            } else {
                pendingPrompts.remove(requestUid);
            }

            if (pending == null) {
                // Nothing to answer: no wait is set or cleared either.
            } else if (!data.getBoolean(REQUEST_PERMISSION_REPLY_ALLOWED)
                    && data.getBoolean(REQUEST_PERMISSION_REPLY_IS_ONETIME)) {
                startPromptCooldownLocked(requestUid, SystemClock.elapsedRealtime());
            } else {
                promptCooldowns.remove(requestUid);
            }
        }
        answerExpiredPrompts(expired);
        if (pending == null) {
            return;
        }

        boolean allowed = data.getBoolean(REQUEST_PERMISSION_REPLY_ALLOWED);
        boolean onetime = data.getBoolean(REQUEST_PERMISSION_REPLY_IS_ONETIME);

        LOGGER.i("dispatchPermissionConfirmationResult: uid=%d, pid=%d, requestCode=%d, allowed=%s, onetime=%s",
                requestUid, requestPid, requestCode, Boolean.toString(allowed), Boolean.toString(onetime));

        List<ClientRecord> records = clientManager.findClients(requestUid);
        // Every package of the uid, from the platform: the permission is the uid's, and the
        // attached processes alone may be none, when the app ended while the dialog was open,
        // which left a record of no package, and an app allowed that the manager did not list.
        List<String> uidPackages = PackageManagerApis.getPackagesForUidNoThrow(requestUid);
        if (uidPackages.isEmpty()) {
            LOGGER.w("dispatchPermissionConfirmationResult: uid %d has no package anymore", requestUid);
            dispatchPendingPermissionResults(pending, false, records);
            return;
        }

        if (!onetime) {
            // Written down before the attached processes are told: a process that attaches in
            // between reads the record, and reads the answer instead of the state before it.
            configManager.update(requestUid, uidPackages, ConfigManager.MASK_PERMISSION, allowed ? ConfigManager.FLAG_ALLOWED : ConfigManager.FLAG_DENIED);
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
            }
        }
        dispatchPendingPermissionResults(pending, allowed, records);

        if (!onetime) {
            int userId = UserHandleCompat.getUserId(requestUid);
            boolean platformGranted = false;

            for (String packageName : uidPackages) {
                if (!allowed) {
                    onPermissionRevoked(userId, packageName);
                }
                if (!requestsPermission(packageName, userId)) {
                    continue;
                }

                // A denial has to reach the platform as well: only a grant was ever made here, so
                // an app denied after an earlier grant kept the runtime permission.
                try {
                    if (allowed) {
                        platformGranted |= Android17Compat.grantRuntimePermission(packageName, PERMISSION, userId);
                    } else {
                        Android17Compat.revokeRuntimePermission(packageName, PERMISSION, userId);
                    }
                } catch (Throwable e) {
                    LOGGER.w(e, "could not %s %s for %s", allowed ? "grant" : "revoke", PERMISSION, packageName);
                }
            }
            recordPlatformGrant(requestUid, allowed && platformGranted);
        }
    }

    /** Whether [packageName] of [userId] asks for the permission in its manifest. */
    private static boolean requestsPermission(String packageName, int userId) {
        PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
        return pi != null && pi.requestedPermissions != null && ArraysKt.contains(pi.requestedPermissions, PERMISSION);
    }

    /** Notes whether the platform holds the permission for [uid] as given from here. */
    private void recordPlatformGrant(int uid, boolean granted) {
        configManager.update(uid, null, ShizukuConfigManager.FLAG_PLATFORM_GRANTED,
                granted ? ShizukuConfigManager.FLAG_PLATFORM_GRANTED : 0);
    }

    /** Whether the user denied [uid], which is then sent nothing. */
    boolean isDeniedUid(int uid) {
        ShizukuConfig.PackageEntry entry = configManager.find(uid);
        return entry != null && entry.isDenied();
    }

    /** Whether [uid] is allowed now, as its record or else the platform's permission says. */
    boolean isAllowedUid(int uid) {
        return (getFlagsForUidInternal(uid, ConfigManager.MASK_PERMISSION, true) & ConfigManager.FLAG_ALLOWED) != 0;
    }

    /**
     * Takes away what [uid] was allowed when the platform does not hold the permission anymore
     * that it held as given from here: the user revoked it in the system settings. Returns
     * whether it did. Android stops the app's processes on such a revoke, so this is asked when
     * one attaches again and when the app has stopped.
     */
    private boolean revokeIfRevokedInSystemSettings(int uid, List<String> uidPackages) {
        ShizukuConfig.PackageEntry entry = configManager.find(uid);
        if (entry == null || !entry.isAllowed()
                || (entry.flags & ShizukuConfigManager.FLAG_PLATFORM_GRANTED) == 0) {
            return false;
        }
        int userId = UserHandleCompat.getUserId(uid);
        boolean requests = false;
        for (String packageName : uidPackages) {
            if (requestsPermission(packageName, userId)) {
                requests = true;
                break;
            }
        }
        if (!requests) {
            return false;
        }
        Integer held = Android17Compat.checkPermissionOrNull(PERMISSION, uid);
        if (held == null) {
            // Not known now, which is no revoke: it is asked again the next time.
            LOGGER.w("could not check %s of uid %d", PERMISSION, uid);
            return false;
        }
        if (held == PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        LOGGER.i("%s was revoked from uid %d in the system settings", PERMISSION, uid);
        updateFlagsForUidInternal(uid, ConfigManager.MASK_PERMISSION, 0, false);
        return true;
    }

    /**
     * An app stopped: when it was uninstalled, what it was allowed is forgotten and all it
     * started ends now, not at the next start of the server; when its permission was revoked in
     * the system settings, that is taken over.
     */
    void onUidGone(int uid) {
        destroyProcessesWithoutOwner(uid);
        ShizukuConfig.PackageEntry entry = configManager.find(uid);
        if (entry == null) {
            return;
        }
        List<String> uidPackages = ShizukuConfigManager.packagesForUid(uid);
        if (uidPackages == null) {
            // Not known now is not uninstalled: what the user allowed and denied is kept.
            return;
        }
        if (uidPackages.isEmpty()) {
            forgetUninstalledUid(uid, entry);
            return;
        }
        revokeIfRevokedInSystemSettings(uid, uidPackages);
    }

    private void forgetUninstalledUid(int uid, ShizukuConfig.PackageEntry entry) {
        LOGGER.i("uid %d has been uninstalled, removing its record", uid);
        configManager.remove(uid);
        configManager.flush();
        // Its dialog and its wait: a uid is given to another app in time.
        synchronized (pendingPrompts) {
            pendingPrompts.remove(uid);
            promptCooldowns.remove(uid);
        }
        int userId = UserHandleCompat.getUserId(uid);
        if (entry.packages != null) {
            for (String packageName : entry.packages) {
                onPermissionRevoked(userId, packageName);
            }
        }
        destroyProcessesOfUid(uid);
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
        if (!isManagerUid(Binder.getCallingUid())) {
            LOGGER.w("updateFlagsForUid is allowed to be called only from the manager");
            return 0;
        }
        return getFlagsForUidInternal(uid, mask, true);
    }

    @Override
    public void updateFlagsForUid(int uid, int mask, int value) throws RemoteException {
        if (!isManagerUid(Binder.getCallingUid())) {
            LOGGER.w("updateFlagsForUid is allowed to be called only from the manager");
            return;
        }
        // Only the permission flags: the others are the server's own.
        updateFlagsForUidInternal(uid, mask & ConfigManager.MASK_PERMISSION, value & ConfigManager.MASK_PERMISSION, true);
    }

    /** [packages], and the ones [uid]'s record names that it does not. */
    private List<String> packagesOfRevokedUid(int uid, List<String> packages) {
        List<String> all = new ArrayList<>(packages);
        synchronized (configManager) {
            ShizukuConfig.PackageEntry entry = configManager.find(uid);
            if (entry != null && entry.packages != null) {
                for (String packageName : entry.packages) {
                    if (!all.contains(packageName)) {
                        all.add(packageName);
                    }
                }
            }
        }
        return all;
    }

    /**
     * [forceStop]: whether a revoke stops the app's packages too. Not for one made in the system
     * settings, which Android has stopped the app for already, and which is found when the app
     * attaches again: stopping it then would end every start of it.
     */
    private void updateFlagsForUidInternal(int uid, int mask, int value, boolean forceStop) {
        int userId = UserHandleCompat.getUserId(uid);

        if ((mask & ConfigManager.MASK_PERMISSION) != 0) {
            boolean allowed = (value & ConfigManager.FLAG_ALLOWED) != 0;

            // Every package of the uid: the permission is the uid's, and one that does not name
            // it in its manifest (it got the binder another way) is allowed or revoked with it.
            List<String> uidPackages = PackageManagerApis.getPackagesForUidNoThrow(uid);

            // Written down before anything acts on it: a process that attaches in between reads
            // the record, and a revoked app that did so kept what it had. A revoke is saved at
            // once, or a server that died before the delayed write would give it back.
            configManager.update(uid, uidPackages, mask, value);
            if (!allowed) {
                configManager.flush();
            }

            List<ClientRecord> records = clientManager.findClients(uid);
            for (ClientRecord record : records) {
                record.allowed = allowed;
            }

            if (!allowed) {
                // With the packages the record has for it too: the package manager can answer
                // none for a moment, and the revoke would then leave its user services running.
                uidPackages = packagesOfRevokedUid(uid, uidPackages);
            }

            boolean platformGranted = false;
            for (String packageName : uidPackages) {
                if (!allowed) {
                    // Every package, attached now or not: a daemon user service outlives its
                    // client, and an app without a process now may start one any time.
                    if (forceStop) {
                        ActivityManagerApis.forceStopPackageNoThrow(packageName, userId);
                    }
                    onPermissionRevoked(userId, packageName);
                }
                if (!requestsPermission(packageName, userId)) {
                    continue;
                }
                try {
                    if (allowed) {
                        platformGranted |= Android17Compat.grantRuntimePermission(packageName, PERMISSION, userId);
                    } else {
                        Android17Compat.revokeRuntimePermission(packageName, PERMISSION, userId);
                    }
                } catch (Throwable e) {
                    LOGGER.w(e, "could not %s %s for %s", allowed ? "grant" : "revoke", PERMISSION, packageName);
                }
            }
            recordPlatformGrant(uid, allowed && platformGranted);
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
                // The record is the uid's, so it is every package of the uid's: one missing from
                // its list (a shared uid, or an app that ended while it was asked) is listed
                // too, or it would hold the permission where the user cannot see or revoke it.
                if (entry != null) {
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
        } else if (code == ServerConstants.BINDER_TRANSACTION_answerChallenge) {
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR);
            // Only the manager may ask: anyone else could relay the answer for a binder of its own.
            enforceManagerPermission("answerChallenge");
            byte[] nonce = data.createByteArray();
            if (nonce == null || nonce.length < 16 || nonce.length > 64) {
                throw new IllegalArgumentException("nonce of 16 to 64 bytes expected");
            }
            byte[] answer = answerChallenge(nonce);
            reply.writeNoException();
            reply.writeByteArray(answer);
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
    private static void sendBinderToClient(ShizukuService binder, int userId) {
        try {
            int nonexistent = processStateNonexistent();
            List<PackageInfo> packages = binder.configManager.takeClientsAtStart(userId);
            if (packages == null || packages.isEmpty()) {
                packages = InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_PERMISSIONS, userId);
            }
            for (PackageInfo pi : packages) {
                if (pi == null || pi.requestedPermissions == null)
                    continue;

                if (ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                    if (!isRunning(pi.packageName, userId, nonexistent)) {
                        LOGGER.v("not sending binder to %s in user %d, which is not running", pi.packageName, userId);
                        continue;
                    }
                    if (pi.applicationInfo != null && binder.isDeniedUid(pi.applicationInfo.uid)) {
                        continue;
                    }
                    boolean allowed = pi.applicationInfo != null
                            && binder.isAllowedUid(pi.applicationInfo.uid);
                    BinderSender.sendToApp(pi.packageName, userId, allowed);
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
            return ActivityManagerApis.getPackageProcessState(packageName, userId, callingPackage()) != nonexistent;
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
        // To the manager this server started with only, not an app installed under its name.
        PackageInfo pi = Android17Compat.getPackageInfo(MANAGER_APPLICATION_ID, GET_SIGNATURES, userId);
        if (pi == null || pi.applicationInfo == null) {
            return;
        }
        if (!isStartedManager(pi)) {
            LOGGER.w("not sending binder to %s in user %d, which is another app", MANAGER_APPLICATION_ID, userId);
            return;
        }
        if (sendBinderToUserApp(binder, MANAGER_APPLICATION_ID, userId, true) != SEND_PROVIDER_DEAD) {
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
        if (sendBinderToUserApp(binder, MANAGER_APPLICATION_ID, userId, true) == SEND_OK) {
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
    static int sendBinderToUserApp(Binder binder, String packageName, int userId, boolean tempWhitelist) {
        // Out of Doze for the call: only the manager and apps that are allowed, not every app
        // that names the permission in its manifest each time one of its processes starts.
        if (tempWhitelist) {
            try {
                DeviceIdleControllerApis.addPowerSaveTempWhitelistApp(packageName, 30 * 1000, userId,
                        316/* PowerExemptionManager#REASON_SHELL */, "shell");
                LOGGER.v("Add %d:%s to power save temp whitelist for 30s", userId, packageName);
            } catch (Throwable tr) {
                LOGGER.e(tr, "Failed to add %d:%s to power save temp whitelist", userId, packageName);
            }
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
                    removeContentProviderExternal(name, token, userId);
                } catch (Throwable tr) {
                    LOGGER.w(tr, "removeContentProviderExternal");
                }
            }
        }
    }

    private static volatile Method sRemoveProviderAsUser;
    private static volatile Method sActivityManagerAsInterface;

    /**
     * Lets go of a provider taken for [userId]. The call without a user releases it in the
     * caller's user, which for the server is always user 0: the provider of an app in a work
     * profile or another user was never let go, and kept its process, and one of user 0's taken
     * in its place when the app was in both.
     */
    private static void removeContentProviderExternal(String name, IBinder token, int userId) throws Throwable {
        if (userId != 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Method method = sRemoveProviderAsUser;
            if (method == null) {
                method = Class.forName("android.app.IActivityManager").getMethod(
                        "removeContentProviderExternalAsUser", String.class, IBinder.class, int.class);
                sRemoveProviderAsUser = method;
            }
            Method asInterface = sActivityManagerAsInterface;
            if (asInterface == null) {
                asInterface = Class.forName("android.app.IActivityManager$Stub")
                        .getMethod("asInterface", IBinder.class);
                sActivityManagerAsInterface = asInterface;
            }
            Object am = asInterface.invoke(null, ServiceManager.getService("activity"));
            try {
                method.invoke(am, name, token, userId);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
            return;
        }
        ActivityManagerApis.removeContentProviderExternal(name, token);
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
