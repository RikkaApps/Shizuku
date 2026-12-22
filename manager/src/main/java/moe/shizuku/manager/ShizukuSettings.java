package moe.shizuku.manager;

import android.app.ActivityThread;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Resources;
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

    /** Not in the backup rules: what holds for this device, or this boot, only. */
    private static final String STATE_NAME = "state";

    private static SharedPreferences sPreferences;
    private static SharedPreferences sState;

    public static SharedPreferences getPreferences() {
        return sPreferences;
    }

    /** What this app keeps for itself on this device, which is not a setting and not backed up. */
    public static SharedPreferences getState() {
        return sState;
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
            sState = getSettingsStorageContext(context)
                    .getSharedPreferences(STATE_NAME, Context.MODE_PRIVATE);
            moveState();
        }
    }

    /** Takes the state earlier versions kept among the settings out of them. */
    private static void moveState() {
        // The key adbd was paired with, for this device only, was backed up with the settings.
        String adbKey = sPreferences.getString("adbkey", null);
        if (adbKey != null && (sState.contains("adbkey")
                || sState.edit().putString("adbkey", adbKey).commit())) {
            sPreferences.edit().remove("adbkey").apply();
        }
        if (sPreferences.contains("watchdog_boot_count")) {
            sState.edit()
                    .putBoolean("watchdog_paused", sPreferences.getBoolean("watchdog_paused", false))
                    .putInt("watchdog_boot_count", sPreferences.getInt("watchdog_boot_count", -1))
                    .commit();
        }
        String token = sPreferences.getString("start_token", null);
        if (token != null) {
            sState.edit()
                    .putString("start_tokens", token)
                    .putInt("start_token_boot", sPreferences.getInt("start_token_boot", -2))
                    .commit();
        }
        if (token != null || sPreferences.contains("watchdog_boot_count") || sPreferences.contains("watchdog_paused")) {
            sPreferences.edit()
                    .remove("watchdog_paused").remove("watchdog_boot_count")
                    .remove("start_token").remove("start_token_boot")
                    .apply();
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

    @LaunchMethod
    public static int getLastLaunchMode() {
        return getPreferences().getInt("mode", LaunchMethod.UNKNOWN);
    }

    public static void setLastLaunchMode(@LaunchMethod int method) {
        getPreferences().edit().putInt("mode", method).apply();
    }

    @AppCompatDelegate.NightMode
    public static int getNightMode() {
        int defValue = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        if (EnvironmentUtils.isWatch(ActivityThread.currentActivityThread().getApplication())) {
            defValue = AppCompatDelegate.MODE_NIGHT_YES;
        }
        return getPreferences().getInt(NIGHT_MODE, defValue);
    }

    public static boolean isFollowingSystemLocale() {
        String tag = getPreferences().getString(LANGUAGE, null);
        return TextUtils.isEmpty(tag) || "SYSTEM".equals(tag);
    }

    public static Locale getLocale() {
        if (isFollowingSystemLocale()) {
            return getSystemLocale();
        }
        return Locale.forLanguageTag(getPreferences().getString(LANGUAGE, null));
    }

    /**
     * The language the system gives this app now: the device language, or the app language set in
     * the system settings. Read each time, as it changes while the process lives.
     */
    public static Locale getSystemLocale() {
        return Resources.getSystem().getConfiguration().getLocales().get(0);
    }
}
