package moe.shizuku.manager;

import android.app.ActivityThread;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.Build;
import android.text.TextUtils;

import androidx.annotation.IntDef;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatDelegate;

import java.lang.annotation.Retention;
import java.util.Locale;

import moe.shizuku.manager.utils.EmptySharedPreferencesImpl;
import moe.shizuku.manager.utils.EnvironmentUtils;

import static java.lang.annotation.RetentionPolicy.SOURCE;

public class ShizukuSettings {

    public static final String NAME = "settings";
    public static final String NIGHT_MODE = "night_mode";
    public static final String LANGUAGE = "language";
    public static final String KEEP_START_ON_BOOT = "start_on_boot";

    public static final String LOOPBACK_ENABLED = "loopback_enabled";
    public static final String LOOPBACK_PORT = "loopback_port";
    public static final String LOOPBACK_POWER_MODE = "loopback_power_mode";
    public static final String LOOPBACK_AUTO_BOOT = "loopback_auto_boot";
    public static final String LOOPBACK_AUTO_GRANT_WSS = "loopback_auto_grant_wss";
    public static final String LOOPBACK_DEEP_SLEEP_ON_LOCK = "loopback_deep_sleep_on_lock";
    public static final String LOOPBACK_EVER_AUTHORIZED = "loopback_ever_authorized";
    public static final String LOOPBACK_USER_STOPPED = "loopback_user_stopped";

    public static final int DEFAULT_LOOPBACK_PORT = 5555;

    private static SharedPreferences sPreferences;

    public static SharedPreferences getPreferences() {
        return sPreferences;
    }

    @NonNull
    private static Context getSettingsStorageContext(@NonNull Context context) {
        Context storageContext;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            storageContext = context.createDeviceProtectedStorageContext();
        } else {
            storageContext = context;
        }

        storageContext = new ContextWrapper(storageContext) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                try {
                    return super.getSharedPreferences(name, mode);
                } catch (IllegalStateException e) {
                    // SharedPreferences in credential encrypted storage are not available until after user is unlocked
                    return new EmptySharedPreferencesImpl();
                }
            }
        };

        return storageContext;
    }

    public static void initialize(Context context) {
        if (sPreferences == null) {
            sPreferences = getSettingsStorageContext(context)
                    .getSharedPreferences(NAME, Context.MODE_PRIVATE);
        }
    }

    @IntDef({
            LaunchMethod.UNKNOWN,
            LaunchMethod.ROOT,
            LaunchMethod.ADB,
    })
    @Retention(SOURCE)
    public @interface LaunchMethod {
        int UNKNOWN = -1;
        int ROOT = 0;
        int ADB = 1;
    }

    @IntDef({
            LoopbackPowerMode.ULTRA_SAVE,
            LoopbackPowerMode.BALANCED,
            LoopbackPowerMode.KEEP_ALIVE,
    })
    @Retention(SOURCE)
    public @interface LoopbackPowerMode {
        /** Close ADB socket right after starting Shizuku; wake only on boot/unlock/death. */
        int ULTRA_SAVE = 0;
        /** Foreground service + single blocking read socket (0% idle CPU, no polling timers). */
        int BALANCED = 1;
        /** Same as BALANCED plus aggressive screen-on / unlock probe and reconnect. */
        int KEEP_ALIVE = 2;
    }

    @LaunchMethod
    public static int getLastLaunchMode() {
        return getPreferences().getInt("mode", LaunchMethod.UNKNOWN);
    }

    public static void setLastLaunchMode(@LaunchMethod int method) {
        getPreferences().edit().putInt("mode", method).apply();
    }

    public static boolean isLoopbackEnabled() {
        return getPreferences().getBoolean(LOOPBACK_ENABLED, false);
    }

    public static void setLoopbackEnabled(boolean enabled) {
        getPreferences().edit().putBoolean(LOOPBACK_ENABLED, enabled).apply();
    }

    public static int getLoopbackPort() {
        int port = getPreferences().getInt(LOOPBACK_PORT, DEFAULT_LOOPBACK_PORT);
        return inRange1to65535(port) ? port : DEFAULT_LOOPBACK_PORT;
    }

    private static boolean inRange1to65535(int port) {
        return port >= 1 && port <= 65535;
    }

    public static void setLoopbackPort(int port) {
        int safePort = inRange1to65535(port) ? port : DEFAULT_LOOPBACK_PORT;
        getPreferences().edit().putInt(LOOPBACK_PORT, safePort).apply();
    }

    @LoopbackPowerMode
    public static int getLoopbackPowerMode() {
        return getPreferences().getInt(LOOPBACK_POWER_MODE, LoopbackPowerMode.ULTRA_SAVE);
    }

    public static void setLoopbackPowerMode(@LoopbackPowerMode int mode) {
        getPreferences().edit().putInt(LOOPBACK_POWER_MODE, mode).apply();
    }

    public static boolean isLoopbackAutoBoot() {
        return getPreferences().getBoolean(LOOPBACK_AUTO_BOOT, true);
    }

    public static void setLoopbackAutoBoot(boolean enabled) {
        getPreferences().edit().putBoolean(LOOPBACK_AUTO_BOOT, enabled).apply();
    }

    public static boolean isLoopbackAutoGrantWss() {
        return getPreferences().getBoolean(LOOPBACK_AUTO_GRANT_WSS, true);
    }

    public static void setLoopbackAutoGrantWss(boolean enabled) {
        getPreferences().edit().putBoolean(LOOPBACK_AUTO_GRANT_WSS, enabled).apply();
    }

    public static boolean isLoopbackDeepSleepOnLock() {
        return getPreferences().getBoolean(LOOPBACK_DEEP_SLEEP_ON_LOCK, true);
    }

    public static void setLoopbackDeepSleepOnLock(boolean enabled) {
        getPreferences().edit().putBoolean(LOOPBACK_DEEP_SLEEP_ON_LOCK, enabled).apply();
    }

    public static boolean isLoopbackEverAuthorized() {
        return getPreferences().getBoolean(LOOPBACK_EVER_AUTHORIZED, false);
    }

    public static void setLoopbackEverAuthorized(boolean authorized) {
        getPreferences().edit().putBoolean(LOOPBACK_EVER_AUTHORIZED, authorized).apply();
    }

    public static boolean isLoopbackUserStopped() {
        return getPreferences().getBoolean(LOOPBACK_USER_STOPPED, false);
    }

    public static void setLoopbackUserStopped(boolean stopped) {
        getPreferences().edit().putBoolean(LOOPBACK_USER_STOPPED, stopped).apply();
    }

    @AppCompatDelegate.NightMode
    public static int getNightMode() {
        int defValue = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        if (EnvironmentUtils.isWatch(ActivityThread.currentActivityThread().getApplication())) {
            defValue = AppCompatDelegate.MODE_NIGHT_YES;
        }
        return getPreferences().getInt(NIGHT_MODE, defValue);
    }

    public static Locale getLocale() {
        String tag = getPreferences().getString(LANGUAGE, null);
        if (TextUtils.isEmpty(tag) || "SYSTEM".equals(tag)) {
            return Locale.getDefault();
        }
        return Locale.forLanguageTag(tag);
    }
}
