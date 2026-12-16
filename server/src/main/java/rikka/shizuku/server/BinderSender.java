package rikka.shizuku.server;

import static android.app.ActivityManagerHidden.UID_OBSERVER_ACTIVE;
import static android.app.ActivityManagerHidden.UID_OBSERVER_CACHED;
import static android.app.ActivityManagerHidden.UID_OBSERVER_GONE;
import static android.app.ActivityManagerHidden.UID_OBSERVER_IDLE;

import android.app.ActivityManagerHidden;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.TextUtils;

import androidx.annotation.RequiresApi;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import kotlin.collections.ArraysKt;
import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.server.util.Android17Compat;
import rikka.hidden.compat.adapter.ProcessObserverAdapter;
import rikka.hidden.compat.adapter.UidObserverAdapter;
import rikka.shizuku.server.util.Logger;

public class BinderSender {

    private static final Logger LOGGER = new Logger("BinderSender");

    private static final String PERMISSION_MANAGER = "moe.shizuku.manager.permission.MANAGER";
    private static final String PERMISSION = "moe.shizuku.manager.permission.API_V23";

    private static ShizukuService sShizukuService;
    private static final ExecutorService BINDER_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shizuku-binder-sender");
        t.setDaemon(true);
        return t;
    });

    private static class ProcessObserver extends ProcessObserverAdapter {

        private static final Set<Integer> PID_LIST = new HashSet<>();

        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities) throws RemoteException {
            LOGGER.d("onForegroundActivitiesChanged: pid=%d, uid=%d, foregroundActivities=%s", pid, uid, foregroundActivities ? "true" : "false");

            synchronized (PID_LIST) {
                if (!foregroundActivities || !PID_LIST.add(pid)) {
                    return;
                }
            }

            enqueueSendBinder(uid, pid);
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            LOGGER.d("onProcessDied: pid=%d, uid=%d", pid, uid);

            synchronized (PID_LIST) {
                PID_LIST.remove(pid);
            }
            // Nothing else says that an app has stopped before Android 8.
            if (Build.VERSION.SDK_INT < 26) {
                forgetUninterested(uid);
            }
        }

        @Override
        public void onProcessStateChanged(int pid, int uid, int procState) throws RemoteException {
            LOGGER.d("onProcessStateChanged: pid=%d, uid=%d, procState=%d", pid, uid, procState);

            synchronized (PID_LIST) {
                if (!PID_LIST.add(pid)) {
                    return;
                }
            }

            enqueueSendBinder(uid, pid);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    private static class UidObserver extends UidObserverAdapter {

        private static final Set<Integer> UID_LIST = new HashSet<>();

        @Override
        public void onUidActive(int uid) throws RemoteException {
            LOGGER.d("onUidCachedChanged: uid=%d", uid);

            uidStarts(uid);
        }

        @Override
        public void onUidCachedChanged(int uid, boolean cached) throws RemoteException {
            LOGGER.d("onUidCachedChanged: uid=%d, cached=%s", uid, Boolean.toString(cached));

            if (!cached) {
                uidStarts(uid);
            }
        }

        @Override
        public void onUidIdle(int uid, boolean disabled) throws RemoteException {
            LOGGER.d("onUidIdle: uid=%d, disabled=%s", uid, Boolean.toString(disabled));

            uidStarts(uid);
        }

        @Override
        public void onUidGone(int uid, boolean disabled) throws RemoteException {
            LOGGER.d("onUidGone: uid=%d, disabled=%s", uid, Boolean.toString(disabled));

            uidGone(uid);
        }

        private void uidStarts(int uid) throws RemoteException {
            synchronized (UID_LIST) {
                if (!UID_LIST.add(uid)) {
                    LOGGER.v("Uid %d already starts", uid);
                    return;
                }
                LOGGER.v("Uid %d starts", uid);
            }

            enqueueSendBinder(uid, -1);
        }

        private void uidGone(int uid) {
            forgetUninterested(uid);
            synchronized (UID_LIST) {
                if (UID_LIST.remove(uid)) {
                    LOGGER.v("Uid %d dead", uid);
                }
            }
        }
    }

    /**
     * The UIDs that were looked at and have no use for the binder, with when that was.
     *
     * Both observers report every app on the device, and each report was a question to the package
     * manager for each package of the UID, twice for one launch. Kept for as long as the UID runs
     * and for a minute at most: an update that adds the permission stops the app first.
     */
    private static final Map<Integer, Long> UNINTERESTED = new ConcurrentHashMap<>();
    private static final long UNINTERESTED_MS = 60 * 1000;

    /** Counts the apps that stopped, for a look at one that was still going on when it did. */
    private static final AtomicInteger STOPPED = new AtomicInteger();

    private static void forgetUninterested(int uid) {
        STOPPED.incrementAndGet();
        UNINTERESTED.remove(uid);
    }

    private static boolean isUninterested(int uid) {
        Long since = UNINTERESTED.get(uid);
        if (since == null) {
            return false;
        }
        if (SystemClock.elapsedRealtime() - since < UNINTERESTED_MS) {
            return true;
        }
        UNINTERESTED.remove(uid, since);
        return false;
    }

    private static void enqueueSendBinder(int uid, int pid) {
        if (isUninterested(uid)) {
            return;
        }
        BINDER_EXECUTOR.execute(() -> {
            try {
                sendBinder(uid, pid);
            } catch (Throwable tr) {
                LOGGER.w(tr, "sendBinder failed for uid=%d pid=%d", uid, pid);
            }
        });
    }

    private static void sendBinder(int uid, int pid) throws RemoteException {
        // Asked again here: the two observers' reports of one launch are both queued by now.
        if (isUninterested(uid))
            return;

        int stopped = STOPPED.get();
        List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(uid);
        if (packages.isEmpty())
            return;

        boolean interested = false;

        LOGGER.d("sendBinder to uid %d (pid %d): packages=%s", uid, pid, TextUtils.join(", ", packages));

        int userId = uid / 100000;
        for (String packageName : packages) {
            PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
            if (pi == null) {
                // Not an answer about the app, so not one to remember.
                interested = true;
                continue;
            }
            if (pi.requestedPermissions == null)
                continue;

            if (ArraysKt.contains(pi.requestedPermissions, PERMISSION_MANAGER)) {
                interested = true;
                boolean granted;
                if (pid == -1)
                    granted = Android17Compat.checkPermission(PERMISSION_MANAGER, uid) == PackageManager.PERMISSION_GRANTED;
                else
                    granted = ActivityManagerApis.checkPermission(PERMISSION_MANAGER, pid, uid) == PackageManager.PERMISSION_GRANTED;

                if (granted) {
                    ShizukuService.sendBinderToManger(sShizukuService, userId);
                    return;
                }
            } else if (ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                ShizukuService.sendBinderToUserApp(sShizukuService, packageName, userId);
                return;
            }
        }

        if (!interested) {
            UNINTERESTED.put(uid, SystemClock.elapsedRealtime());
            // Looked at before it stopped, so not true of what starts next. Checked after the put,
            // which leaves no moment for it to stop unnoticed.
            if (STOPPED.get() != stopped) {
                UNINTERESTED.remove(uid);
            }
        }
    }

    public static void register(ShizukuService shizukuService) {
        sShizukuService = shizukuService;

        try {
            ActivityManagerApis.registerProcessObserver(new ProcessObserver());
        } catch (Throwable tr) {
            LOGGER.e(tr, "registerProcessObserver");
        }

        if (Build.VERSION.SDK_INT >= 26) {
            int flags = UID_OBSERVER_GONE | UID_OBSERVER_IDLE | UID_OBSERVER_ACTIVE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                flags |= UID_OBSERVER_CACHED;
            }
            try {
                ActivityManagerApis.registerUidObserver(new UidObserver(), flags,
                        ActivityManagerHidden.PROCESS_STATE_UNKNOWN,
                        null);
            } catch (Throwable tr) {
                LOGGER.e(tr, "registerUidObserver");
            }
        }
    }
}
