#include <fcntl.h>
#include <cstring>
#include <unistd.h>
#include <dlfcn.h>
#include <cerrno>
#include <syscall.h>
#include <cstdlib>
#include "selinux.h"

namespace se {

    static int __getcon(char **context) {
        if (context == nullptr)
            return -1;
        *context = nullptr;

        int fd = open("/proc/self/attr/current", O_RDONLY | O_CLOEXEC);
        if (fd < 0)
            return fd;

        char *buf;
        size_t size;
        int errno_hold;
        ssize_t ret;

        long page_size = sysconf(_SC_PAGE_SIZE);
        size = page_size > 0 ? (size_t) page_size : 4096;
        buf = (char *) malloc(size);
        if (!buf) {
            ret = -1;
            goto out;
        }
        memset(buf, 0, size);

        do {
            ret = read(fd, buf, size - 1);
        } while (ret < 0 && errno == EINTR);
        if (ret < 0)
            goto out2;

        if (ret == 0) {
            ret = -1;
            goto out2;
        }

        *context = strdup(buf);
        if (!(*context)) {
            ret = -1;
            goto out2;
        }
        ret = 0;
        out2:
        free(buf);
        out:
        errno_hold = errno;
        close(fd);
        errno = errno_hold;
        return ret < 0 ? -1 : 0;
    }

    static int __setcon(const char *ctx) {
        if (ctx == nullptr) {
            errno = EINVAL;
            return -1;
        }
        int fd = open("/proc/self/attr/current", O_WRONLY | O_CLOEXEC);
        if (fd < 0)
            return fd;
        size_t len = strlen(ctx) + 1;
        ssize_t rc = TEMP_FAILURE_RETRY(write(fd, ctx, len));
        int errno_hold = errno;
        close(fd);
        errno = errno_hold;
        return (rc < 0 || (size_t) rc != len) ? -1 : 0;
    }

    static int __setfilecon(const char *path, const char *ctx) {
        int rc = syscall(__NR_setxattr, path, "security.selinux"/*XATTR_NAME_SELINUX*/, ctx,
                         strlen(ctx) + 1, 0);
        if (rc != 0) {
            return -1;
        }
        return 0;
    }

    static int __selinux_check_access(const char *scon, const char *tcon,
                                      const char *tclass, const char *perm, void *auditdata) {
        return 0;
    }

    static void __freecon(char *con) {
        free(con);
    }

    getcon_t *getcon = __getcon;
    setcon_t *setcon = __setcon;
    setfilecon_t *setfilecon = __setfilecon;
    selinux_check_access_t *selinux_check_access = __selinux_check_access;
    freecon_t *freecon = __freecon;

    void init() {
        if (access("/system/lib/libselinux.so", F_OK) != 0 && access("/system/lib64/libselinux.so", F_OK) != 0)
            return;

        void *handle = dlopen("libselinux.so", RTLD_LAZY | RTLD_LOCAL);
        if (handle == nullptr)
            return;

        auto *sym_getcon = (getcon_t *) dlsym(handle, "getcon");
        auto *sym_freecon = (freecon_t *) dlsym(handle, "freecon");
        if (sym_getcon != nullptr && sym_freecon != nullptr) {
            getcon = sym_getcon;
            freecon = sym_freecon;
        }
        if (auto *sym = (setcon_t *) dlsym(handle, "setcon")) {
            setcon = sym;
        }
        if (auto *sym = (setfilecon_t *) dlsym(handle, "setfilecon")) {
            setfilecon = sym;
        }
        if (auto *sym = (selinux_check_access_t *) dlsym(handle, "selinux_check_access")) {
            selinux_check_access = sym;
        }
    }
}
