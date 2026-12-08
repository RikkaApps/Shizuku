package rikka.shizuku.server;

import android.os.Process;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import rikka.shizuku.server.util.Logger;

/**
 * Kills the helper process of a user service.
 *
 * <p>UserServiceRecord#destroy() only talks to the binder owned by the client's service, which
 * usually does not handle the destroy transaction. The app_process helper itself keeps running
 * (reparented to init) after the record is removed, and after a server restart the old helper can
 * stay alive forever.</p>
 *
 * <p>--nice-name overwrites /proc/&lt;pid&gt;/cmdline, so the token from the command line is not
 * visible there. The starter therefore puts the token into the environment as
 * {@value #TOKEN_ENV_NAME}, which survives in /proc/&lt;pid&gt;/environ.</p>
 */
public final class UserServiceProcess {

    private static final Logger LOGGER = new Logger("UserServiceProcess");

    private static final String TOKEN_ENV_NAME = "SHIZUKU_USER_SERVICE_TOKEN";
    private static final String TOKEN_ENV_PREFIX = TOKEN_ENV_NAME + "=";

    private UserServiceProcess() {
    }

    public static void killByToken(String token) {
        if (token == null || token.isEmpty()) {
            return;
        }

        String needle = TOKEN_ENV_PREFIX + token;
        for (int pid : listPids()) {
            String environ = readFile("/proc/" + pid + "/environ");
            if (environ != null && environ.contains(needle)) {
                kill(pid, "for token " + token);
            }
        }
    }

    /**
     * Called once when a new server starts. The native starter has already killed the previous
     * server, so any process carrying our token environment variable belongs to the old server.
     */
    public static void killOrphans() {
        for (int pid : listPids()) {
            String environ = readFile("/proc/" + pid + "/environ");
            if (environ != null && environ.contains(TOKEN_ENV_PREFIX)) {
                kill(pid, "as an orphan of the previous server");
            }
        }
    }

    private static void kill(int pid, String reason) {
        try {
            LOGGER.i("Killing user service process %d (%s)", pid, reason);
            Process.killProcess(pid);
        } catch (Throwable tr) {
            LOGGER.w("Failed to kill user service process %d", pid);
        }
    }

    private static List<Integer> listPids() {
        File[] files = new File("/proc").listFiles();
        if (files == null) {
            return Collections.emptyList();
        }

        List<Integer> pids = new ArrayList<>();
        for (File file : files) {
            String name = file.getName();
            if (name.isEmpty()) {
                continue;
            }
            boolean numeric = true;
            for (int i = 0; i < name.length(); i++) {
                if (!Character.isDigit(name.charAt(i))) {
                    numeric = false;
                    break;
                }
            }
            if (!numeric) {
                continue;
            }
            try {
                pids.add(Integer.parseInt(name));
            } catch (NumberFormatException ignored) {
            }
        }
        return pids;
    }

    private static String readFile(String path) {
        try (InputStream input = new FileInputStream(path)) {
            byte[] buffer = new byte[65536];
            int length = input.read(buffer);
            if (length <= 0) {
                return null;
            }

            StringBuilder sb = new StringBuilder(length);
            for (int i = 0; i < length; i++) {
                char c = (char) (buffer[i] & 0xff);
                sb.append(c == '\0' ? '\n' : c);
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
