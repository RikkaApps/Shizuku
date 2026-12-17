package rikka.shizuku.server;

import rikka.shizuku.server.util.Android17Compat;
import rikka.shizuku.server.util.InstalledPackagesCompat;
import rikka.shizuku.server.util.UsersCompat;
import static rikka.shizuku.server.ServerConstants.PERMISSION;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.AtomicFile;

import androidx.annotation.Nullable;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import kotlin.collections.ArraysKt;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.server.ktx.HandlerKt;
import rikka.shizuku.server.util.UserHandleCompat;

public class ShizukuConfigManager extends ConfigManager {

    /**
     * Set when the platform holds the permission as given from here, so that its not holding it
     * later is the user's revoke in the system settings, not a grant that failed. The manager
     * never sees it: it asks for and sets the flags in MASK_PERMISSION only.
     */
    public static final int FLAG_PLATFORM_GRANTED = 1 << 3;

    private static final Gson GSON_IN = new GsonBuilder()
            .create();
    private static final Gson GSON_OUT = new GsonBuilder()
            .setVersion(ShizukuConfig.LATEST_VERSION)
            .create();

    private static final long WRITE_DELAY = 10 * 1000;

    private static final File FILE = new File("/data/user_de/0/com.android.shell/shizuku.json");
    private static final AtomicFile ATOMIC_FILE = new AtomicFile(FILE);

    public static ShizukuConfig load() {
        FileInputStream stream;
        try {
            stream = ATOMIC_FILE.openRead();
        } catch (FileNotFoundException e) {
            LOGGER.i("no existing config file " + ATOMIC_FILE.getBaseFile() + "; starting empty");
            return new ShizukuConfig();
        }

        ShizukuConfig config = null;
        try {
            config = GSON_IN.fromJson(new InputStreamReader(stream), ShizukuConfig.class);
        } catch (Throwable tr) {
            LOGGER.w(tr, "load config");
        } finally {
            try {
                stream.close();
            } catch (IOException e) {
                LOGGER.w("failed to close: " + e);
            }
        }
        if (config != null) return config;

        // What the user allowed and denied is in there, and the file is about to be written
        // from scratch: it is kept aside instead of being overwritten.
        File aside = new File(FILE.getPath() + ".bad");
        if (FILE.length() > 0 && FILE.renameTo(aside)) {
            LOGGER.w("config file can't be read; kept as " + aside + ", starting empty");
        } else {
            LOGGER.w("config file can't be read; starting empty");
        }
        return new ShizukuConfig();
    }

    public static void writeJson(String json) {
        synchronized (ATOMIC_FILE) {
            FileOutputStream stream;
            try {
                stream = ATOMIC_FILE.startWrite();
            } catch (IOException e) {
                LOGGER.w("failed to write state: " + e);
                return;
            }

            try {
                stream.write(json.getBytes());

                ATOMIC_FILE.finishWrite(stream);
                LOGGER.v("config saved");
            } catch (Throwable tr) {
                LOGGER.w(tr, "can't save %s, restoring backup.", ATOMIC_FILE.getBaseFile());
                ATOMIC_FILE.failWrite(stream);
            }
        }
    }

    public static void write(ShizukuConfig config) {
        writeJson(GSON_OUT.toJson(config));
    }

    private final Runnable mWriteRunner = new Runnable() {

        @Override
        public void run() {
            writeNow();
        }
    };

    /**
     * Writes the config as it is now.
     *
     * The file's lock is taken before the config is read, so that of two writes at once the one
     * that read the older state cannot be the one that is written last.
     */
    private void writeNow() {
        synchronized (ATOMIC_FILE) {
            String json;
            try {
                synchronized (this) {
                    json = GSON_OUT.toJson(config);
                }
            } catch (Throwable tr) {
                // A save that fails must not end the server, which is what throwing here would do.
                LOGGER.w(tr, "can't serialize the config");
                return;
            }
            writeJson(json);
        }
    }

    /** Writes pending changes now instead of after the usual delay. */
    public void flush() {
        HandlerKt.getWorkerHandler().removeCallbacks(mWriteRunner);
        writeNow();
    }

    private final ShizukuConfig config;

    /** Set once the constructor is done with the config, which it changes without the lock. */
    private boolean ready;

    public ShizukuConfigManager() {
        this.config = load();

        boolean changed = false;

        if (config.packages == null) {
            config.packages = new ArrayList<>();
            changed = true;
        }
        // A file that was edited or cut short can hold an empty element, and the server must not
        // fail to start over it.
        if (config.packages.removeIf(Objects::isNull)) {
            changed = true;
        }

        for (ShizukuConfig.PackageEntry entry : new ArrayList<>(config.packages)) {
            if (entry.packages == null) {
                entry.packages = new ArrayList<>();
            }

            List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(entry.uid);
            if (packages.isEmpty()) {
                LOGGER.i("remove config for uid %d since it has gone", entry.uid);
                config.packages.remove(entry);
                changed = true;
                continue;
            }

            boolean packagesChanged = true;

            for (String packageName : entry.packages) {
                if (packages.contains(packageName)) {
                    packagesChanged = false;
                    break;
                }
            }

            final int rawSize = entry.packages.size();
            Set<String> s = new LinkedHashSet<>(entry.packages);
            entry.packages.clear();
            entry.packages.addAll(s);
            final int shrunkSize = entry.packages.size();
            if (shrunkSize < rawSize) {
                LOGGER.w("entry.packages has duplicate! Shrunk. (%d -> %d)", rawSize, shrunkSize);
            }

            if (packagesChanged) {
                LOGGER.i("remove config for uid %d since the packages for it changed", entry.uid);
                config.packages.remove(entry);
                changed = true;
            }
        }

        for (int userId : UsersCompat.getUserIdsNoThrow()) {
            for (PackageInfo pi : InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_PERMISSIONS, userId)) {
                if (pi == null
                        || pi.applicationInfo == null
                        || pi.requestedPermissions == null
                        || !ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                    continue;
                }

                int uid = pi.applicationInfo.uid;
                boolean allowed;
                try {
                    allowed = Android17Compat.checkPermission(PERMISSION, uid) == PackageManager.PERMISSION_GRANTED;
                } catch (Throwable e) {
                    LOGGER.w("checkPermission");
                    continue;
                }

                List<String> packages = new ArrayList<>();
                packages.add(pi.packageName);
                ShizukuConfig.PackageEntry recorded = findLocked(uid);

                if (!allowed) {
                    if (recorded == null || !recorded.isAllowed()) {
                        continue;
                    }
                    // The platform held the permission once, as given from here, and does not
                    // anymore: the user took it away in the system settings, and that is kept.
                    if ((recorded.flags & FLAG_PLATFORM_GRANTED) != 0) {
                        LOGGER.i("%s was revoked from %s in the system settings", PERMISSION, pi.packageName);
                        updateLocked(uid, null, ConfigManager.MASK_PERMISSION | FLAG_PLATFORM_GRANTED, 0);
                        changed = true;
                        continue;
                    }
                    // Never held: the grant failed (Android 17 changed the call) while this file,
                    // which decides whether a client is allowed, says allowed. A record is a
                    // decision somebody made, so the grant the platform missed is made again.
                    if (Android17Compat.grantRuntimePermission(pi.packageName, PERMISSION,
                            UserHandleCompat.getUserId(uid))) {
                        updateLocked(uid, null, FLAG_PLATFORM_GRANTED, FLAG_PLATFORM_GRANTED);
                        changed = true;
                    } else {
                        LOGGER.w("could not restore %s for %s", PERMISSION, pi.packageName);
                    }
                    continue;
                }

                // Denied, or revoked in the manager, which leaves a record with neither flag: the
                // platform still holding the permission means only that its revoke failed, and
                // taking that for a grant gave the app back what had been taken from it.
                if (recorded != null && !recorded.isAllowed()) {
                    if (!Android17Compat.revokeRuntimePermission(pi.packageName, PERMISSION,
                            UserHandleCompat.getUserId(uid))) {
                        LOGGER.w("could not revoke %s from uid %d (%s), which is not allowed", PERMISSION, uid, pi.packageName);
                    }
                    continue;
                }

                // Held by the platform: taken away later in the system settings, it is a revoke.
                updateLocked(uid, packages, ConfigManager.MASK_PERMISSION | FLAG_PLATFORM_GRANTED,
                        ConfigManager.FLAG_ALLOWED | FLAG_PLATFORM_GRANTED);
                changed = true;
            }
        }

        ready = true;
        if (changed) {
            scheduleWriteLocked();
        }
    }

    private void scheduleWriteLocked() {
        if (!ready) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (HandlerKt.getWorkerHandler().hasCallbacks(mWriteRunner)) {
                return;
            }
        } else {
            HandlerKt.getWorkerHandler().removeCallbacks(mWriteRunner);
        }
        HandlerKt.getWorkerHandler().postDelayed(mWriteRunner, WRITE_DELAY);
    }

    private ShizukuConfig.PackageEntry findLocked(int uid) {
        for (ShizukuConfig.PackageEntry entry : config.packages) {
            if (uid == entry.uid) {
                return entry;
            }
        }
        return null;
    }

    /** A copy of what is recorded about a UID; the record itself changes under this object's lock. */
    @Nullable
    public ShizukuConfig.PackageEntry find(int uid) {
        synchronized (this) {
            ShizukuConfig.PackageEntry entry = findLocked(uid);
            return entry != null ? entry.copy() : null;
        }
    }

    private void updateLocked(int uid, List<String> packages, int mask, int values) {
        ShizukuConfig.PackageEntry entry = findLocked(uid);
        if (entry == null) {
            entry = new ShizukuConfig.PackageEntry(uid, mask & values);
            config.packages.add(entry);
        } else {
            int newValue = (entry.flags & ~mask) | (mask & values);
            if (newValue == entry.flags) {
                return;
            }
            entry.flags = newValue;
        }
        if (packages != null) {
            for (String packageName : packages) {
                if (entry.packages.contains(packageName)) {
                    continue;
                }
                entry.packages.add(packageName);
            }
        }
        scheduleWriteLocked();
    }

    public void update(int uid, List<String> packages, int mask, int values) {
        synchronized (this) {
            updateLocked(uid, packages, mask, values);
        }
    }

    private void removeLocked(int uid) {
        ShizukuConfig.PackageEntry entry = findLocked(uid);
        if (entry == null) {
            return;
        }
        config.packages.remove(entry);
        scheduleWriteLocked();
    }

    public void remove(int uid) {
        synchronized (this) {
            removeLocked(uid);
        }
    }

    /** Records [uid] with [flags], unless it has a record already. Returns whether it did. */
    public boolean recordIfAbsent(int uid, List<String> packages, int flags) {
        synchronized (this) {
            if (findLocked(uid) != null) {
                return false;
            }
            updateLocked(uid, packages, flags, flags);
            return true;
        }
    }

    /** The UIDs that have a record. */
    public List<Integer> uids() {
        synchronized (this) {
            List<Integer> uids = new ArrayList<>();
            for (ShizukuConfig.PackageEntry entry : config.packages) {
                uids.add(entry.uid);
            }
            return uids;
        }
    }
}
