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

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import kotlin.collections.ArraysKt;
import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.server.util.UserHandleCompat;
import rikka.shizuku.server.util.Android17Compat;
import rikka.hidden.compat.adapter.ProcessObserverAdapter;
import rikka.hidden.compat.adapter.UidObserverAdapter;
import rikka.shizuku.server.util.Logger;

public class BinderSender {

    private static final Logger LOGGER = new Logger("BinderSender");

    private static final String PERMISSION_MANAGER = "moe.shizuku.manager.permission.MANAGER";
    private static final String PERMISSION = "moe.shizuku.manager.permission.API_V23";

    private static ShizukuService sShizukuService;
    /** Decides who gets the binder: questions to the package manager only, never to an app. */
    private static final ExecutorService BINDER_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shizuku-binder-sender");
        t.setDaemon(true);
        return t;
    });

    /**
     * Sends the binder to the manager, alone: a call into another app's provider can take as long
     * as that app wants, and must never keep the manager from being reached.
     */
    private static final ExecutorService MANAGER_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shizuku-binder-sender-manager");
        t.setDaemon(true);
        return t;
    });

    /** The apps a send is queued or running for, as "userId:packageName". */
    private static final Set<String> IN_FLIGHT = ConcurrentHashMap.newKeySet();

    /**
     * Sends asked for while one to the same app was going on, done once it ends: the app may have
     * restarted since, and that one gone to the process before.
     */
    private static final Map<String, Runnable> SEND_AGAIN = new HashMap<>();

    /** The send to [key] is over: starts the one asked for meanwhile, if any. */
    private static void onSendDone(String key) {
        Runnable again;
        synchronized (SEND_AGAIN) {
            IN_FLIGHT.remove(key);
            again = SEND_AGAIN.remove(key);
        }
        if (again != null) again.run();
    }

    private static final int CLIENT_THREADS = 4;
    private static final int CLIENT_QUEUE = 256;
    /** Threads a pool may grow to, one more for each app that holds one. */
    private static final int MAX_CLIENT_THREADS = 64;
    /** A send that has run this long is taken as one the app does not mean to answer. */
    private static final long HUNG_SEND_MS = 5 * 1000;

    /** The sends running now in each pool, each with when it started. */
    private static final Map<String, Long> CLIENT_RUNNING = new ConcurrentHashMap<>();
    private static final Map<String, Long> UNDECIDED_RUNNING = new ConcurrentHashMap<>();

    /** Looks at the pools again while sends wait in their queues. */
    private static final ScheduledExecutorService HUNG_CHECK = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shizuku-binder-sender-check");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean CLIENT_CHECK_SCHEDULED = new AtomicBoolean();
    private static final AtomicBoolean UNDECIDED_CHECK_SCHEDULED = new AtomicBoolean();

    /**
     * Sends the binder to the apps the user allowed. An app that does not answer holds one of these
     * threads, and never more than one: [IN_FLIGHT] keeps a second send to it from starting
     * meanwhile. Apps not allowed yet have threads of their own, [UNDECIDED_EXECUTOR]: any app can
     * name the permission, and apps that hold their threads must not keep the binder from those
     * the user chose.
     */
    private static final ThreadPoolExecutor CLIENT_EXECUTOR = newClientExecutor("shizuku-binder-sender-client");
    private static final ThreadPoolExecutor UNDECIDED_EXECUTOR = newClientExecutor("shizuku-binder-sender-undecided");

    private static ThreadPoolExecutor newClientExecutor(String name) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                CLIENT_THREADS, CLIENT_THREADS, 30, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(CLIENT_QUEUE), r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        }, (r, e) -> {
            // Dropped when the queue is full: nothing will run it, so it is not in flight anymore.
            if (r instanceof ClientSend) {
                forgetSend(((ClientSend) r).key);
                LOGGER.w("binder queue full, not sent to %s", ((ClientSend) r).key);
            }
        });
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    private static final class ClientSend implements Runnable {
        final String key;
        private final Runnable send;

        private final Map<String, Long> running;

        ClientSend(String key, Map<String, Long> running, Runnable send) {
            this.key = key;
            this.running = running;
            this.send = send;
        }

        @Override
        public void run() {
            running.put(key, SystemClock.elapsedRealtime());
            try {
                send.run();
            } catch (Throwable tr) {
                LOGGER.w(tr, "send binder to %s", key);
            } finally {
                running.remove(key);
                onSendDone(key);
            }
        }
    }


    /** A send that could not be made: with no thread or room for it, neither is the next one. */
    private static void forgetSend(String key) {
        synchronized (SEND_AGAIN) {
            IN_FLIGHT.remove(key);
            SEND_AGAIN.remove(key);
        }
    }

    /** Sends the binder to the manager of [userId], on the manager's own thread. */
    static void sendToManager(Runnable send) {
        MANAGER_EXECUTOR.execute(() -> {
            try {
                send.run();
            } catch (Throwable tr) {
                LOGGER.w(tr, "send binder to the manager");
            }
        });
    }

    /**
     * Sends the binder to [packageName] of [userId], unless a send to it is still going on.
     * [allowed]: the app is allowed, and is let out of Doze for it; the others are not.
     */
    static void sendToApp(String packageName, int userId, boolean allowed) {
        String key = userId + ":" + packageName;
        synchronized (SEND_AGAIN) {
            if (!IN_FLIGHT.add(key)) {
                LOGGER.v("binder for %s is still being sent, sent again after", key);
                SEND_AGAIN.put(key, () -> sendToApp(packageName, userId, allowed));
                return;
            }
        }
        try {
            ThreadPoolExecutor executor = allowed ? CLIENT_EXECUTOR : UNDECIDED_EXECUTOR;
            Map<String, Long> running = allowed ? CLIENT_RUNNING : UNDECIDED_RUNNING;
            resizeForHungSends(executor, running);
            executor.execute(new ClientSend(key, running, () ->
                    ShizukuService.sendBinderToUserApp(sShizukuService, packageName, userId, allowed)));
            scheduleHungCheck(executor, running, allowed ? CLIENT_CHECK_SCHEDULED : UNDECIDED_CHECK_SCHEDULED);
        } catch (Throwable tr) {
            forgetSend(key);
            LOGGER.w(tr, "queue binder for %s", key);
        }
    }

    /**
     * A call into an app's provider can't be timed out or interrupted: an app that does not answer
     * keeps its thread for as long as it likes. A few such apps would hold every thread, and no
     * other app would get the binder again. A thread held past [HUNG_SEND_MS] is given back with
     * a new one, up to [MAX_CLIENT_THREADS]; one app still holds one thread at most.
     */
    private static void resizeForHungSends(ThreadPoolExecutor executor, Map<String, Long> running) {
        long now = SystemClock.elapsedRealtime();
        int hung = 0;
        for (Long since : running.values()) {
            if (now - since > HUNG_SEND_MS) hung++;
        }
        int size = Math.min(CLIENT_THREADS + hung, MAX_CLIENT_THREADS);
        synchronized (executor) {
            if (size > executor.getMaximumPoolSize()) {
                executor.setMaximumPoolSize(size);
                executor.setCorePoolSize(size);
                LOGGER.w("%d binder sends are not answered, %d threads now", hung, size);
            } else if (size < executor.getCorePoolSize()) {
                executor.setCorePoolSize(size);
                executor.setMaximumPoolSize(size);
            }
        }
    }

    /**
     * While sends wait in [executor]'s queue, looks at it again once those running may have
     * become hung: otherwise a send queued behind apps that had not held their threads long
     * enough yet waited until another app started, which may be never.
     */
    private static void scheduleHungCheck(ThreadPoolExecutor executor, Map<String, Long> running, AtomicBoolean scheduled) {
        if (executor.getQueue().isEmpty() || !scheduled.compareAndSet(false, true)) {
            return;
        }
        HUNG_CHECK.schedule(() -> {
            scheduled.set(false);
            resizeForHungSends(executor, running);
            scheduleHungCheck(executor, running, scheduled);
        }, HUNG_SEND_MS + 100, TimeUnit.MILLISECONDS);
    }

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
            LOGGER.d("onUidActive: uid=%d", uid);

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
            // An app that stopped may have been uninstalled, or had its permission taken away in
            // the system settings, which stops it too.
            ShizukuService service = sShizukuService;
            if (service != null) {
                BINDER_EXECUTOR.execute(() -> {
                    try {
                        service.onUidGone(uid);
                    } catch (Throwable tr) {
                        LOGGER.w(tr, "onUidGone %d", uid);
                    }
                });
            }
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

                // The manager's own uid only: an app that takes its name after it was uninstalled
                // holds the permission too, as it declares it.
                if (granted && UserHandleCompat.getAppId(uid) == sShizukuService.getManagerAppId()) {
                    sendToManager(() -> ShizukuService.sendBinderToManger(sShizukuService, userId));
                    return;
                }
            } else if (ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                // Not to an app the user denied, which has no use for it.
                if (!sShizukuService.isDeniedUid(uid)) {
                    sendToApp(packageName, userId, sShizukuService.isAllowedUid(uid));
                }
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
