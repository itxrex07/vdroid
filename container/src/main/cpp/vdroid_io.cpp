#include <android/dlext.h>
#include <android/log.h>
#include <atomic>
#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <link.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/time.h>
#include <unistd.h>

#define LOG_TAG "VdroIdIo"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

JavaVM* g_vm = nullptr;
jclass g_jclass = nullptr;
jmethodID g_gnp_mid = nullptr;
char g_host_pkg[256] = {0};
char g_host_data_prefix1[320] = {0}; // /data/user/0/<host>/
size_t g_host_data_prefix1_len = 0;
char g_host_data_prefix2[320] = {0}; // /data/data/<host>/
size_t g_host_data_prefix2_len = 0;
char g_host_profiles_prefix[340] = {0}; // /data/user/0/<host>/cache/profiles/
std::atomic<bool> g_initialized{false};

thread_local int t_in_hook = 0;

struct ScopedGuard {
    bool active;
    ScopedGuard() : active(t_in_hook == 0) {
        if (active) t_in_hook = 1;
    }
    ~ScopedGuard() {
        if (active) t_in_hook = 0;
    }
};

bool should_skip_path(const char* path) {
    if (!path || path[0] != '/') return true;
    // Fast skip for system/kernel/ART-profile paths
    if (strncmp(path, "/system/", 8) == 0 ||
        strncmp(path, "/apex/", 6) == 0 ||
        strncmp(path, "/vendor/", 8) == 0 ||
        strncmp(path, "/product/", 9) == 0 ||
        strncmp(path, "/proc/", 6) == 0 ||
        strncmp(path, "/sys/", 5) == 0 ||
        strncmp(path, "/dev/", 5) == 0 ||
        strncmp(path, "/data/misc/", 11) == 0 ||
        strncmp(path, "/data/dalvik-cache/", 19) == 0 ||
        strncmp(path, "/data/apex/", 11) == 0 ||
        strncmp(path, "/data/local/", 12) == 0) {
        return true;
    }
    // Never redirect our own host rootfs / data paths
    if (g_host_data_prefix1_len && strncmp(path, g_host_data_prefix1, g_host_data_prefix1_len) == 0) {
        return true;
    }
    if (g_host_data_prefix2_len && strncmp(path, g_host_data_prefix2, g_host_data_prefix2_len) == 0) {
        return true;
    }
    // Redirect /data/, /sdcard/, /storage/
    if (strncmp(path, "/data/", 6) == 0 ||
        strncmp(path, "/sdcard/", 8) == 0 ||
        strncmp(path, "/storage/", 9) == 0) {
        return false;
    }
    return true;
}

struct PrefixRule {
    char src[256];
    size_t src_len;
    char dst[512];
};
constexpr int kPrefixCacheCap = 128;
PrefixRule g_prefix_cache[kPrefixCacheCap];
std::atomic<int> g_prefix_count{0};
pthread_mutex_t g_cache_mutex = PTHREAD_MUTEX_INITIALIZER;

size_t extract_src_prefix_len(const char* path) {
    // /data/user/<uid>/<pkg>/...
    if (strncmp(path, "/data/user/", 11) == 0) {
        const char* p = strchr(path + 11, '/');
        if (p) {
            const char* p2 = strchr(p + 1, '/');
            if (p2) return static_cast<size_t>((p2 + 1) - path);
        }
    }
    // /data/user_de/<uid>/<pkg>/...
    if (strncmp(path, "/data/user_de/", 14) == 0) {
        const char* p = strchr(path + 14, '/');
        if (p) {
            const char* p2 = strchr(p + 1, '/');
            if (p2) return static_cast<size_t>((p2 + 1) - path);
        }
    }
    // /data/data/<pkg>/...
    if (strncmp(path, "/data/data/", 11) == 0) {
        const char* p = strchr(path + 11, '/');
        if (p) return static_cast<size_t>((p + 1) - path);
    }
    // /data/app/<entry>/...
    if (strncmp(path, "/data/app/", 10) == 0) {
        const char* p = strchr(path + 10, '/');
        if (p) return static_cast<size_t>((p + 1) - path);
    }
    // /storage/emulated/<uid>/...
    if (strncmp(path, "/storage/emulated/", 18) == 0) {
        const char* p = strchr(path + 18, '/');
        if (p) return static_cast<size_t>((p + 1) - path);
    }
    // /sdcard/...
    if (strncmp(path, "/sdcard/", 8) == 0) {
        return 8;
    }
    return 0;
}

static void ensure_parent_dirs(const char* file_path, size_t start_offset) {
    char tmp[PATH_MAX];
    size_t len = strlen(file_path);
    if (len == 0 || len >= sizeof(tmp)) return;
    memcpy(tmp, file_path, len + 1);
    size_t i = (start_offset > 1 && start_offset < len) ? start_offset : 1;
    for (char* p = tmp + i; *p; ++p) {
        if (*p == '/') {
            *p = '\0';
            mkdir(tmp, 0700);
            *p = '/';
        }
    }
}

static pthread_key_t g_jni_detach_key;
static pthread_once_t g_jni_key_once = PTHREAD_ONCE_INIT;

static void detach_current_thread(void* vm_ptr) {
    auto* vm = static_cast<JavaVM*>(vm_ptr);
    if (vm) vm->DetachCurrentThread();
}

static void init_jni_detach_key() {
    pthread_key_create(&g_jni_detach_key, detach_current_thread);
}

static JNIEnv* get_jni_env(JavaVM* vm) {
    if (!vm) return nullptr;
    JNIEnv* env = nullptr;
    jint rc = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (rc == JNI_OK) return env;
    if (rc == JNI_EDETACHED) {
        if (vm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
            pthread_once(&g_jni_key_once, init_jni_detach_key);
            pthread_setspecific(g_jni_detach_key, vm);
            return env;
        }
    }
    return nullptr;
}

static jstring utf8_to_jstring(JNIEnv* env, const char* s) {
    if (!s) return nullptr;
    bool ascii = true;
    size_t len = 0;
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(s); *p; ++p, ++len) {
        if (*p >= 0x80) ascii = false;
    }
    if (ascii) return env->NewStringUTF(s);
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(len));
    if (!bytes) return nullptr;
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(len), reinterpret_cast<const jbyte*>(s));
    jclass str_cls = env->FindClass("java/lang/String");
    jmethodID ctor = str_cls ? env->GetMethodID(str_cls, "<init>", "([BLjava/lang/String;)V") : nullptr;
    jstring charset = ctor ? env->NewStringUTF("UTF-8") : nullptr;
    jstring res = (str_cls && ctor && charset)
        ? static_cast<jstring>(env->NewObject(str_cls, ctor, bytes, charset))
        : nullptr;
    if (charset) env->DeleteLocalRef(charset);
    if (str_cls) env->DeleteLocalRef(str_cls);
    env->DeleteLocalRef(bytes);
    return res;
}

// Translates virtual path -> physical path into out_buf. Returns out_buf if translated, else path.
const char* translate_path(const char* path, char* out_buf, size_t out_size) {
    if (!g_initialized.load(std::memory_order_acquire) || !g_vm || !g_jclass || !g_gnp_mid) return path;
    if (path && g_host_profiles_prefix[0] && strncmp(path, "/data/misc/profiles/", 20) == 0) {
        int n = snprintf(out_buf, out_size, "%s%s", g_host_profiles_prefix, path + 20);
        if (n < 0 || static_cast<size_t>(n) >= out_size) return path;
        ensure_parent_dirs(out_buf, strlen(g_host_profiles_prefix));
        return out_buf;
    }
    if (should_skip_path(path)) return path;

    // Lock-free read of append-only g_prefix_cache (writers hold g_cache_mutex and publish with release).
    const int count = g_prefix_count.load(std::memory_order_acquire);
    for (int i = 0; i < count; ++i) {
        size_t slen = g_prefix_cache[i].src_len;
        if (strncmp(path, g_prefix_cache[i].src, slen) == 0) {
            int n = snprintf(out_buf, out_size, "%s%s", g_prefix_cache[i].dst, path + slen);
            return (n >= 0 && static_cast<size_t>(n) < out_size) ? out_buf : path;
        }
        if (slen > 1 && strncmp(path, g_prefix_cache[i].src, slen - 1) == 0 && path[slen - 1] == '\0') {
            int n = snprintf(out_buf, out_size, "%s", g_prefix_cache[i].dst);
            if (n < 0 || static_cast<size_t>(n) >= out_size) return path;
            size_t dlen = strlen(out_buf);
            if (dlen > 1 && out_buf[dlen - 1] == '/') out_buf[dlen - 1] = '\0';
            return out_buf;
        }
    }

    JNIEnv* env = get_jni_env(g_vm);
    if (!env) {
        return path;
    }

    char probe_buf[PATH_MAX];
    const char* query_path = path;
    bool appended_slash = false;
    if (extract_src_prefix_len(path) == 0 &&
        (strncmp(path, "/data/user/", 11) == 0 ||
         strncmp(path, "/data/user_de/", 14) == 0 ||
         strncmp(path, "/data/data/", 11) == 0 ||
         strncmp(path, "/storage/emulated/", 18) == 0)) {
        size_t plen = strlen(path);
        if (plen > 0 && plen + 2 < sizeof(probe_buf) && path[plen - 1] != '/') {
            snprintf(probe_buf, sizeof(probe_buf), "%s/", path);
            query_path = probe_buf;
            appended_slash = true;
        }
    }

    jstring jpath = utf8_to_jstring(env, query_path);
    if (!jpath) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return path;
    }
    jstring jres = static_cast<jstring>(env->CallStaticObjectMethod(g_jclass, g_gnp_mid, jpath, 1));
    env->DeleteLocalRef(jpath);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return path;
    }
    if (!jres) return path;

    const char* res_chars = env->GetStringUTFChars(jres, nullptr);
    if (res_chars) {
        if (res_chars[0] != '\0' && strcmp(res_chars, query_path) != 0) {
            int n = snprintf(out_buf, out_size, "%s", res_chars);
            if (n < 0 || static_cast<size_t>(n) >= out_size) {
                env->ReleaseStringUTFChars(jres, res_chars);
                env->DeleteLocalRef(jres);
                return path;
            }
            if (appended_slash) {
                size_t olen = strlen(out_buf);
                if (olen > 1 && out_buf[olen - 1] == '/') out_buf[olen - 1] = '\0';
            }

            size_t src_len = extract_src_prefix_len(path);
            if (src_len > 0 && src_len < 256) {
                const char* suffix = path + src_len;
                size_t suffix_len = strlen(suffix);
                size_t res_len = strlen(res_chars);
                if (res_len > suffix_len && strcmp(res_chars + (res_len - suffix_len), suffix) == 0) {
                    size_t dst_len = res_len - suffix_len;
                    if (dst_len < 512) {
                        pthread_mutex_lock(&g_cache_mutex);
                        const int cur_count = g_prefix_count.load(std::memory_order_relaxed);
                        bool exists = false;
                        for (int i = 0; i < cur_count; ++i) {
                            if (g_prefix_cache[i].src_len == src_len &&
                                strncmp(g_prefix_cache[i].src, path, src_len) == 0) {
                                exists = true;
                                break;
                            }
                        }
                        if (!exists && cur_count < kPrefixCacheCap) {
                            PrefixRule& r = g_prefix_cache[cur_count];
                            memcpy(r.src, path, src_len);
                            r.src[src_len] = '\0';
                            r.src_len = src_len;
                            memcpy(r.dst, res_chars, dst_len);
                            r.dst[dst_len] = '\0';
                            g_prefix_count.store(cur_count + 1, std::memory_order_release);
                        }
                        pthread_mutex_unlock(&g_cache_mutex);
                    }
                }
            }

            env->ReleaseStringUTFChars(jres, res_chars);
            env->DeleteLocalRef(jres);
            return out_buf;
        }
        env->ReleaseStringUTFChars(jres, res_chars);
    }
    env->DeleteLocalRef(jres);
    return path;
}

// --- Hooked libc functions ---

static inline bool open_needs_mode(int flags) {
    return (flags & O_CREAT) != 0 || ((flags & O_TMPFILE) == O_TMPFILE);
}

int my_open(const char* pathname, int flags, ...) {
    mode_t mode = 0;
    const bool needs_mode = open_needs_mode(flags);
    if (needs_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return needs_mode ? open(p, flags, mode) : open(p, flags);
}

int my_open64(const char* pathname, int flags, ...) {
    mode_t mode = 0;
    const bool needs_mode = open_needs_mode(flags);
    if (needs_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return needs_mode ? open64(p, flags, mode) : open64(p, flags);
}

int my_open_2(const char* pathname, int flags) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return open(p, flags);
}

int my_openat(int dirfd, const char* pathname, int flags, ...) {
    mode_t mode = 0;
    const bool needs_mode = open_needs_mode(flags);
    if (needs_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return needs_mode ? openat(dirfd, p, flags, mode) : openat(dirfd, p, flags);
}

int my_openat64(int dirfd, const char* pathname, int flags, ...) {
    mode_t mode = 0;
    const bool needs_mode = open_needs_mode(flags);
    if (needs_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return needs_mode ? openat64(dirfd, p, flags, mode) : openat64(dirfd, p, flags);
}

int my_openat_2(int dirfd, const char* pathname, int flags) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return openat(dirfd, p, flags);
}

int my_access(const char* pathname, int mode) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return access(p, mode);
}

int my_faccessat(int dirfd, const char* pathname, int mode, int flags) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return faccessat(dirfd, p, mode, flags);
}

int my_stat(const char* pathname, struct stat* statbuf) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return stat(p, statbuf);
}

int my_lstat(const char* pathname, struct stat* statbuf) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return lstat(p, statbuf);
}

int my_fstatat(int dirfd, const char* pathname, struct stat* statbuf, int flags) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return fstatat(dirfd, p, statbuf, flags);
}

ssize_t my_readlinkat(int dirfd, const char* pathname, char* out, size_t bufsiz) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return readlinkat(dirfd, p, out, bufsiz);
}

int my_mkdirat(int dirfd, const char* pathname, mode_t mode) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return mkdirat(dirfd, p, mode);
}

int my_unlinkat(int dirfd, const char* pathname, int flags) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return unlinkat(dirfd, p, flags);
}

int my_renameat(int olddirfd, const char* oldpath, int newdirfd, const char* newpath) {
    ScopedGuard guard;
    char buf1[PATH_MAX];
    char buf2[PATH_MAX];
    const char* p1 = guard.active ? translate_path(oldpath, buf1, sizeof(buf1)) : oldpath;
    const char* p2 = guard.active ? translate_path(newpath, buf2, sizeof(buf2)) : newpath;
    return renameat(olddirfd, p1, newdirfd, p2);
}

FILE* my_fopen(const char* pathname, const char* mode) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return fopen(p, mode);
}

DIR* my_opendir(const char* name) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(name, buf, sizeof(buf)) : name;
    return opendir(p);
}

int my_mkdir(const char* pathname, mode_t mode) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return mkdir(p, mode);
}

int my_rmdir(const char* pathname) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return rmdir(p);
}

int my_unlink(const char* pathname) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return unlink(p);
}

int my_remove(const char* pathname) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return remove(p);
}

int my_rename(const char* oldpath, const char* newpath) {
    ScopedGuard guard;
    char buf1[PATH_MAX];
    char buf2[PATH_MAX];
    const char* p1 = guard.active ? translate_path(oldpath, buf1, sizeof(buf1)) : oldpath;
    const char* p2 = guard.active ? translate_path(newpath, buf2, sizeof(buf2)) : newpath;
    return rename(p1, p2);
}

ssize_t my_readlink(const char* pathname, char* out, size_t bufsiz) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return readlink(p, out, bufsiz);
}

int my_chmod(const char* pathname, mode_t mode) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return chmod(p, mode);
}

int my_chown(const char* pathname, uid_t owner, gid_t group) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return chown(p, owner, group);
}

int my_lchown(const char* pathname, uid_t owner, gid_t group) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(pathname, buf, sizeof(buf)) : pathname;
    return lchown(p, owner, group);
}

int my_truncate(const char* path, off_t length) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(path, buf, sizeof(buf)) : path;
    return truncate(p, length);
}

int my_truncate64(const char* path, off64_t length) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(path, buf, sizeof(buf)) : path;
    return truncate64(p, length);
}

int my_statfs(const char* path, struct statfs* sbuf) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(path, buf, sizeof(buf)) : path;
    return statfs(p, sbuf);
}

int my_statfs64(const char* path, struct statfs64* sbuf) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(path, buf, sizeof(buf)) : path;
    return statfs64(p, sbuf);
}

int my_statvfs(const char* path, struct statvfs* sbuf) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(path, buf, sizeof(buf)) : path;
    return statvfs(p, sbuf);
}

char* my_realpath(const char* path, char* resolved_path) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(path, buf, sizeof(buf)) : path;
    return realpath(p, resolved_path);
}

int my_utimensat(int dirfd, const char* pathname, const struct timespec times[2], int flags) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = (guard.active && pathname && (dirfd == AT_FDCWD || pathname[0] == '/'))
                        ? translate_path(pathname, buf, sizeof(buf))
                        : pathname;
    return utimensat(dirfd, p, times, flags);
}

int my_utimes(const char* filename, const struct timeval times[2]) {
    ScopedGuard guard;
    char buf[PATH_MAX];
    const char* p = guard.active ? translate_path(filename, buf, sizeof(buf)) : filename;
    return utimes(p, times);
}

int phdr_callback(struct dl_phdr_info* info, size_t size, void* data);
pthread_mutex_t g_patch_mutex = PTHREAD_MUTEX_INITIALIZER;

void repatch_loaded_libs() {
    pthread_mutex_lock(&g_patch_mutex);
    int dummy = 0;
    dl_iterate_phdr(phdr_callback, &dummy);
    pthread_mutex_unlock(&g_patch_mutex);
}

void* my_dlopen(const char* filename, int flags) {
    void* h = dlopen(filename, flags);
    if (h) repatch_loaded_libs();
    return h;
}

void* my_android_dlopen_ext(const char* filename, int flags, const android_dlextinfo* extinfo) {
    void* h = android_dlopen_ext(filename, flags, extinfo);
    if (h) repatch_loaded_libs();
    return h;
}

struct HookEntry {
    const char* name;
    void* replacement;
};

const HookEntry g_hooks[] = {
    {"open", reinterpret_cast<void*>(my_open)},
    {"open64", reinterpret_cast<void*>(my_open64)},
    {"__open_2", reinterpret_cast<void*>(my_open_2)},
    {"openat", reinterpret_cast<void*>(my_openat)},
    {"openat64", reinterpret_cast<void*>(my_openat64)},
    {"__openat", reinterpret_cast<void*>(my_openat)},
    {"__openat_2", reinterpret_cast<void*>(my_openat_2)},
    {"access", reinterpret_cast<void*>(my_access)},
    {"faccessat", reinterpret_cast<void*>(my_faccessat)},
    {"stat", reinterpret_cast<void*>(my_stat)},
    {"stat64", reinterpret_cast<void*>(my_stat)},
    {"lstat", reinterpret_cast<void*>(my_lstat)},
    {"lstat64", reinterpret_cast<void*>(my_lstat)},
    {"fstatat", reinterpret_cast<void*>(my_fstatat)},
    {"fstatat64", reinterpret_cast<void*>(my_fstatat)},
    {"readlink", reinterpret_cast<void*>(my_readlink)},
    {"readlinkat", reinterpret_cast<void*>(my_readlinkat)},
    {"mkdir", reinterpret_cast<void*>(my_mkdir)},
    {"mkdirat", reinterpret_cast<void*>(my_mkdirat)},
    {"rmdir", reinterpret_cast<void*>(my_rmdir)},
    {"unlink", reinterpret_cast<void*>(my_unlink)},
    {"unlinkat", reinterpret_cast<void*>(my_unlinkat)},
    {"utimensat", reinterpret_cast<void*>(my_utimensat)},
    {"utimes", reinterpret_cast<void*>(my_utimes)},
    {"remove", reinterpret_cast<void*>(my_remove)},
    {"rename", reinterpret_cast<void*>(my_rename)},
    {"renameat", reinterpret_cast<void*>(my_renameat)},
    {"chmod", reinterpret_cast<void*>(my_chmod)},
    {"chown", reinterpret_cast<void*>(my_chown)},
    {"lchown", reinterpret_cast<void*>(my_lchown)},
    {"truncate", reinterpret_cast<void*>(my_truncate)},
    {"truncate64", reinterpret_cast<void*>(my_truncate64)},
    {"statfs", reinterpret_cast<void*>(my_statfs)},
    {"statfs64", reinterpret_cast<void*>(my_statfs64)},
    {"statvfs", reinterpret_cast<void*>(my_statvfs)},
    {"statvfs64", reinterpret_cast<void*>(my_statvfs)},
    {"realpath", reinterpret_cast<void*>(my_realpath)},
    {"fopen", reinterpret_cast<void*>(my_fopen)},
    {"opendir", reinterpret_cast<void*>(my_opendir)},
    {"dlopen", reinterpret_cast<void*>(my_dlopen)},
    {"android_dlopen_ext", reinterpret_cast<void*>(my_android_dlopen_ext)},
};

void* find_hook(const char* sym) {
    if (!sym) return nullptr;
    const char c0 = sym[0];
    switch (c0) {
        case '_':
        case 'a':
        case 'c':
        case 'f':
        case 'l':
        case 'm':
        case 'o':
        case 'r':
        case 's':
        case 't':
        case 'u':
            break;
        default:
            return nullptr;
    }
    for (const auto& h : g_hooks) {
        if (h.name[0] == c0 && strcmp(sym, h.name) == 0) return h.replacement;
    }
    return nullptr;
}

bool patch_got_slot(void** slot, void* replacement, uintptr_t& last_writable_page) {
    static long page_size = sysconf(_SC_PAGESIZE);
    uintptr_t addr = reinterpret_cast<uintptr_t>(slot);
    uintptr_t page_start = addr & ~(static_cast<uintptr_t>(page_size) - 1);
    if (page_start != last_writable_page) {
        if (mprotect(reinterpret_cast<void*>(page_start), page_size, PROT_READ | PROT_WRITE) != 0) {
            return false;
        }
        last_writable_page = page_start;
    }
    __atomic_store_n(slot, replacement, __ATOMIC_RELEASE);
    return true;
}

struct SeenModule {
    uintptr_t base;
    const ElfW(Phdr)* phdr;
    ElfW(Half) phnum;
};
constexpr int kMaxSeenBases = 1024;
SeenModule g_seen_bases[kMaxSeenBases];
int g_seen_count = 0;

int phdr_callback(struct dl_phdr_info* info, size_t /*size*/, void* data) {
    int* patched_count = static_cast<int*>(data);
    if (!info->dlpi_name || info->dlpi_name[0] == '\0') return 0;

    const uintptr_t base = static_cast<uintptr_t>(info->dlpi_addr);
    for (int i = 0; i < g_seen_count; ++i) {
        if (g_seen_bases[i].base == base &&
            g_seen_bases[i].phdr == info->dlpi_phdr &&
            g_seen_bases[i].phnum == info->dlpi_phnum) {
            return 0;
        }
    }
    if (g_seen_count < kMaxSeenBases) {
        g_seen_bases[g_seen_count++] = {base, info->dlpi_phdr, info->dlpi_phnum};
    }

    // Never patch ourselves, libc, or waxmoon's own libs
    if (strstr(info->dlpi_name, "libvdroid_io.so") ||
        strstr(info->dlpi_name, "/bionic/libc.so") ||
        strstr(info->dlpi_name, "libwaxmoon.so") ||
        strstr(info->dlpi_name, "libcore.so")) {
        return 0;
    }

    const ElfW(Dyn)* dyn = nullptr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; ++i) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = reinterpret_cast<const ElfW(Dyn)*>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const ElfW(Sym)* symtab = nullptr;
    const char* strtab = nullptr;
    const ElfW(Rela)* jmprel = nullptr;
    size_t jmprel_sz = 0;
    const ElfW(Rela)* rela = nullptr;
    size_t rela_sz = 0;
    const uint8_t* android_rela = nullptr;
    size_t android_rela_sz = 0;
    const uint8_t* android_rel = nullptr;
    size_t android_rel_sz = 0;
    bool plt_is_rela = false;

    constexpr ElfW(Sxword) kDtAndroidRel = 0x6000000f;
    constexpr ElfW(Sxword) kDtAndroidRelSz = 0x60000010;
    constexpr ElfW(Sxword) kDtAndroidRela = 0x60000011;
    constexpr ElfW(Sxword) kDtAndroidRelaSz = 0x60000012;

    for (; dyn->d_tag != DT_NULL; ++dyn) {
        switch (dyn->d_tag) {
            case DT_SYMTAB:
                symtab = reinterpret_cast<const ElfW(Sym)*>(info->dlpi_addr + dyn->d_un.d_ptr);
                break;
            case DT_STRTAB:
                strtab = reinterpret_cast<const char*>(info->dlpi_addr + dyn->d_un.d_ptr);
                break;
            case DT_JMPREL:
                jmprel = reinterpret_cast<const ElfW(Rela)*>(info->dlpi_addr + dyn->d_un.d_ptr);
                break;
            case DT_PLTRELSZ:
                jmprel_sz = dyn->d_un.d_val;
                break;
            case DT_PLTREL:
                plt_is_rela = (dyn->d_un.d_val == DT_RELA);
                break;
            case DT_RELA:
                rela = reinterpret_cast<const ElfW(Rela)*>(info->dlpi_addr + dyn->d_un.d_ptr);
                break;
            case DT_RELASZ:
                rela_sz = dyn->d_un.d_val;
                break;
            case kDtAndroidRel:
                android_rel = reinterpret_cast<const uint8_t*>(info->dlpi_addr + dyn->d_un.d_ptr);
                break;
            case kDtAndroidRelSz:
                android_rel_sz = dyn->d_un.d_val;
                break;
            case kDtAndroidRela:
                android_rela = reinterpret_cast<const uint8_t*>(info->dlpi_addr + dyn->d_un.d_ptr);
                break;
            case kDtAndroidRelaSz:
                android_rela_sz = dyn->d_un.d_val;
                break;
        }
    }

    if (!symtab || !strtab) return 0;

#if !defined(__aarch64__)
#error "vdroid_io.cpp requires arm64-v8a (AArch64)"
#endif

    uintptr_t last_writable_page = 0;
    auto try_patch = [&](uint64_t r_offset, uint64_t r_info) {
        uint32_t sym_idx = ELF64_R_SYM(r_info);
        uint32_t r_type = ELF64_R_TYPE(r_info);
        if (r_type != R_AARCH64_JUMP_SLOT && r_type != R_AARCH64_GLOB_DAT && r_type != R_AARCH64_ABS64) {
            return;
        }
        if (sym_idx == 0) return;
        const char* sym_name = strtab + symtab[sym_idx].st_name;
        void* repl = find_hook(sym_name);
        if (repl) {
            void** got_slot = reinterpret_cast<void**>(info->dlpi_addr + r_offset);
            if (*got_slot != repl && patch_got_slot(got_slot, repl, last_writable_page)) {
                (*patched_count)++;
            }
        }
    };

    auto scan_rela = [&](const ElfW(Rela)* tbl, size_t sz) {
        if (!tbl || sz == 0) return;
        size_t count = sz / sizeof(ElfW(Rela));
        for (size_t i = 0; i < count; ++i) {
            try_patch(tbl[i].r_offset, tbl[i].r_info);
        }
    };

    auto scan_aps2 = [&](const uint8_t* data, size_t sz) {
        if (!data || sz < 4) return;
        if (data[0] != 'A' || data[1] != 'P' || data[2] != 'S' || data[3] != '2') return;
        const uint8_t* p = data + 4;
        const uint8_t* end = data + sz;
        auto read_sleb128 = [&]() -> int64_t {
            uint64_t result = 0;
            int shift = 0;
            uint8_t byte = 0;
            while (p < end) {
                byte = *p++;
                if (shift < 64) {
                    result |= static_cast<uint64_t>(byte & 0x7f) << shift;
                }
                shift += 7;
                if ((byte & 0x80) == 0) break;
            }
            if (shift < 64 && (byte & 0x40) != 0) {
                result |= (~0ULL) << shift;
            }
            return static_cast<int64_t>(result);
        };
        int64_t remaining = read_sleb128();
        uint64_t offset = static_cast<uint64_t>(read_sleb128());
        while (remaining > 0 && p < end) {
            int64_t group_size = read_sleb128();
            int64_t group_flags = read_sleb128();
            if (group_size <= 0) break;
            int64_t group_offset_delta = 0;
            uint64_t group_info = 0;
            if (group_flags & 2) group_offset_delta = read_sleb128();
            if (group_flags & 1) group_info = static_cast<uint64_t>(read_sleb128());
            if ((group_flags & 8) && (group_flags & 4)) (void)read_sleb128();
            for (int64_t i = 0; i < group_size && remaining > 0; ++i, --remaining) {
                offset += (group_flags & 2) ? static_cast<uint64_t>(group_offset_delta)
                                            : static_cast<uint64_t>(read_sleb128());
                uint64_t r_info = (group_flags & 1) ? group_info
                                                    : static_cast<uint64_t>(read_sleb128());
                if ((group_flags & 8) && !(group_flags & 4)) (void)read_sleb128();
                try_patch(offset, r_info);
            }
        }
    };

    if (plt_is_rela) {
        scan_rela(jmprel, jmprel_sz);
    }
    scan_rela(rela, rela_sz);
    scan_aps2(android_rel, android_rel_sz);
    scan_aps2(android_rela, android_rela_sz);
    return 0;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_ark_vdroid_waxmoon_engine_DexWaxmoonEngine_nativeInit(
    JNIEnv* env,
    jclass /*clazz*/,
    jclass j_class,
    jstring host_pkg
) {
    if (!j_class || !host_pkg) return -1;
    pthread_mutex_lock(&g_patch_mutex);
    if (g_initialized.load(std::memory_order_acquire)) {
        pthread_mutex_unlock(&g_patch_mutex);
        return 0;
    }
    env->GetJavaVM(&g_vm);
    g_jclass = static_cast<jclass>(env->NewGlobalRef(j_class));
    g_gnp_mid = g_jclass
        ? env->GetStaticMethodID(g_jclass, "gnp", "(Ljava/lang/String;I)Ljava/lang/String;")
        : nullptr;
    if (!g_gnp_mid) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        if (g_jclass) {
            env->DeleteGlobalRef(g_jclass);
            g_jclass = nullptr;
        }
        pthread_mutex_unlock(&g_patch_mutex);
        LOGW("Failed to find o.e.j.gnp");
        return -1;
    }

    const char* pkg = env->GetStringUTFChars(host_pkg, nullptr);
    if (pkg) {
        snprintf(g_host_pkg, sizeof(g_host_pkg), "%s", pkg);
        int n1 = snprintf(g_host_data_prefix1, sizeof(g_host_data_prefix1), "/data/user/0/%s/", pkg);
        g_host_data_prefix1_len = (n1 > 0 && static_cast<size_t>(n1) < sizeof(g_host_data_prefix1))
            ? static_cast<size_t>(n1)
            : strlen(g_host_data_prefix1);
        int n2 = snprintf(g_host_data_prefix2, sizeof(g_host_data_prefix2), "/data/data/%s/", pkg);
        g_host_data_prefix2_len = (n2 > 0 && static_cast<size_t>(n2) < sizeof(g_host_data_prefix2))
            ? static_cast<size_t>(n2)
            : strlen(g_host_data_prefix2);
        snprintf(g_host_profiles_prefix, sizeof(g_host_profiles_prefix), "/data/user/0/%s/cache/profiles/", pkg);
        env->ReleaseStringUTFChars(host_pkg, pkg);
    }

    int patched = 0;
    dl_iterate_phdr(phdr_callback, &patched);
    g_initialized.store(true, std::memory_order_release);
    pthread_mutex_unlock(&g_patch_mutex);
    LOGI("Installed GOT I/O hooks: %d slots patched", patched);
    return patched;
}
