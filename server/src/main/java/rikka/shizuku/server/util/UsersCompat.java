package rikka.shizuku.server.util;

import android.content.pm.UserInfo;
import android.os.IBinder;
import android.os.ServiceManager;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;


/**
 * The users on the device, asked in every shape the platform has answered to.
 *
 * The bundled hidden-api compat library calls {@code IUserManager#getUsers(boolean, boolean,
 * boolean)} on everything from Android 11 up, and compiles its fallback to the one-boolean
 * spelling into the pre-11 branch only. AOSP has declared both shapes - one boolean up to Android
 * 10, three since - so a platform that answers the other one leaves that call throwing
 * {@link NoSuchMethodError}, which {@code getUserIdsNoThrow} catches as {@code Throwable} and
 * answers with {@code {0}}, without a word about it.
 *
 * The device then reads as single-user: every app in a work profile, a Secure Folder or a second
 * account is missing from the lists this server builds, and nothing anywhere says why. That is the
 * failure this class exists to make impossible, or at least visible - it is the same shape of bug
 * as the permission manager's device id, which Android17Compat handles the same way.
 *
 * So the call is made here instead, against the platform's own interface, with every known
 * signature tried in turn. A shape the method does not take is a reason to try the next; a
 * platform that refuses a call it understood is an answer rather than a wrong guess. And when
 * nothing matches, the server says so in the log the manager shows rather than reporting one user
 * and letting the rest be quietly missing.
 */
public final class UsersCompat {

    private static final String TAG = "ShizukuUsersCompat";

    /**
     * What {@code getUsers} has taken: the three-boolean spelling of every recent release, and the
     * one-boolean spelling that Android 10 declared.
     */
    private static final Object[] THREE_BOOLEANS = {true, true, true};
    private static final Object[] ONE_BOOLEAN = {true};

    private static volatile Object sUserManager;
    private static volatile List<Method> sGetUsersMethods;
    private static volatile Method sIsUserUnlockedMethod;

    private UsersCompat() {
    }

    private static Object userManager() {
        Object kept = sUserManager;
        if (kept != null && Android17Compat.isAlive(kept)) {
            return kept;
        }
        // Checked and replaced under the lock, returning what was found: cleared outside it, a
        // thread could clear the one another had just found, which then returned null.
        synchronized (UsersCompat.class) {
            kept = sUserManager;
            if (kept != null && Android17Compat.isAlive(kept)) {
                return kept;
            }
            sUserManager = null;
            try {
                IBinder binder = ServiceManager.getService("user");
                if (binder == null) return null;
                Class<?> stub = Class.forName("android.os.IUserManager$Stub");
                kept = stub.getDeclaredMethod("asInterface", IBinder.class).invoke(null, binder);
                sUserManager = kept;
                return kept;
            } catch (Throwable tr) {
                Log.w(TAG, "no user manager to ask", tr);
                return null;
            }
        }
    }

    /**
     * The users on the device, or the primary user alone when nothing can be read.
     *
     * The same contract as the library's {@code getUserIdsNoThrow}, which the callers here were
     * written against: this never throws, and it never returns an empty list, because a caller
     * iterating users would then list nothing at all.
     */
    public static Collection<Integer> getUserIdsNoThrow() {
        Object um = userManager();
        if (um == null) {
            return Collections.singletonList(0);
        }

        Set<Integer> ids = new LinkedHashSet<>();
        for (UserInfo user : usersOf(um)) {
            ids.add(user.id);
        }
        if (!ids.isEmpty()) {
            Log.i(TAG, "users on this device: " + ids);
            return ids;
        }

        Log.w(TAG, "could not read the users of this device: no getUsers signature accepted "
                + "the call, so apps belonging to any user other than the primary are not listed");
        return Collections.singletonList(0);
    }

    /**
     * The users as {@code userService} reports them, the binder of the user manager service, or an
     * empty list when it answers none of the known shapes.
     *
     * For the app, which passes a binder that goes through Shizuku: only the shell may list users.
     */
    public static List<UserInfo> getUsersFromService(IBinder userService)
            throws ReflectiveOperationException {
        Object um = Class.forName("android.os.IUserManager$Stub")
                .getDeclaredMethod("asInterface", IBinder.class).invoke(null, userService);
        return um == null ? Collections.emptyList() : usersOf(um);
    }

    /**
     * The user that {@code profile} is a profile of; 0 when it does not say, which the first
     * user, the only one with profiles on most devices, is.
     */
    public static int getProfileParentId(UserInfo profile) {
        try {
            // By reflection: the stubs this is compiled against do not have it. Negative for none.
            return Math.max(UserInfo.class.getField("profileGroupId").getInt(profile), 0);
        } catch (Throwable tr) {
            Log.w(TAG, "could not read the parent of user " + profile.id, tr);
            return 0;
        }
    }

    private static List<UserInfo> usersOf(Object um) {
        for (Method method : overloads(um, "getUsers")) {
            Invocation outcome = invokeFirst(method, um, THREE_BOOLEANS, ONE_BOOLEAN);
            if (!outcome.ran || !(outcome.result instanceof List)) {
                continue;
            }

            List<UserInfo> users = new ArrayList<>();
            for (Object user : (List<?>) outcome.result) {
                if (user instanceof UserInfo) {
                    users.add((UserInfo) user);
                }
            }
            if (!users.isEmpty()) {
                return users;
            }
        }
        return Collections.emptyList();
    }

    /**
     * Whether the user's credential-encrypted storage is available, i.e. the user has unlocked since
     * boot; null when the platform cannot be asked.
     *
     * Asked of the user manager rather than inferred from what the package manager shows, because
     * what it shows is the thing that changes: before the first unlock only the apps that are
     * direct-boot aware are listed, and everything else reads as uninstalled. A server started
     * before the unlock (the manager does that, to have the server up when the PIN is typed) must
     * know which of the two it is looking at.
     */
    public static Boolean isUserUnlocked(int userId) {
        Object um = userManager();
        if (um == null) {
            return null;
        }
        try {
            // The object `IUserManager$Stub.asInterface` returns is a package-private proxy, and
            // a public method declared on one is not callable from here: reflection refuses it
            // with an access error, which the catch below would report as "cannot tell". The
            // interface the proxy implements is public, so the method is looked up there when
            // the platform has it, and the proxy class remains the fallback.
            //
            // Looked up once: the server asks again and again while it waits for the unlock.
            Method method = sIsUserUnlockedMethod;
            if (method == null) {
                Class<?> owner = um.getClass();
                try {
                    Class<?> iface = Class.forName("android.os.IUserManager");
                    if (iface.isInstance(um)) {
                        owner = iface;
                    }
                } catch (Throwable ignored) {
                    // No such interface on this platform: nothing to prefer over the proxy class.
                }
                method = owner.getMethod("isUserUnlocked", int.class);
                sIsUserUnlockedMethod = method;
            }
            Object result = method.invoke(um, userId);
            return result instanceof Boolean ? (Boolean) result : null;
        } catch (Throwable tr) {
            Log.w(TAG, "could not ask whether user " + userId + " is unlocked", tr);
            return null;
        }
    }

    /** Every overload of [name] on android.os.IUserManager (or proxy fallback), cached. */
    private static List<Method> overloads(Object target, String name) {
        List<Method> cached = sGetUsersMethods;
        if (cached != null) {
            return cached;
        }
        Class<?> owner = target.getClass();
        try {
            Class<?> iface = Class.forName("android.os.IUserManager");
            if (iface.isInstance(target)) {
                owner = iface;
            }
        } catch (Throwable ignored) {
        }
        List<Method> found = new ArrayList<>();
        for (Method method : owner.getMethods()) {
            if (name.equals(method.getName())) {
                try {
                    method.setAccessible(true);
                } catch (Throwable ignored) {
                }
                found.add(method);
            }
        }
        List<Method> result = Collections.unmodifiableList(found);
        sGetUsersMethods = result;
        return result;
    }

    /**
     * What came of trying a method with a list of argument shapes.
     *
     * [ran] rather than a null result, because a call that ran and answered nothing is an answer -
     * a device with no other users - and not the same thing as a call that was never made.
     */
    private static final class Invocation {
        boolean ran;
        Object result;
    }

    /**
     * Runs the first of [candidates] that the method accepts.
     *
     * IllegalArgumentException is how reflection reports a list that does not fit the method, and
     * that is the only case worth trying another spelling for. InvocationTargetException means the
     * call reached the platform and the platform refused it, which is an answer rather than a
     * wrong guess, so it is not retried as one.
     */
    private static Invocation invokeFirst(Method method, Object target, Object[]... candidates) {
        Invocation outcome = new Invocation();

        for (Object[] args : candidates) {
            if (method.getParameterTypes().length != args.length) {
                continue;
            }

            try {
                outcome.result = method.invoke(target, args);
                outcome.ran = true;
                return outcome;
            } catch (IllegalArgumentException ex) {
                // A shape this method does not take: the next candidate is for it.
            } catch (InvocationTargetException ex) {
                Log.w(TAG, method.getName() + " was refused by the platform", ex.getCause());
                return outcome;
            } catch (Throwable tr) {
                Log.w(TAG, method.getName() + " could not be invoked", tr);
                return outcome;
            }
        }

        return outcome;
    }
}
