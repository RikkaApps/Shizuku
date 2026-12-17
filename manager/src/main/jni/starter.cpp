#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <unistd.h>
#include <dirent.h>
#include <ctime>
#include <cstring>
#include <libgen.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <cerrno>
#include <csignal>
#include <string>
#include <termios.h>
#include "android.h"
#include "misc.h"
#include "selinux.h"
#include "cgroup.h"
#include "logging.h"

#ifdef DEBUG
#define JAVA_DEBUGGABLE
#endif

#define perrorf(...) fprintf(stderr, __VA_ARGS__)

#define EXIT_FATAL_SET_CLASSPATH 3
#define EXIT_FATAL_FORK 4
#define EXIT_FATAL_APP_PROCESS 5
#define EXIT_FATAL_UID 6
#define EXIT_FATAL_PM_PATH 7
#define EXIT_FATAL_KILL 9
#define EXIT_FATAL_BINDER_BLOCKED_BY_SELINUX 10

#define PACKAGE_NAME "moe.shizuku.privileged.api"
#define SERVER_NAME "shizuku_server"
#define SERVER_CLASS_PATH "rikka.shizuku.server.ShizukuService"

#if defined(__arm__)
#define ABI "arm"
#elif defined(__i386__)
#define ABI "x86"
#elif defined(__x86_64__)
#define ABI "x86_64"
#elif defined(__aarch64__)
#define ABI "arm64"
#endif

/**
 * The real uid of [pid], from the "Uid:" line of its status, or -1. Not from who owns its /proc
 * files: those are reported as root's for a process that made itself non-dumpable.
 */
static int get_proc_uid(pid_t pid) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/status", pid);
    FILE *file = fopen(path, "re");
    if (file == nullptr) return -1;
    char line[256];
    int uid = -1;
    while (fgets(line, sizeof(line), file) != nullptr) {
        if (strncmp(line, "Uid:", 4) == 0) {
            uid = (int) strtol(line + 4, nullptr, 10);
            break;
        }
    }
    fclose(file);
    return uid;
}

static void run_server(const char *dex_path, const char *main_class, const char *process_name) {
    // Started from a process the server ran for an app, this one carries that app's mark (see
    // ProcessTree.OWNER_ENV). The server must not inherit it.
    unsetenv("SHIZUKU_CLIENT_UID");

    if (setenv("CLASSPATH", dex_path, true)) {
        LOGE("can't set CLASSPATH\n");
        exit(EXIT_FATAL_SET_CLASSPATH);
    }

#define ARG(v) char **v = nullptr; \
    char buf_##v[PATH_MAX]; \
    size_t v_size = 0; \
    uintptr_t v_current = 0;
#define ARG_PUSH(v, arg) v_size += sizeof(char *); \
if (v == nullptr) { \
    v = (char **) malloc(v_size); \
} else { \
    v = (char **) realloc(v, v_size);\
} \
v_current = (uintptr_t) v + v_size - sizeof(char *); \
*((char **) v_current) = arg ? strdup(arg) : nullptr;

#define ARG_END(v) ARG_PUSH(v, nullptr)

#define ARG_PUSH_FMT(v, fmt, ...) snprintf(buf_##v, PATH_MAX, fmt, __VA_ARGS__); \
    ARG_PUSH(v, buf_##v)

#ifdef JAVA_DEBUGGABLE
#define ARG_PUSH_DEBUG_ONLY(v, arg) ARG_PUSH(v, arg)
#define ARG_PUSH_DEBUG_VM_PARAMS(v) \
    if (android_get_device_api_level() >= 30) { \
        ARG_PUSH(v, "-Xcompiler-option"); \
        ARG_PUSH(v, "--debuggable"); \
        ARG_PUSH(v, "-XjdwpProvider:adbconnection"); \
        ARG_PUSH(v, "-XjdwpOptions:suspend=n,server=y"); \
    } else if (android_get_device_api_level() >= 28) { \
        ARG_PUSH(v, "-Xcompiler-option"); \
        ARG_PUSH(v, "--debuggable"); \
        ARG_PUSH(v, "-XjdwpProvider:internal"); \
        ARG_PUSH(v, "-XjdwpOptions:transport=dt_android_adb,suspend=n,server=y"); \
    } else { \
        ARG_PUSH(v, "-Xcompiler-option"); \
        ARG_PUSH(v, "--debuggable"); \
        ARG_PUSH(v, "-agentlib:jdwp=transport=dt_android_adb,suspend=n,server=y"); \
    }
#else
#define ARG_PUSH_DEBUG_VM_PARAMS(v)
#define ARG_PUSH_DEBUG_ONLY(v, arg)
#endif

    char lib_path[PATH_MAX]{0};
    snprintf(lib_path, PATH_MAX, "%s/lib/%s", dirname(dex_path), ABI);

    ARG(argv)
    ARG_PUSH(argv, "/system/bin/app_process")
    ARG_PUSH_FMT(argv, "-Djava.class.path=%s", dex_path)
    ARG_PUSH_FMT(argv, "-Dshizuku.library.path=%s", lib_path)
    ARG_PUSH_DEBUG_VM_PARAMS(argv)
    ARG_PUSH(argv, "/system/bin")
    ARG_PUSH_FMT(argv, "--nice-name=%s", process_name)
    ARG_PUSH(argv, main_class)
    ARG_PUSH_DEBUG_ONLY(argv, "--debug")
    ARG_END(argv)

    LOGD("exec app_process");

    if (execvp((const char *) argv[0], argv)) {
        exit(EXIT_FATAL_APP_PROCESS);
    }
}

static void start_server(const char *path, const char *main_class, const char *process_name) {
    pid_t pid = fork();
    switch (pid) {
        case -1: {
            perrorf("fatal: can't fork\n");
            exit(EXIT_FATAL_FORK);
        }
        case 0: {
            LOGD("child");
            signal(SIGPIPE, SIG_DFL);
            signal(SIGHUP, SIG_DFL);
            setsid();
            chdir("/");
            int fd = open("/dev/null", O_RDWR);
            if (fd != -1) {
                dup2(fd, STDIN_FILENO);
                dup2(fd, STDOUT_FILENO);
                dup2(fd, STDERR_FILENO);
                if (fd > 2) close(fd);
            }
            run_server(path, main_class, process_name);
        }
        default: {
            printf("info: shizuku_server pid is %d\n", pid);
            printf("info: shizuku_starter exit with 0\n");
            exit(EXIT_SUCCESS);
        }
    }
}

static int check_selinux(const char *s, const char *t, const char *c, const char *p) {
    int res = se::selinux_check_access(s, t, c, p, nullptr);
#ifndef DEBUG
    if (res != 0) {
#endif
    printf("info: selinux_check_access %s %s %s %s: %d\n", s, t, c, p, res);
    fflush(stdout);
#ifndef DEBUG
    }
#endif
    return res;
}

static int switch_cgroup() {
    int pid = getpid();
    if (cgroup::switch_cgroup("/acct", pid)) {
        printf("info: switch cgroup succeeded, cgroup in /acct\n");
        return 0;
    }
    if (cgroup::switch_cgroup("/dev/cg2_bpf", pid)) {
        printf("info: switch cgroup succeeded, cgroup in /dev/cg2_bpf\n");
        return 0;
    }
    if (cgroup::switch_cgroup("/sys/fs/cgroup", pid)) {
        printf("info: switch cgroup succeeded, cgroup in /sys/fs/cgroup\n");
        return 0;
    }
    char buf[PROP_VALUE_MAX + 1];
    if (__system_property_get("ro.config.per_app_memcg", buf) > 0 &&
        strncmp(buf, "false", 5) != 0) {
        if (cgroup::switch_cgroup("/dev/memcg/apps", pid)) {
            printf("info: switch cgroup succeeded, cgroup in /dev/memcg/apps\n");
            return 0;
        }
    }
    printf("warn: can't switch cgroup\n");
    fflush(stdout);
    return -1;
}

/** The package manager's path of the manager's base apk, or an empty string. */
static std::string pm_apk_path() {
    std::string path;
    // By its full path: not whatever "pm" the caller's PATH names first.
    auto f = popen("/system/bin/pm path " PACKAGE_NAME, "r");
    if (f) {
        char line[PATH_MAX]{0};
        if (fgets(line, PATH_MAX, f)) {
            trim(line);
            if (strstr(line, "package:") == line) {
                path = line + strlen("package:");
            }
        }
        pclose(f);
    }
    return path;
}

/**
 * Whether [path] is where the package manager installs the manager:
 * /data/app/[~~<random>/]moe.shizuku.privileged.api-<random>/base.apk, owned by system. For when
 * the package manager cannot be asked yet (a root start early in boot).
 */
static bool is_installed_manager_apk(const char *path) {
    char real[PATH_MAX];
    if (!realpath(path, real)) return false;
    std::string r(real);

    static const std::string data_app = "/data/app/";
    static const std::string base_apk = "/base.apk";
    if (r.compare(0, data_app.size(), data_app) != 0) return false;
    if (r.size() <= data_app.size() + base_apk.size()
        || r.compare(r.size() - base_apk.size(), base_apk.size(), base_apk) != 0) {
        return false;
    }
    auto dir = r.substr(0, r.size() - base_apk.size());
    auto name = dir.substr(dir.rfind('/') + 1);
    if (name.rfind(PACKAGE_NAME "-", 0) != 0) return false;

    struct stat st{};
    return stat(real, &st) == 0 && S_ISREG(st.st_mode) && st.st_uid == 1000 /* AID_SYSTEM */;
}

/** Whether [a] and [b] are the same file. */
static bool same_file(const char *a, const char *b) {
    struct stat sa{}, sb{};
    return stat(a, &sa) == 0 && stat(b, &sb) == 0 && sa.st_dev == sb.st_dev && sa.st_ino == sb.st_ino;
}

/** [path] with every link resolved, or an empty string. */
static std::string real_path(const std::string &path) {
    char real[PATH_MAX];
    return realpath(path.c_str(), real) ? std::string(real) : std::string();
}

int main(int argc, char *argv[]) {
    // Not handed down from the caller to pm or to the server: either would load what they name
    // into a process that runs as root or shell.
    unsetenv("LD_PRELOAD");
    unsetenv("LD_LIBRARY_PATH");

    // Run from a session the server itself hosts (rish, or a process an app started), this
    // process's output goes through the server it is about to kill. Writing after that raises
    // SIGPIPE, and a terminal going away raises SIGHUP: either would end it before the new
    // server is started, leaving none. Ignored here, put back for the server.
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, SIG_IGN);

    std::string apk_path;
    for (int i = 0; i < argc; ++i) {
        if (strncmp(argv[i], "--apk=", 6) == 0) {
            apk_path = argv[i] + 6;
        }
    }

    uid_t uid = getuid();
    if (uid != 0 && uid != 2000) {
        perrorf("fatal: run Shizuku from non root nor adb user (uid=%d).\n", uid);
        exit(EXIT_FATAL_UID);
    }

    se::init();

    if (uid == 0) {
        switch_cgroup();

        if (android_get_device_api_level() >= 29) {
            printf("info: switching mount namespace to init...\n");
            switch_mnt_ns(1);
        }
    }

    if (uid == 0) {
        char *context = nullptr;
        if (se::getcon(&context) == 0) {
            int res = 0;

            res |= check_selinux("u:r:untrusted_app:s0", context, "binder", "call");
            res |= check_selinux("u:r:untrusted_app:s0", context, "binder", "transfer");

            if (res != 0) {
                perrorf("fatal: the su you are using does not allow app (u:r:untrusted_app:s0) to connect to su (%s) with binder.\n",
                        context);
                se::freecon(context);
                exit(EXIT_FATAL_BINDER_BLOCKED_BY_SELINUX);
            }
            se::freecon(context);
        }
    }

    printf("info: starter begin\n");
    fflush(stdout);

    // kill old server
    printf("info: killing old process...\n");
    fflush(stdout);

    foreach_proc([](pid_t pid) {
        if (pid == getpid() || pid == getppid()) return;

        char name[1024];
        if (get_proc_name(pid, name, 1024) != 0) return;

        if (strcmp(SERVER_NAME, name) != 0)
            return;

        // A server runs as root or shell. Anything else that calls itself so is an app that
        // renamed one of its processes, and must not stop this start.
        int proc_uid = get_proc_uid(pid);
        if (proc_uid < 0) return;
        if (proc_uid != 0 && proc_uid != 2000) {
            printf("warn: skipped %d (%s), uid %d is not a server's\n", pid, name, proc_uid);
            return;
        }

        if (kill(pid, SIGKILL) == 0)
            printf("info: killed %d (%s)\n", pid, name);
        else if (errno == EPERM) {
            perrorf("fatal: can't kill %d, please try to stop existing Shizuku from app first.\n", pid);
            exit(EXIT_FATAL_KILL);
        } else {
            printf("warn: failed to kill %d (%s)\n", pid, name);
        }
    });

    // The server is loaded from this apk and runs as root or shell, so it must be the installed
    // manager's: anything that can run this starter could name its own apk otherwise. The
    // package manager says which; a path from argv is taken when it agrees, or, when it cannot
    // be asked, when it is where the manager is installed.
    //
    // The path used is the file's real one, links resolved: the server's native libraries are
    // looked for next to it, and a link elsewhere to the real APK passed the checks and then had
    // them loaded from the link's folder.
    auto pm_path = pm_apk_path();
    if (!pm_path.empty()) {
        if (!apk_path.empty() && !same_file(apk_path.c_str(), pm_path.c_str())) {
            printf("warn: apk path from argv is not the installed manager, ignored: %s\n", apk_path.c_str());
        }
        apk_path = real_path(pm_path);
    } else if (!apk_path.empty()) {
        if (is_installed_manager_apk(apk_path.c_str())) {
            printf("info: use apk path from argv\n");
            apk_path = real_path(apk_path);
        } else {
            printf("warn: apk path from argv is not the installed manager, ignored: %s\n", apk_path.c_str());
            apk_path.clear();
        }
    }
    fflush(stdout);

    if (apk_path.empty()) {
        perrorf("fatal: can't get path of manager\n");
        exit(EXIT_FATAL_PM_PATH);
    }

    printf("info: apk path is %s\n", apk_path.c_str());
    if (access(apk_path.c_str(), R_OK) != 0) {
        perrorf("fatal: can't access manager %s\n", apk_path.c_str());
        exit(EXIT_FATAL_PM_PATH);
    }

    printf("info: starting server...\n");
    fflush(stdout);
    LOGD("start_server");
    start_server(apk_path.c_str(), SERVER_CLASS_PATH, SERVER_NAME);
}
