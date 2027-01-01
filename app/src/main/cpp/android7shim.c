/*
 * Android 7 (API 24/25) 兼容层：为预编译的 libqemu-system-aarch64.so 与 libslirp.so
 * 补齐它们在 API 26 工具链下引用的少量 libc 符号。仅在这些旧系统上通过 LD_PRELOAD 加载，
 * Android 8.0+ 继续使用系统原生实现。
 */
#define _GNU_SOURCE
#include <errno.h>
#include <langinfo.h>
#include <mntent.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <unistd.h>
#include <xlocale.h>

#define WMB_EXPORT __attribute__((visibility("default")))

#ifndef __NR_sync_file_range
#define __NR_sync_file_range 84
#endif
#ifndef __NR_memfd_create
#define __NR_memfd_create 279
#endif

WMB_EXPORT char* hasmntopt(const struct mntent* entry, const char* option) {
    if (entry == NULL || entry->mnt_opts == NULL || option == NULL || option[0] == '\0') {
        return NULL;
    }
    const size_t option_len = strlen(option);
    const char* cursor = entry->mnt_opts;
    while ((cursor = strstr(cursor, option)) != NULL) {
        const int at_start = cursor == entry->mnt_opts || cursor[-1] == ',';
        const int at_end = cursor[option_len] == '\0' || cursor[option_len] == ',';
        if (at_start && at_end) {
            return (char*) cursor;
        }
        cursor += option_len;
    }
    return NULL;
}

WMB_EXPORT char* nl_langinfo(nl_item item) {
    switch (item) {
        case CODESET:
            return (char*) "UTF-8";
        case RADIXCHAR:
            return (char*) ".";
        case THOUSEP:
            return (char*) "";
        default:
            return (char*) "";
    }
}

WMB_EXPORT int pthread_getname_np(pthread_t thread, char* buffer, size_t buffer_len) {
    if (buffer == NULL) {
        return EINVAL;
    }
    if (buffer_len == 0) {
        return ERANGE;
    }
    if (!pthread_equal(thread, pthread_self())) {
        buffer[0] = '\0';
        return ESRCH;
    }
    char name[16];
    memset(name, 0, sizeof(name));
    if (prctl(PR_GET_NAME, name, 0, 0, 0) != 0) {
        return errno;
    }
    strncpy(buffer, name, buffer_len - 1);
    buffer[buffer_len - 1] = '\0';
    return 0;
}

WMB_EXPORT int sync_file_range(int fd, off64_t offset, off64_t nbytes, unsigned int flags) {
    return (int) syscall(__NR_sync_file_range, fd, offset, nbytes, flags);
}

WMB_EXPORT int memfd_create(const char* name, unsigned int flags) {
    return (int) syscall(__NR_memfd_create, name, flags);
}

/* glib 在 API 26 构建下调用的 locale 数字解析入口；bionic 旧系统只有非 _l 版本 */
extern double strtod(const char* __s, char** __end_ptr);

WMB_EXPORT double strtod_l(const char* s, char** end_ptr, locale_t locale) {
    (void) locale;
    return strtod(s, end_ptr);
}
