package moe.shizuku.starter;

import android.content.IContentProvider;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.util.Pair;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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

    /** How often to look for the manager's provider, and how long to wait in between. */
    private static final int PROVIDER_ATTEMPTS = 5;
    private static final long PROVIDER_RETRY_MS = 200;

    /** The uid of the manager the server started with, which alone may be given the binder. */
    private static final String ENV_MANAGER_UID = "SHIZUKU_MANAGER_UID";

    /** What service to make: see [processForUserService]. */
    private static final String ENV_PACKAGE = "SHIZUKU_SERVICE_PACKAGE";
    private static final String ENV_CLASS = "SHIZUKU_SERVICE_CLASS";
    private static final String ENV_UID = "SHIZUKU_SERVICE_UID";
    private static final String ENV_DEBUG_NAME = "SHIZUKU_SERVICE_DEBUG_NAME";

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
     * The process of a user service: app_process run as it is, with no shell in between, so what
     * the app named (its class, its process name) is never parsed as a command. Without the
     * token, which the server writes to the process's input: see [readToken].
     *
     * What to make goes through the environment, not the command line: names of a usual length
     * took that past 256 bytes, which the media libraries of some devices do not take.
     */
    public static ProcessBuilder processForUserService(String appProcess, String managerApkPath, int managerUid, String packageName, String classname, String processNameSuffix, int callingUid, boolean debug) {
        String processName = String.format("%s:%s", packageName, processNameSuffix);
        List<String> command = new ArrayList<>();
        command.add(appProcess);
        if (debug) {
            command.addAll(Arrays.asList(DEBUG_ARGS.trim().split(" +")));
        }
        command.add("/system/bin");
        command.add("--nice-name=" + processName);
        command.add("moe.shizuku.starter.ServiceStarter");
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put("CLASSPATH", managerApkPath);
        builder.environment().put(ENV_MANAGER_UID, String.valueOf(managerUid));
        builder.environment().put(ENV_PACKAGE, packageName);
        builder.environment().put(ENV_CLASS, classname);
        builder.environment().put(ENV_UID, String.valueOf(callingUid));
        if (debug) {
            builder.environment().put(ENV_DEBUG_NAME, processName);
        } else {
            // Not the one of a debugged service this server may itself have been started from.
            builder.environment().remove(ENV_DEBUG_NAME);
        }
        return builder;
    }

    /**
     * The token, read from this process's input, which is then closed. Not an argument: those
     * are on the command line, which any process may read while this one starts.
     */
    private static String readToken() {
        try {
            BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
            String token = reader.readLine();
            // The pipe is replaced with /dev/null, not just closed: a closed input is a free
            // number the next file or socket opened would be given, and code that reads its input
            // would then read that.
            FileDescriptor devNull = Os.open("/dev/null", OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0);
            try {
                Os.dup2(devNull, 0);
            } finally {
                Os.close(devNull);
            }
            return token == null || token.isEmpty() ? null : token;
        } catch (IOException | ErrnoException e) {
            Log.e(TAG, "can't read the token", e);
            return null;
        }
    }

    public static void main(String[] args) {
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper();
        }

        IBinder service;
        String token;

        UserService.setTag(TAG);
        String inputToken = readToken();
        if (inputToken == null) {
            Log.e(TAG, "no token");
            System.exit(1);
            return;
        }
        List<String> serviceArgs = new ArrayList<>(Arrays.asList(args));
        serviceArgs.add("--package=" + System.getenv(ENV_PACKAGE));
        serviceArgs.add("--class=" + System.getenv(ENV_CLASS));
        serviceArgs.add("--uid=" + System.getenv(ENV_UID));
        String debugName = System.getenv(ENV_DEBUG_NAME);
        if (debugName != null) {
            serviceArgs.add("--debug-name=" + debugName);
        }
        serviceArgs.add("--token=" + inputToken);
        Pair<IBinder, String> result = UserService.create(serviceArgs.toArray(new String[0]));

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

            // None at first can mean that the manager's process is only just starting.
            for (int i = 0; i < PROVIDER_ATTEMPTS; i++) {
                if (i > 0) {
                    Thread.sleep(PROVIDER_RETRY_MS);
                }
                provider = ActivityManagerApis.getContentProviderExternal(name, userId, null, name);
                if (provider != null) {
                    break;
                }
            }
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
