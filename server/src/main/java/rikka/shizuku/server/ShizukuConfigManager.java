package rikka.shizuku.server;

import rikka.shizuku.server.util.Android17Compat;
import rikka.shizuku.server.util.InstalledPackagesCompat;
import rikka.shizuku.server.util.UsersCompat;
import static rikka.shizuku.server.ServerConstants.PERMISSION;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.AtomicFile;

import androidx.annotation.Nullable;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import kotlin.collections.ArraysKt;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.server.ktx.HandlerKt;
import moe.shizuku.common.util.OsUtils;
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

    /** Where a server started over ADB keeps the config: shell's own folder. */
    private static final File SHELL_FILE = new File("/data/user_de/0/com.android.shell/shizuku.json");

    /**
     * Where a root server keeps it: a folder only root can write to. Not shell's folder, whose
     * owner can put any file there, or a link to any file: a root server would then have taken
     * from shell which apps run as root, and written over what the link named.
     */
    private static final File ROOT_DIR = new File("/data/adb/shizuku");

    private static final boolean ROOT = OsUtils.getUid() == 0;
    private static final File FILE = ROOT ? new File(ROOT_DIR, "shizuku.json") : SHELL_FILE;
    private static final AtomicFile ATOMIC_FILE = new AtomicFile(FILE);

    /** False when the root folder can't be made safe: the config is then kept in memory only. */
    private static boolean sStorageUsable = true;

    /** Whether [load] took the config over from shell's folder, so that it is to be written. */
    private static boolean sTakenOver;

    /**
     * The packages of [uid], empty when it has none, or null when the package manager could not
     * be asked. Not the no-throw lookup, which answers an empty list for both: a failed lookup
     * is no proof of an uninstall, and must not make the server forget what the user allowed
     * and denied.
     */
    @Nullable
    static List<String> packagesForUid(int uid) {
        try {
            String[] packages = PackageManagerApis.getPackagesForUid(uid);
            List<String> list = new ArrayList<>();
            if (packages != null) {
                for (String p : packages) {
                    if (p != null) list.add(p);
                }
            }
            return list;
        } catch (Throwable tr) {
            LOGGER.w(tr, "getPackagesForUid %d", uid);
            return null;
        }
    }

    /** Makes the root folder, owned by root and closed to all others; returns whether it is. */
    private static boolean prepareRootDir() {
        try {
            File parent = ROOT_DIR.getParentFile();
            if (parent != null && !parent.exists() && parent.mkdir()) {
                Os.chmod(parent.getPath(), 0700);
            }
            if (!ROOT_DIR.exists() && !ROOT_DIR.mkdir()) {
                LOGGER.w("can't make %s", ROOT_DIR);
                return false;
            }
            StructStat st = Os.lstat(ROOT_DIR.getPath());
            if (!OsConstants.S_ISDIR(st.st_mode) || st.st_uid != 0) {
                LOGGER.w("%s is not a folder of root's, not using it", ROOT_DIR);
                return false;
            }
            Os.chmod(ROOT_DIR.getPath(), 0700);
            return true;
        } catch (ErrnoException e) {
            LOGGER.w(e, "prepare %s", ROOT_DIR);
            return false;
        }
    }

    /**
     * The config a root server of an earlier version left in shell's folder, or null. Taken only
     * when root wrote it, as its owner says: shell can't make a file of root's, and one shell
     * wrote is not read. Opened without following a link, and checked once open, so that what
     * is read is what was checked.
     */
    @Nullable
    private static ShizukuConfig loadFromRootFileInShellFolder() {
        FileDescriptor fd;
        try {
            fd = Os.open(SHELL_FILE.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW, 0);
        } catch (ErrnoException e) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(fd)) {
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || st.st_uid != 0 || st.st_nlink != 1
                    || (st.st_mode & 0022) != 0) {
                LOGGER.w("%s is not root's, not taken", SHELL_FILE);
                return null;
            }
            ShizukuConfig config = GSON_IN.fromJson(new InputStreamReader(in), ShizukuConfig.class);
            if (config != null) {
                LOGGER.i("config taken over from %s", SHELL_FILE);
            }
            return config;
        } catch (Throwable tr) {
            LOGGER.w(tr, "read %s", SHELL_FILE);
            return null;
        }
    }

    public static ShizukuConfig load() {
        if (ROOT) {
            sStorageUsable = prepareRootDir();
            if (!sStorageUsable) {
                return new ShizukuConfig();
            }
            if (!FILE.exists()) {
                ShizukuConfig config = loadFromRootFileInShellFolder();
                if (config != null) {
                    sTakenOver = true;
                    return config;
                }
            }
        }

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
        if (!sStorageUsable) {
            return;
        }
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

    /**
     * The apps of each user that ask for the permission, as listed at the start: for the first
     * hand-out of the binder, which follows at once and listed every installed app again.
     */
    private final Map<Integer, List<PackageInfo>> clientsAtStart = new ConcurrentHashMap<>();

    /** [clientsAtStart] of [userId], the first time asked only; null after that. */
    @Nullable
    List<PackageInfo> takeClientsAtStart(int userId) {
        return clientsAtStart.remove(userId);
    }

    /** Set once the constructor is done with the config, which it changes without the lock. */
    private boolean ready;

    /**
     * Each recorded uid's flags, read without the lock: every call an app forwards asks for its
     * own, and taking the lock, walking the records and copying one for each was the cost of
     * all of them. Replaced whole, under the lock, whenever a record changes.
     */
    private volatile Map<Integer, Integer> flagsByUid = Collections.emptyMap();

    /**
     * Leaves one entry per uid, as every lookup expects: with two, one lookup took the first and
     * another the last. What they do not agree on is not kept, so an app that one of them allows
     * and the other does not is asked about again. Returns whether there were any.
     */
    private static boolean mergeDuplicates(List<ShizukuConfig.PackageEntry> entries) {
        Map<Integer, ShizukuConfig.PackageEntry> byUid = new HashMap<>();
        boolean merged = false;
        for (Iterator<ShizukuConfig.PackageEntry> it = entries.iterator(); it.hasNext(); ) {
            ShizukuConfig.PackageEntry entry = it.next();
            ShizukuConfig.PackageEntry first = byUid.putIfAbsent(entry.uid, entry);
            if (first == null) {
                continue;
            }
            LOGGER.w("uid %d has more than one entry in the config, merged", entry.uid);
            first.flags &= entry.flags;
            it.remove();
            merged = true;
        }
        return merged;
    }

    public ShizukuConfigManager() {
        this.config = load();

        // Written at once when taken over: until then it would be read from shell's folder again
        // on each start, where shell may delete it, and with it all the user chose.
        boolean changed = sTakenOver;

        if (config.packages == null) {
            config.packages = new ArrayList<>();
            changed = true;
        }
        // A file that was edited or cut short can hold an empty element, and the server must not
        // fail to start over it.
        if (config.packages.removeIf(Objects::isNull)) {
            changed = true;
        }
        if (mergeDuplicates(config.packages)) {
            changed = true;
        }

        for (ShizukuConfig.PackageEntry entry : new ArrayList<>(config.packages)) {
            if (entry.packages == null) {
                entry.packages = new ArrayList<>();
            }

            List<String> packages = packagesForUid(entry.uid);
            if (packages == null) {
                // Not known now, which at boot happens: kept as it is.
                continue;
            }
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
            List<PackageInfo> clients = new ArrayList<>();
            clientsAtStart.put(userId, clients);
            for (PackageInfo pi : InstalledPackagesCompat.getInstalledPackagesNoThrow(PackageManager.GET_PERMISSIONS, userId)) {
                if (pi == null
                        || pi.applicationInfo == null
                        || pi.requestedPermissions == null
                        || !ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                    continue;
                }

                clients.add(pi);
                int uid = pi.applicationInfo.uid;
                Integer held = Android17Compat.checkPermissionOrNull(PERMISSION, uid);
                if (held == null) {
                    // Not known now: what is recorded stays as it is.
                    LOGGER.w("could not check %s of uid %d (%s)", PERMISSION, uid, pi.packageName);
                    continue;
                }
                boolean allowed = held == PackageManager.PERMISSION_GRANTED;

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
        publishLocked();
        if (changed) {
            scheduleWriteLocked();
        }
    }

    private void publishLocked() {
        Map<Integer, Integer> flags = new HashMap<>(config.packages.size() * 2);
        for (ShizukuConfig.PackageEntry entry : config.packages) {
            flags.put(entry.uid, entry.flags);
        }
        flagsByUid = Collections.unmodifiableMap(flags);
    }

    /** The flags recorded for [uid], or null when it has no record. Takes no lock. */
    @Nullable
    public Integer flagsOf(int uid) {
        return flagsByUid.get(uid);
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
        boolean changed = false;
        if (entry == null) {
            entry = new ShizukuConfig.PackageEntry(uid, mask & values);
            config.packages.add(entry);
            changed = true;
        } else {
            int newValue = (entry.flags & ~mask) | (mask & values);
            if (newValue != entry.flags) {
                entry.flags = newValue;
                changed = true;
            }
        }
        // Merged when the flags stay the same too: returning first left out a package that
        // shares the uid, or the packages of a record read with none, and what is ended when the
        // uid goes away is what the record lists.
        if (packages != null) {
            for (String packageName : packages) {
                if (entry.packages.contains(packageName)) {
                    continue;
                }
                entry.packages.add(packageName);
                changed = true;
            }
        }
        if (changed) {
            publishLocked();
            scheduleWriteLocked();
        }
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
        publishLocked();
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
