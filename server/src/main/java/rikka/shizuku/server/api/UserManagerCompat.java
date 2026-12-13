package rikka.shizuku.server.api;

import android.content.Context;
import android.content.pm.UserInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.IUserManager;
import android.os.RemoteException;
import android.os.ServiceManager;

import androidx.annotation.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import rikka.hidden.compat.UserManagerApis;
import rikka.shizuku.server.util.Logger;

/**
 * Android 17 (API 37) removed {@code IUserManager.getUsers(boolean, boolean, boolean)}; only
 * {@code getUsers(boolean)} is left. The hidden API stubs used by {@link UserManagerApis} declare
 * the three argument version, so on API 37 the call fails with {@link NoSuchMethodError} and
 * {@link UserManagerApis#getUserIdsNoThrow()} silently reports the primary user only. The server
 * then neither sends the binder to apps of other users and profiles on start nor lists them in
 * {@code getApplications}, so apps authorized there are invisible to the manager.
 *
 * <p>Call the method that actually exists on the running system, looked up on the proxy class.</p>
 */
public class UserManagerCompat {

    private static final Logger LOGGER = new Logger("UserManagerCompat");

    // Build.VERSION_CODES for Android 17 is not available in the compile SDK yet.
    private static final int API_37 = 37;

    private static IUserManager sUserManager;

    private UserManagerCompat() {
    }

    /**
     * @param userManager a direct {@code IUserManager} proxy, or one whose binder goes through
     *                    Shizuku when the caller is not privileged
     */
    @SuppressWarnings("unchecked")
    public static List<UserInfo> getUsers(@Nullable IUserManager userManager, boolean excludeDying) throws RemoteException {
        if (userManager == null) {
            return Collections.emptyList();
        }
        if (Build.VERSION.SDK_INT < API_37) {
            return userManager.getUsers(true, excludeDying, true);
        }

        try {
            Method getUsers = userManager.getClass().getMethod("getUsers", boolean.class);
            List<UserInfo> users = (List<UserInfo>) getUsers.invoke(userManager, excludeDying);
            return users != null ? users : Collections.emptyList();
        } catch (Throwable tr) {
            LOGGER.w(tr, "getUsers");
            return Collections.emptyList();
        }
    }

    /**
     * All users known to the system, as seen from the server process. Empty if the query fails.
     */
    public static List<UserInfo> getUsersNoThrow() {
        try {
            return getUsers(getUserManager(), true);
        } catch (Throwable tr) {
            LOGGER.w(tr, "getUsersNoThrow");
            return Collections.emptyList();
        }
    }

    /**
     * Ids of all users. Like {@link UserManagerApis#getUserIdsNoThrow()} the primary user is
     * reported when the users cannot be queried.
     */
    public static Collection<Integer> getUserIdsNoThrow() {
        Collection<Integer> result = new ArrayList<>();
        for (UserInfo user : getUsersNoThrow()) {
            result.add(user.id);
        }
        if (result.isEmpty()) {
            result.add(0);
        }
        return result;
    }

    private static synchronized IUserManager getUserManager() {
        if (sUserManager == null) {
            try {
                IBinder binder = ServiceManager.getService(Context.USER_SERVICE);
                sUserManager = IUserManager.Stub.asInterface(binder);
            } catch (Throwable tr) {
                LOGGER.w(tr, "getUserManager");
            }
        }
        return sUserManager;
    }
}
