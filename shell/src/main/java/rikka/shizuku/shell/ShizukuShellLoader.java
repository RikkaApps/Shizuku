package rikka.shizuku.shell;

import android.app.ActivityManagerNative;
import android.app.IActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.system.Os;
import android.text.TextUtils;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Objects;

import dalvik.system.BaseDexClassLoader;
import rikka.hidden.compat.PackageManagerApis;
import stub.dalvik.system.VMRuntimeHidden;

public class ShizukuShellLoader {

    private static String[] args;
    private static String callingPackage;
    private static Handler handler;
    private static Runnable timeoutRunnable;

    /** The manager has the request, by either way: it is not made again. */
    private static volatile boolean requestReceived;
    /** The binder was given already. Used on the main thread only. */
    private static boolean answered;

    /** How long the broadcast has to arrive before the manager is asked through its activity. */
    private static final long BROADCAST_WAIT_MS = 1500;

    private static final String MANAGER_APPLICATION_ID = "moe.shizuku.privileged.api";

    /** What takes the request in the manager, disabled while the user has not turned rish on. */
    private static final String MANAGER_RECEIVER = "moe.shizuku.manager.receiver.ShizukuReceiver";

    private static final long ANSWER_TIMEOUT_MS = 5000;
    /** When the manager looks as if rish is off in it: one of another version may still answer. */
    private static final long ANSWER_TIMEOUT_OFF_MS = 3000;

    private static final String RISH_IS_OFF = "Shizuku does not let terminal apps connect. " +
            "To allow it, open the Shizuku app, tap \"Use Shizuku in terminal apps\" " +
            "and turn on \"Let terminal apps connect\".";

    /**
     * The state of the manager's receiver, as in PackageManager.COMPONENT_ENABLED_STATE_*, or -1
     * when it can't be read.
     */
    private static int managerReceiverState() {
        try {
            Object pm = Class.forName("android.content.pm.IPackageManager$Stub")
                    .getMethod("asInterface", IBinder.class)
                    .invoke(null, ServiceManager.getService("package"));
            return (Integer) Class.forName("android.content.pm.IPackageManager")
                    .getMethod("getComponentEnabledSetting", ComponentName.class, int.class)
                    .invoke(pm, new ComponentName(MANAGER_APPLICATION_ID, MANAGER_RECEIVER), Os.getuid() / 100000);
        } catch (Throwable tr) {
            return -1;
        }
    }

    private static final Binder receiverBinder = new Binder() {

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code == 1) {
                // Only the manager may answer: any app can call this binder once it has it, and
                // the APK path it sends is loaded as code into this process.
                int callingUid = Binder.getCallingUid();
                var packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid);
                if (!packages.contains(MANAGER_APPLICATION_ID)) {
                    throw new SecurityException("Unauthorized binder sender uid " + callingUid);
                }

                requestReceived = true;
                IBinder binder = data.readStrongBinder();
                data.readString(); // the path sent over IPC is not trusted; it is looked up here
                ApplicationInfo ai = applicationInfo(MANAGER_APPLICATION_ID, Os.getuid() / 100000);
                if (ai == null && Os.getuid() >= 100000) {
                    ai = applicationInfo(MANAGER_APPLICATION_ID, 0);
                }
                String sourceDir = ai != null ? ai.sourceDir : null;

                if (binder != null && sourceDir != null) {
                    handler.post(() -> onBinderReceived(binder, sourceDir));
                } else {
                    System.err.println("Server is not running");
                    System.err.flush();
                    System.exit(1);
                }
                return true;
            } else if (code == 2) {
                // The request has arrived, and its answer follows.
                requestReceived = true;
                return true;
            }
            return super.onTransact(code, data, reply, flags);
        }
    };

    /**
     * The application info of a package, or null when it is not there or cannot be read.
     *
     * Android 17 added a device id to this call on some platforms, and calling the signature that
     * is gone is an Error, not an exception: thrown on a binder thread, it ended the shell without
     * a word. The other spelling is tried then.
     */
    private static ApplicationInfo applicationInfo(String packageName, int userId) {
        try {
            // The throwing call: the no-throw one catches the missing method too, and returned
            // null where the other spelling was meant to be tried.
            return PackageManagerApis.getApplicationInfo(packageName, 0, userId);
        } catch (RemoteException | RuntimeException e) {
            return null;
        } catch (LinkageError e) {
            try {
                Object pm = Class.forName("android.content.pm.IPackageManager$Stub")
                        .getMethod("asInterface", IBinder.class)
                        .invoke(null, ServiceManager.getService("package"));
                for (Method method : Class.forName("android.content.pm.IPackageManager").getMethods()) {
                    Class<?>[] types = method.getParameterTypes();
                    if (method.getName().equals("getApplicationInfo") && types.length == 4
                            && types[0] == String.class && types[1] == long.class
                            && types[2] == int.class && types[3] == int.class) {
                        return (ApplicationInfo) method.invoke(pm, packageName, 0L, 0 /* default device */, userId);
                    }
                }
            } catch (Throwable tr) {
                tr.printStackTrace(System.err);
                System.err.flush();
            }
            return null;
        }
    }

    private static void requestForBinder() throws RemoteException {
        Bundle data = new Bundle();
        data.putBinder("binder", receiverBinder);

        Intent intent = new Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                .setPackage(MANAGER_APPLICATION_ID)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                .putExtra("data", data);

        IBinder amBinder = ServiceManager.getService("activity");
        IActivityManager am;
        if (Build.VERSION.SDK_INT >= 26) {
            am = IActivityManager.Stub.asInterface(amBinder);
        } else {
            am = ActivityManagerNative.asInterface(amBinder);
        }

        // broadcastIntent will fail on Android 8.x
        //  com.android.server.am.ActivityManagerService.isInstantApp(ActivityManagerService.java:18547)
        //  com.android.server.am.ActivityManagerService.broadcastIntentLocked(ActivityManagerService.java:18972)
        //  com.android.server.am.ActivityManagerService.broadcastIntent(ActivityManagerService.java:19703)
        //
        try {
            // Sent in the user the shell runs in: a terminal app in a work profile or another
            // user may not send to user 0, and the manager it asks is its own user's.
            am.broadcastIntent(null, intent, null, null, 0, null, null,
                    null, -1, null, true, false, Os.getuid() / 100000);

            // From Android 16 on some builds report the broadcast as sent and never deliver it.
            // The manager's activity takes the same request. It is not opened where the broadcast
            // did arrive: the manager says so at once, also when it has to wait for the server.
            if (Build.VERSION.SDK_INT >= 36) {
                handler.postDelayed(() -> {
                    if (answered || requestReceived) {
                        return;
                    }
                    try {
                        am.startActivityAsUser(null, callingPackage,
                                new Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                                        .setPackage(MANAGER_APPLICATION_ID)
                                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        .putExtra("data", data),
                                null, null, null, 0, 0, null, null, Os.getuid() / 100000);
                    } catch (Throwable tr) {
                        tr.printStackTrace(System.err);
                        System.err.flush();
                    }
                }, BROADCAST_WAIT_MS);
            }
        } catch (Throwable e) {
            if ((Build.VERSION.SDK_INT != Build.VERSION_CODES.O && Build.VERSION.SDK_INT != Build.VERSION_CODES.O_MR1)
                    || !Objects.equals(e.getMessage(), "Calling application did not provide package name")) {
                throw e;
            }

            System.err.println("broadcastIntent fails on Android 8.0 or 8.1, fallback to startActivity");
            System.err.flush();

            Intent activityIntent = Intent.createChooser(
                    new Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                            .setPackage(MANAGER_APPLICATION_ID)
                            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
                            .putExtra("data", data),
                    "Request binder from Shizuku"
            );

            am.startActivityAsUser(null, callingPackage, activityIntent, null, null, null, 0, 0, null, null, Os.getuid() / 100000);
        }
    }

    private static void onBinderReceived(IBinder binder, String sourceDir) {
        // Asked for twice, it may come twice: one shell only.
        if (answered) {
            return;
        }
        answered = true;

        // Answered: the timeout would otherwise end the shell five seconds after it started.
        if (timeoutRunnable != null) {
            handler.removeCallbacks(timeoutRunnable);
            timeoutRunnable = null;
        }

        int slash = sourceDir.lastIndexOf('/');
        if (slash <= 0) {
            abort("Invalid manager APK path");
        }
        var base = sourceDir.substring(0, slash);
        String librarySearchPath = base + "/lib/" + VMRuntimeHidden.getRuntime().vmInstructionSet();
        String systemLibrarySearchPath = System.getProperty("java.library.path");
        if (!TextUtils.isEmpty(systemLibrarySearchPath)) {
            librarySearchPath += File.pathSeparatorChar + systemLibrarySearchPath;
        }

        try {
            var classLoader = new BaseDexClassLoader(sourceDir, null, librarySearchPath, ClassLoader.getSystemClassLoader());
            Class<?> cls = classLoader.loadClass("moe.shizuku.manager.shell.Shell");
            cls.getDeclaredMethod("main", String[].class, String.class, IBinder.class, Handler.class)
                    .invoke(null, args, callingPackage, binder, handler);
        } catch (ClassNotFoundException tr) {
            System.err.println("Class not found");
            System.err.println("Make sure you have Shizuku v12.0.0 or above installed");
            System.err.flush();
            System.exit(1);
        } catch (Throwable tr) {
            tr.printStackTrace(System.err);
            System.err.flush();
            System.exit(1);
        }
    }

    public static void main(String[] args) {
        ShizukuShellLoader.args = args;

        String packageName;
        var pkg = PackageManagerApis.getPackagesForUidNoThrow(Os.getuid());
        if (pkg.size() == 1) {
            packageName = pkg.get(0);
        } else {
            packageName = System.getenv("RISH_APPLICATION_ID");
            if (TextUtils.isEmpty(packageName) || "PKG".equals(packageName)) {
                abort("RISH_APPLICATION_ID is not set, set this environment variable to the id of current application (package name)");
                System.exit(1);
            }
        }

        ShizukuShellLoader.callingPackage = packageName;

        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        handler = new Handler(Looper.getMainLooper());

        int state = managerReceiverState();
        if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
            abort(RISH_IS_OFF);
        }
        // Never turned on nor off, which is off, but was on in versions before the setting.
        boolean looksOff = state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;

        try {
            requestForBinder();
        } catch (Throwable tr) {
            tr.printStackTrace(System.err);
            System.err.flush();
            System.exit(1);
        }

        timeoutRunnable = () -> abort(looksOff ? RISH_IS_OFF :
                String.format(
                        "Request timeout. The connection between the current app (%1$s) and Shizuku app may be blocked by your system. " +
                                "Please disable all battery optimization features for both current app (%1$s) and Shizuku app.",
                        packageName)
        );
        handler.postDelayed(timeoutRunnable, looksOff ? ANSWER_TIMEOUT_OFF_MS : ANSWER_TIMEOUT_MS);

        Looper.loop();
        System.exit(0);
    }

    private static void abort(String message) {
        System.err.println(message);
        System.err.flush();
        System.exit(1);
    }
}
