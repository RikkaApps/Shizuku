#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <unistd.h>
#include <dirent.h>
#include <ctime>
#include <cstring>
#include <libgen.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/system_properties.h>
#include <cerrno>
#include <csignal>
#include <string>
#include <termios.h>
#include <sys/wait.h>
#include <sys/syscall.h>
#include <poll.h>
#include <vector>
#include "android.h"
#include "misc.h"
#include "selinux.h"
#include "cgroup.h"
#include "logging.h"

/**
 * Closes every descriptor from [low] up, in a child between fork and exec. Read from
 * /proc/self/fd with getdents64 into a buffer on the stack: the parent has other threads, and
 * a child of such may call nothing that allocates. Descriptors the parent opened without
 * O_CLOEXEC, which are other clients' pipes among others, are otherwise left open in it.
 */
static void close_fds_from(int low, int keep = -1) {
    struct linux_dirent64_ {
        unsigned long long d_ino;
        long long d_off;
        unsigned short d_reclen;
        unsigned char d_type;
        char d_name[];
    };
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) {
        // No /proc: as far as the usual limit goes.
        for (int fd = low; fd < 1024; fd++) if (fd != keep) close(fd);
        return;
    }
    alignas(8) char buf[4096];
    for (;;) {
        long n = syscall(SYS_getdents64, dir, buf, sizeof(buf));
        if (n <= 0) break;
        for (long off = 0; off < n;) {
            auto *d = reinterpret_cast<linux_dirent64_ *>(buf + off);
            off += d->d_reclen;
            int fd = 0;
            bool number = d->d_name[0] != '\0';
            for (const char *p = d->d_name; *p; p++) {
                if (*p < '0' || *p > '9') {
                    number = false;
                    break;
                }
                fd = fd * 10 + (*p - '0');
            }
            if (number && fd >= low && fd != dir && fd != keep) close(fd);
        }
    }
    close(dir);
}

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
 * The token of this start, from the manager, handed to the server through a socket: the server
 * answers the manager's challenges with it, which is how the manager tells the server it started
 * from anything else of the server's uid. Never in argv or the environment, which processes of
 * the same uid can read.
 */
static char g_token[65]{0};

/** Reads the token, 64 hex digits and a newline, from stdin, waiting at most 5 seconds. */
static void read_token() {
    char buf[66]{0};
    size_t len = 0;
    while (len < sizeof(buf) - 1) {
        struct pollfd pfd{STDIN_FILENO, POLLIN, 0};
        if (poll(&pfd, 1, 5000) <= 0) break;
        ssize_t n = read(STDIN_FILENO, buf + len, 1);
        if (n <= 0) break;
        if (buf[len] == '\n') break;
        len++;
    }
    if (len != 64) {
        printf("warn: no start token read\n");
        return;
    }
    for (size_t i = 0; i < 64; i++) {
        char c = buf[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
            printf("warn: start token is not hex, ignored\n");
            return;
        }
    }
    memcpy(g_token, buf, 64);
    g_token[64] = '\0';
}

/** How long the server and this process wait for each other over the token. */
#define TOKEN_TIMEOUT_S 15

/**
 * The two ends the token goes through, or false when there is none to give.
 *
 * A socket and not a pipe: a pipe can be opened again through /proc/<pid>/fd by any process of the
 * same uid, for as long as the server's process can be looked into, which is until its own code
 * runs. The token is not even in the socket by then: [give_token] writes it once the server asks,
 * and it asks after closing itself to the others.
 */
static bool open_token_socket(int fds[2]) {
    if (g_token[0] == '\0') return false;
    if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, fds) != 0) {
        printf("warn: can't create a socket for the start token\n");
        return false;
    }
    struct timeval timeout{TOKEN_TIMEOUT_S, 0};
    for (int i = 0; i < 2; i++) {
        setsockopt(fds[i], SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
        setsockopt(fds[i], SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    }
    return true;
}

/** Waits for the server to ask for the token, a byte on [fd], and gives it. */
static void give_token(int fd) {
    char ask;
    ssize_t n;
    do {
        n = read(fd, &ask, 1);
    } while (n < 0 && errno == EINTR);
    if (n == 1) {
        n = send(fd, g_token, 64, MSG_NOSIGNAL);
        if (n != 64) printf("warn: can't give the server its start token\n");
    } else {
        printf("warn: the server did not ask for its start token\n");
    }
    memset(g_token, 0, sizeof(g_token));
    close(fd);
}

/**
 * In the server's child: its end of the socket, [fd], left open over the exec. Returns it, or -1.
 *
 * It keeps its number. Moved to a fixed one it can take the place of a descriptor a library here
 * still writes to: liblog's, whose next line then went to the starter as the server's request.
 */
static int pass_token_socket(int fd) {
    memset(g_token, 0, sizeof(g_token));
    return fcntl(fd, F_SETFD, 0) == 0 ? fd : -1;
}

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

static void run_server(const char *dex_path, const char *main_class, const char *process_name, int token_fd) {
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
if (v == nullptr) { \
    LOGE("out of memory\n"); \
    exit(EXIT_FATAL_APP_PROCESS); \
} \
v_current = (uintptr_t) v + v_size - sizeof(char *); \
*((char **) v_current) = arg ? strdup(arg) : nullptr; \
if (arg && *((char **) v_current) == nullptr) { \
    LOGE("out of memory\n"); \
    exit(EXIT_FATAL_APP_PROCESS); \
}

#define ARG_END(v) ARG_PUSH(v, nullptr)

#define ARG_PUSH_FMT(v, fmt, ...) \
    if (snprintf(buf_##v, PATH_MAX, fmt, __VA_ARGS__) >= PATH_MAX) { \
        LOGE("argument too long\n"); \
        exit(EXIT_FATAL_APP_PROCESS); \
    } \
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
    if (snprintf(lib_path, PATH_MAX, "%s/lib/%s", dirname(dex_path), ABI) >= PATH_MAX) {
        LOGE("library path too long\n");
        exit(EXIT_FATAL_APP_PROCESS);
    }

    ARG(argv)
    ARG_PUSH(argv, "/system/bin/app_process")
    ARG_PUSH_FMT(argv, "-Djava.class.path=%s", dex_path)
    ARG_PUSH_FMT(argv, "-Dshizuku.library.path=%s", lib_path)
    ARG_PUSH_DEBUG_VM_PARAMS(argv)
    ARG_PUSH(argv, "/system/bin")
    ARG_PUSH_FMT(argv, "--nice-name=%s", process_name)
    ARG_PUSH(argv, main_class)
    ARG_PUSH_DEBUG_ONLY(argv, "--debug")
    if (token_fd >= 0) {
        ARG_PUSH_FMT(argv, "--token-fd=%d", token_fd)
    }
    ARG_END(argv)

    LOGD("exec app_process");

    if (execvp((const char *) argv[0], argv)) {
        exit(EXIT_FATAL_APP_PROCESS);
    }
}

static void start_server(const char *path, const char *main_class, const char *process_name) {
    int token_fds[2]{-1, -1};
    bool token = open_token_socket(token_fds);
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
            // Whatever the shell that ran the starter had open, a rish session's among them,
            // is not the server's.
            int token_fd = token ? pass_token_socket(token_fds[1]) : -1;
            close_fds_from(STDERR_FILENO + 1, token_fd);
            run_server(path, main_class, process_name, token_fd);
        }
        default: {
            printf("info: shizuku_server pid is %d\n", pid);
            fflush(stdout);
            if (token) {
                close(token_fds[1]);
                give_token(token_fds[0]);
            }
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
    // By its full path, and run as it is, with no shell parsing a command line in between. pm is
    // a script that runs "cmd" by name: main() has set PATH to the system's own folders already.
    int fds[2];
    if (pipe2(fds, O_CLOEXEC) != 0) {
        return path;
    }
    pid_t pid = fork();
    if (pid < 0) {
        close(fds[0]);
        close(fds[1]);
        return path;
    }
    if (pid == 0) {
        dup2(fds[1], STDOUT_FILENO);
        int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (null_fd >= 0) {
            dup2(null_fd, STDIN_FILENO);
            dup2(null_fd, STDERR_FILENO);
        }
        execl("/system/bin/pm", "pm", "path", PACKAGE_NAME, (char *) nullptr);
        _exit(127);
    }
    close(fds[1]);
    auto f = fdopen(fds[0], "r");
    if (f) {
        char line[PATH_MAX]{0};
        if (fgets(line, PATH_MAX, f)) {
            trim(line);
            if (strstr(line, "package:") == line) {
                path = line + strlen("package:");
            }
        }
        fclose(f);
    } else {
        close(fds[0]);
    }
    int status;
    while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    return path;
}

/**
 * Leaves the caller's environment out of what pm and the server run with where it could change
 * what they load or run: the dynamic linker's variables, the shell's start-up ones, and PATH,
 * which is the system's own folders. The rest (ANDROID_*, BOOTCLASSPATH and the like) is what
 * app_process needs, and is left as it is.
 */
static void sanitize_env() {
    std::vector<std::string> names;
    for (char **e = environ; e && *e; e++) {
        if (strncmp(*e, "LD_", 3) == 0) {
            const char *eq = strchr(*e, '=');
            names.emplace_back(*e, eq ? (size_t) (eq - *e) : strlen(*e));
        }
    }
    for (const auto &name : names) {
        unsetenv(name.c_str());
    }
    unsetenv("ENV");
    unsetenv("BASH_ENV");
    unsetenv("IFS");
    setenv("PATH", "/system/bin:/system/xbin", 1);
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
    // Not handed down from the caller to pm or to the server: either would load or run what they
    // name in a process that runs as root or shell.
    sanitize_env();

    // Run from a session the server itself hosts (rish, or a process an app started), this
    // process's output goes through the server it is about to kill. Writing after that raises
    // SIGPIPE, and a terminal going away raises SIGHUP: either would end it before the new
    // server is started, leaving none. Ignored here, put back for the server.
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, SIG_IGN);

    std::string apk_path;
    bool token_on_stdin = false;
    for (int i = 0; i < argc; ++i) {
        if (strncmp(argv[i], "--apk=", 6) == 0) {
            apk_path = argv[i] + 6;
        } else if (strcmp(argv[i], "--token-stdin") == 0) {
            token_on_stdin = true;
        }
    }
    if (token_on_stdin) {
        // Before the token is in this memory: other processes of the same uid could read it there.
        prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
        read_token();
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

    // Kill the old server, only now that there is a new one to start: ended before, a start that
    // could not find the manager left none.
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

    printf("info: starting server...\n");
    fflush(stdout);
    LOGD("start_server");
    start_server(apk_path.c_str(), SERVER_CLASS_PATH, SERVER_NAME);
}
