package moe.shizuku.starter;

import android.content.IContentProvider;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.util.Pair;

import java.util.Locale;

import moe.shizuku.api.BinderContainer;
import moe.shizuku.starter.util.IContentProviderCompat;
import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.ShizukuApiConstants;
import rikka.shizuku.server.UserService;

public class ServiceStarter {

    private static final String TAG = "ShizukuServiceStarter";

    private static final String EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER";

    public static final String DEBUG_ARGS;

    static {
        int sdk = Build.VERSION.SDK_INT;
        if (sdk >= 30) {
            DEBUG_ARGS = "-Xcompiler-option" + " --debuggable" +
                    " -XjdwpProvider:adbconnection" +
                    " -XjdwpOptions:suspend=n,server=y";
        } else if (sdk >= 28) {
            DEBUG_ARGS = "-Xcompiler-option" + " --debuggable" +
                    " -XjdwpProvider:internal" +
                    " -XjdwpOptions:transport=dt_android_adb,suspend=n,server=y";
        } else {
            DEBUG_ARGS = "-Xcompiler-option" + " --debuggable" +
                    " -agentlib:jdwp=transport=dt_android_adb,suspend=n,server=y";
        }
    }

    /** The uid of the manager the server started with, which alone may be given the binder. */
    private static final String ENV_MANAGER_UID = "SHIZUKU_MANAGER_UID";

    private static final String USER_SERVICE_CMD_FORMAT = "(" + ENV_MANAGER_UID + "=%d CLASSPATH='%s' %s%s /system/bin " +
            "--nice-name='%s' moe.shizuku.starter.ServiceStarter " +
            "--token='%s' --package='%s' --class='%s' --uid=%d%s)&";

    /**
     * The server's binder. The platform unlinks a binder's death recipients once nothing holds the
     * binder, and this field is what holds it: R8 removed it while it was only written, and after
     * the next garbage collection the server's death went unnoticed and the service ran on with
     * nothing left to stop it. Read by [SERVER_DEATH], and kept by the manager's R8 rules too.
     */
    private static IBinder shizukuBinder;

    /** Ends this process with the server. */
    private static final IBinder.DeathRecipient SERVER_DEATH = new IBinder.DeathRecipient() {
        @Override
        public void binderDied() {
            Log.i(TAG, "server " + shizukuBinder + " died, exiting...");
            System.exit(0);
        }
    };

    /**
     * Makes a value safe inside single quotes in the shell command below. The class name and the
     * process name suffix come from the client app, and a quote in either ended the quoting and
     * ran the rest as a command with the server's privileges.
     */
    private static String escapeSingleQuotes(String value) {
        if (value == null) return "";
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\0' || c == '\n' || c == '\r') {
                throw new IllegalArgumentException("Control character in UserService argument");
            }
        }
        return value.replace("'", "'\\''");
    }

    public static String commandForUserService(String appProcess, String managerApkPath, int managerUid, String token, String packageName, String classname, String processNameSuffix, int callingUid, boolean debug) {
        String processName = String.format("%s:%s", packageName, processNameSuffix);
        return String.format(Locale.ENGLISH, USER_SERVICE_CMD_FORMAT,
                managerUid,
                escapeSingleQuotes(managerApkPath),
                appProcess,
                debug ? (" " + DEBUG_ARGS) : "",
                escapeSingleQuotes(processName),
                escapeSingleQuotes(token),
                escapeSingleQuotes(packageName),
                escapeSingleQuotes(classname),
                callingUid,
                debug ? (" --debug-name='" + escapeSingleQuotes(processName) + "'") : "");
    }

    public static void main(String[] args) {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        IBinder service;
        String token;

        UserService.setTag(TAG);
        Pair<IBinder, String> result = UserService.create(args);

        if (result == null) {
            System.exit(1);
            return;
        }

        service = result.first;
        token = result.second;

        if (!sendBinder(service, token)) {
            System.exit(1);
        }

        Looper.loop();
        System.exit(0);

        Log.i(TAG, "service exited");
    }

    private static boolean sendBinder(IBinder binder, String token) {
        return sendBinder(binder, token, true);
    }

    /** Whether [packageName] in user 0 has the uid the server gave in the environment. */
    private static boolean isStartedManager(String packageName) {
        int uid;
        try {
            uid = Integer.parseInt(System.getenv(ENV_MANAGER_UID));
        } catch (Throwable e) {
            return false;
        }
        return PackageManagerApis.getPackagesForUidNoThrow(uid).contains(packageName);
    }

    private static boolean sendBinder(IBinder binder, String token, boolean retry) {
        String packageName = "moe.shizuku.privileged.api";
        String name = packageName + ".shizuku";
        int userId = 0;
        IContentProvider provider = null;

        try {
            // The service's binder goes to whoever holds the manager's provider: it must be the
            // manager the server started with, not an app installed under its name since.
            if (!isStartedManager(packageName)) {
                Log.e(TAG, String.format("%s is not the manager the server started with", packageName));
                return false;
            }

            provider = ActivityManagerApis.getContentProviderExternal(name, userId, null, name);
            if (provider == null) {
                Log.e(TAG, String.format("provider is null %s %d", name, userId));
                return false;
            }
            if (!provider.asBinder().pingBinder()) {
                Log.e(TAG, String.format("provider is dead %s %d", name, userId));

                if (retry) {
                    // For unknown reason, sometimes this could happens
                    // Kill Shizuku app and try again could work
                    ActivityManagerApis.forceStopPackageNoThrow(packageName, userId);
                    Log.e(TAG, String.format("kill %s in user %d and try again", packageName, userId));
                    Thread.sleep(1000);
                    return sendBinder(binder, token, false);
                }
                return false;
            }

            if (!retry) {
                Log.e(TAG, "retry works");
            }

            Bundle extra = new Bundle();
            extra.putParcelable(EXTRA_BINDER, new BinderContainer(binder));
            extra.putString(ShizukuApiConstants.USER_SERVICE_ARG_TOKEN, token);
            // So that the server can end this process if the app's code does not exit when told.
            extra.putInt(ShizukuApiConstants.USER_SERVICE_ARG_PID, android.os.Process.myPid());

            Bundle reply = IContentProviderCompat.call(provider, null, null, name, "sendUserService", null, extra);

            if (reply != null) {
                reply.setClassLoader(BinderContainer.class.getClassLoader());

                Log.i(TAG, String.format("send binder to %s in user %d", packageName, userId));
                BinderContainer container = reply.getParcelable(EXTRA_BINDER);

                if (container != null && container.binder != null && container.binder.pingBinder()) {
                    shizukuBinder = container.binder;
                    shizukuBinder.linkToDeath(SERVER_DEATH, 0);
                    return true;
                } else {
                    Log.w(TAG, "server binder not received");
                }
            }

            return false;
        } catch (Throwable tr) {
            Log.e(TAG, String.format("failed send binder to %s in user %d", packageName, userId), tr);
            return false;
        } finally {
            if (provider != null) {
                try {
                    ActivityManagerApis.removeContentProviderExternal(name, null);
                } catch (Throwable tr) {
                    Log.w(TAG, "removeContentProviderExternal", tr);
                }
            }
        }
    }
}
