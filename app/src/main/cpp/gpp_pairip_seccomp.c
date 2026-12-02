/*
 * LAB ONLY: seccomp user-notification supervisor for PairIP.
 *
 * Three modes (selected by the JNI entry point):
 *
 *   LEGACY   - readlinkat("/proc/self/map_files/<range>") rewrite for
 *              libpairipcore -> stock Play split path, plus the stock
 *              /proc/self/status snapshot for read(fd 68).
 *   LOG      - trap openat/openat2/open/readlinkat, log every path under
 *              /proc with its result. Discovery mode for the PairIP VM.
 *   SANITIZE - return a memfd holding /proc/self/maps or /proc/self/smaps
 *              with injected mappings removed. map_files readlinks whose
 *              range is absent from the sanitized view fail with -ENOENT.
 *              getdents64 on /proc/self/map_files only lists sanitized
 *              ranges; getdents64 on /proc/<pid>/task hides this library's
 *              helper threads and /proc/<pid>/status Threads is patched to
 *              the visible count.
 *
 * The supervisor thread is created BEFORE the filter is installed, so its
 * own syscalls never hit the filter. It must never call a syscall that can
 * block on a lock held by a target thread (no malloc, no stdio).
 *
 * The supervisor shares the process fd table with the target. That makes
 * SECCOMP_IOCTL_NOTIF_ADDFD optional: when ADDFD is unavailable, the
 * supervisor performs the open itself and returns that fd, then serves the
 * sanitized bytes from a read hook on that fd.
 *
 * Every failure path falls back to SECCOMP_USER_NOTIF_FLAG_CONTINUE (or the
 * real syscall result), never to a deadlock.
 */
#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/syscall.h>
#include <sys/ucontext.h>
#include <sys/uio.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/memfd.h>
#include <linux/openat2.h>
#include <linux/seccomp.h>

#ifndef O_PATH
#define O_PATH 010000000
#endif

#ifndef __NR_seccomp
#define __NR_seccomp 277
#endif
#ifndef __NR_readlinkat
#define __NR_readlinkat 78
#endif
#ifndef __NR_read
#define __NR_read 63
#endif
#ifndef __NR_close
#define __NR_close 57
#endif
#ifndef __NR_openat
#define __NR_openat 56
#endif
#ifndef __NR_openat2
#define __NR_openat2 437
#endif
#ifndef __NR_memfd_create
#define __NR_memfd_create 279
#endif
#ifndef __NR_getpid
#define __NR_getpid 172
#endif
#ifndef __NR_getppid
#define __NR_getppid 173
#endif
#ifndef __NR_tgkill
#define __NR_tgkill 131
#endif
#ifndef __NR_process_vm_readv
#define __NR_process_vm_readv 270
#endif
#ifndef __NR_process_vm_writev
#define __NR_process_vm_writev 271
#endif
#ifndef __NR_getdents64
#define __NR_getdents64 61
#endif
#ifndef __NR_gettid
#define __NR_gettid 178
#endif
#ifndef __NR_pread64
#define __NR_pread64 67
#endif
#ifndef __NR_mmap
#define __NR_mmap 222
#endif
#ifndef __NR_fstat
#define __NR_fstat 80
#endif
#ifndef __NR_lseek
#define __NR_lseek 62
#endif
#ifndef __NR_futex
#define __NR_futex 98
#endif
#ifndef __NR_prctl
#define __NR_prctl 167
#endif
#ifndef __NR_exit_group
#define __NR_exit_group 94
#endif
#ifndef PR_SET_SECCOMP
#define PR_SET_SECCOMP 22
#endif
#ifndef PR_GET_SECCOMP
#define PR_GET_SECCOMP 21
#endif
#ifndef PR_GET_NO_NEW_PRIVS
#define PR_GET_NO_NEW_PRIVS 39
#endif

#ifndef SYS_SECCOMP
#define SYS_SECCOMP 1
#endif

#define GPP_FUTEX_WAIT 0
#define GPP_FUTEX_WAKE 1

/*
 * The trap filter only traps read/pread64/lseek/close for fd numbers at or
 * above this value. The sanitizer re-homes the real proc fd it returns into
 * this range, so ordinary app fds (sockets, files, pipes) never trap.
 * Android apps have RLIMIT_NOFILE 32768, so 900 is comfortably free.
 */
#define GPP_TRAP_FD_MIN 900

#define GPP_PATH_MAX 512
/* smaps is ~10x maps; 4 MiB covers a large app without failing open. */
#define GPP_MAPS_BUF_MAX (4u * 1024u * 1024u)
#define GPP_MAX_MAPS_FDS 8
/* One getdents64 chunk; the VM uses 32 KiB, the cap bounds the copy. */
#define GPP_DIR_BUF_MAX (64u * 1024u)

enum gpp_mode {
    GPP_MODE_LEGACY = 0,
    GPP_MODE_LOG = 1,
    GPP_MODE_SANITIZE = 2,
};

static char g_stock_path[GPP_PATH_MAX];

#include "gpp_stock_status.h"

/* ---- shared state (written by the installer, read by the supervisor) ---- */

static int g_mode = GPP_MODE_LEGACY;
static int g_addfd_ok = 0;
static int g_filter_has_read = 0;
static int g_installed = 0;
static int g_rewrite_map_files = 1;
static char g_module_path[GPP_PATH_MAX];

/*
 * 2026-11-28 scope: the product supports kernel >= 5 only (seccomp
 * user-notification). The pre-5.0 SIGSYS trap backend is archived lab code,
 * off by default; build with -DGPP_ENABLE_PRE_5_TRAP=1 only for the legacy
 * lab record. On kernel < 5 the sanitizer reports `backend=unsupported` and
 * does not install.
 */
#ifndef GPP_ENABLE_PRE_5_TRAP
#define GPP_ENABLE_PRE_5_TRAP 0
#endif

/*
 * LAB iteration knobs (2026-11-27 mapsan E2E): rule bitmask + view dump,
 * read from system properties `gpp.mapsan.rules` / `gpp.mapsan.dump` at
 * install time. Default is the full 2026-11-26 rule set. The 3080 control
 * proved the VM tolerates the real Vector footprint, so individual rules
 * must be testable without rebuilding the APK.
 */
#define GPP_RULE_DEX (1u << 0)
#define GPP_RULE_MEMFD (1u << 1)
#define GPP_RULE_ELFIMAGE (1u << 2)
#define GPP_RULE_MERGE (1u << 3)
#define GPP_RULE_NEEDLES (1u << 4)
#define GPP_RULE_MAPFILES (1u << 5)
#define GPP_RULE_TASK (1u << 6)
#define GPP_RULE_STATUS (1u << 7)
/* Serve maps/status through a real proc fd + read hook instead of an ADDFD
 * memfd. The VM can fstat/readlink the memfd and see tmpfs. */
#define GPP_RULE_REALFD (1u << 8)
/* Trap getdents64 at all (the emulation itself is observable/timing-heavy). */
#define GPP_RULE_GETDENTS (1u << 9)
/* Clone-only: rewrite the extracted libpairipcore path in the maps text to
 * the stock split path. Off by default; the clone's VM may key on its own
 * lib path shape. */
#define GPP_RULE_LIBPATH (1u << 10)
/* Parent-side stock-fd substitution for the clone's APK/map_files opens.
 * Off by default: the VM detects the stock content and takes its SIGSYS
 * tamper path on this clone. */
#define GPP_RULE_STOCKFD (1u << 11)
/* Clone-only, opt-in (GPP_RULE_STOCKVMA): rewrite the libpairipcore maps
 * line's offset/inode to the stock in-APK values (`gpp.mapsan.stockvma` =
 * "<offset hex>:<inode dec>"). The stock app maps the lib directly from the
 * split APK (page-aligned offset, split inode); the LSPatch clone maps the
 * extracted lib at offset 0. Off by default. */
#define GPP_RULE_STOCKVMA (1u << 12)
/* Clone-only, opt-in (GPP_RULE_SELFAPK): rebuild the libpairipcore maps line
 * and its map_files readlink as the clone's OWN split APK (path + inode from
 * the real maps, page-aligned APK offset). Models an extractNativeLibs=false
 * install of the clone. Off by default. */
#define GPP_RULE_SELFAPK (1u << 13)
#define GPP_RULE_ALL (GPP_RULE_DEX | GPP_RULE_MEMFD | GPP_RULE_ELFIMAGE | \
                      GPP_RULE_MERGE | GPP_RULE_NEEDLES | GPP_RULE_MAPFILES | \
                      GPP_RULE_TASK | GPP_RULE_STATUS | GPP_RULE_REALFD | \
                      GPP_RULE_GETDENTS | GPP_RULE_LIBPATH | \
                      GPP_RULE_STOCKFD | GPP_RULE_STOCKVMA | \
                      GPP_RULE_SELFAPK)
/*
 * 2026-11-27 E2E: only REALFD + STATUS + the big-DEX and unnamed-LSPlant-
 * memfd drops are transparent to the VM. The ELFIMAGE/MERGE/NEEDLES and
 * map_files/task/getdents filters changed the stock-shaped view and made the
 * 3080 control crash; they stay available behind `gpp.mapsan.rules`.
 */
#define GPP_RULE_DEFAULT \
    (GPP_RULE_REALFD | GPP_RULE_STATUS | GPP_RULE_DEX | GPP_RULE_MEMFD)
static unsigned g_rules = GPP_RULE_DEFAULT;
static int g_dump;
static int g_dump_seq;

/* STOCKVMA target values (`gpp.mapsan.stockvma` = "<offset hex>:<inode>").
 * Read once at install; only used when GPP_RULE_STOCKVMA is enabled. */
static unsigned long long g_stock_vma_offset;
static unsigned long long g_stock_vma_inode;

/*
 * LAB 2026-11-27 (prctl branch): the PairIP fork child installs its own
 * 10-instruction seccomp filter via prctl(PR_SET_SECCOMP). That filter
 * returns custom errnos for read/openat and blocks rt_sigreturn, so our
 * SIGSYS handler can serve the open but can never return; the child then
 * dies on the vdso SIGILL trampoline. Skip only that prctl option and let
 * every other prctl (PR_SET_VMA, PR_SET_NAME, PR_SET_NO_NEW_PRIVS, ...)
 * run natively. `gpp.mapsan.prctlseccomp=0` restores the old behavior.
 */
static int g_prctl_skip_seccomp = 1;

/* Supervisor liveness/state, read by the watchdog thread.
 * 0 = waiting in NOTIF_RECV, 1 = handling, 2 = sending, 3 = exited. */
static volatile unsigned g_sup_count;
static volatile int g_sup_state;
static volatile int g_sup_nr;

/* Sanitized maps snapshot used by the read-hook fallback. */
static char g_maps_buf[GPP_MAPS_BUF_MAX];
static size_t g_maps_len = 0;

struct gpp_maps_fd {
    int fd;
    off_t off;
    const char *buf;
    size_t len;
};
static struct gpp_maps_fd g_maps_fds[GPP_MAX_MAPS_FDS];
static char g_status_buf[2048];

/* Linux dirent64 layout: the kernel's record, not bionic's struct dirent. */
struct gpp_dirent64 {
    uint64_t d_ino;
    int64_t d_off;
    unsigned short d_reclen;
    unsigned char d_type;
    char d_name[1];
};

/* Directory listing scratch for the getdents64 hook (8-byte aligned records). */
static char g_dir_buf[GPP_DIR_BUF_MAX] __attribute__((aligned(8)));

/* Helper threads created by this library. Written by each thread at start,
 * before the filter is installed, and read by the supervisor. */
static volatile pid_t g_sup_tid;
static volatile pid_t g_wd_tid;

/* ---- SIGSYS trap backend state (pre-5.0 kernels) ----------------------- */

/*
 * Linux < 5.0 has no SECCOMP_FILTER_FLAG_NEW_LISTENER, but SECCOMP_RET_TRAP
 * exists since 3.5. The trapped thread receives SIGSYS; the handler cannot
 * perform the trapped syscall itself (it would re-enter the filter), so it
 * copies the registers into this slot and waits on a futex while the
 * unfiltered helper thread performs the real syscall or the sanitizer.
 */
static volatile int g_trap_mode;
static volatile pid_t g_trap_tid;
static volatile int g_trap_ready;
static volatile int g_trap_dead;
static volatile unsigned g_trap_count;
static volatile int g_trap_exited __attribute__((unused));

enum {
    GPP_TRAP_IDLE = 0,
    GPP_TRAP_REQ = 1,
    GPP_TRAP_DONE = 2,
};

static volatile int g_trap_state;
static volatile int g_trap_lock; /* 0 = free, 1 = held */
struct gpp_trap_req {
    int nr;
    unsigned long long args[6];
    long ret;
};
static struct gpp_trap_req g_trap_req __attribute__((unused));
/* -1 = unknown, 0 = PC already after svc, 1 = PC points at svc. */
static volatile int g_trap_pc_advance = -1;

/*
 * Forked-child support. The PairIP VM forks a child that opens
 * /proc/self/maps and exits; the child inherits the per-thread filter but
 * not the helper thread. The parent pre-opens a real maps fd, a real status
 * fd and the stock APK fds before the filter; the child's handler builds the
 * sanitized view and serves the stock files itself (no helper needed).
 */
static pid_t g_install_pid;
static int g_pre_maps_fd = -1;
static int g_pre_status_fd = -1;
static int g_pre_stock_split_fd = -1;
static int g_pre_stock_base_fd = -1;
static int g_pre_stock_xxhdpi_fd = -1;
static int g_pre_stock_lib_fd = -1;
/* The clone's real libpairipcore.so, pre-opened by the helper from the first
 * sanitized maps view (the child inherits the fd). Its bytes are the stock
 * lib bytes; the stock app maps the same lib from its split APK. */
static int g_pre_host_lib_fd = -1;
static char g_host_lib_path[GPP_PATH_MAX];
static char g_stock_dir[GPP_PATH_MAX];
static char g_stock_base_path[GPP_PATH_MAX];
static char g_stock_xxhdpi_path[GPP_PATH_MAX];
static char g_stock_lib_path[GPP_PATH_MAX];
static int g_child_maps_fd = -1;
static int g_child_status_fd = -1;
/*
 * LAB 2026-11-27 (prctl branch): the fork child that installs its own
 * seccomp filter. Stock behavior: its filter returns custom errnos for
 * openat/read/close/rt_sigreturn and the child then exits 0. Our
 * SECCOMP_RET_TRAP outranks that SECCOMP_RET_ERRNO, so the syscalls trap
 * here instead; the child's own rt_sigreturn then restores a deliberately
 * invalid frame (kernel SIGSEGV/SI_KERNEL). Record the child and take its
 * stock clean path (exit 0) on the first trapped syscall after the install.
 */
static volatile pid_t g_child_seccomp_pid;

#define GPP_CHILD_FD_PATHS 8
struct gpp_child_fd_path {
    int fd;
    char path[GPP_PATH_MAX];
};
static struct gpp_child_fd_path g_child_fd_paths[GPP_CHILD_FD_PATHS];

/* Raw futex: the SIGSYS handler must stay async-signal-safe. */
static long gpp_futex(volatile int *addr, int op, int val) {
    return syscall(__NR_futex, (int *)(void *)addr, op, val, NULL, NULL, 0);
}

/* Scratch buffer for transient sanitized snapshots (ADDFD / map_files). */
static char g_scratch_buf[GPP_MAPS_BUF_MAX];

/* Range set of the last sanitized maps/smaps view kept in g_scratch_buf.
 * map_files readlinks and getdents64 listings must agree with the maps the
 * VM just read, so both reuse the same snapshot. */
static size_t g_view_len;
static uint64_t g_view_ms;

/* Raw source read; sanitize_* emits into the caller's buffer. */
static char g_raw_buf[GPP_MAPS_BUF_MAX];

/* SELFAPK (lab): the clone's own split APK path/inode, learned from the raw
 * maps while sanitizing. Used to rebuild the libpairipcore line as if the
 * clone had been installed with extractNativeLibs=false. */
static char g_self_split_path[GPP_PATH_MAX];
static unsigned long long g_self_split_inode;

/* ---- logging ----------------------------------------------------------- */

static char g_last_msg[400];
static uint64_t g_last_msg_ms;
static unsigned g_suppressed;

static uint64_t gpp_mono_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (uint64_t)ts.tv_sec * 1000u + (uint64_t)(ts.tv_nsec / 1000000);
}

/* Android log with a simple identical-line rate limit. */
static void gpp_log(const char *fmt, ...) {
    char msg[400];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);

    uint64_t now = gpp_mono_ms();
    if (g_last_msg[0] != '\0' && strcmp(msg, g_last_msg) == 0 &&
        now - g_last_msg_ms < 1000u) {
        g_suppressed++;
        return;
    }
    if (g_suppressed > 0) {
        __android_log_print(ANDROID_LOG_INFO, "GppSeccomp", "%s (x%u)",
                            msg, g_suppressed + 1);
        g_suppressed = 0;
    } else {
        __android_log_print(ANDROID_LOG_INFO, "GppSeccomp", "%s", msg);
    }
    snprintf(g_last_msg, sizeof(g_last_msg), "%s", msg);
    g_last_msg_ms = now;
}

/*
 * A seccomp notification carries the *tid* of the calling thread. Threads of
 * this process share our address space (safe to inspect/dereference); a
 * forked child inherits the filter but not the address space, so its
 * pointers must never be dereferenced here. tgkill(pid, tid, 0) is the
 * cheapest same-process test.
 */
static int is_self_tid(int tid) {
    if (tid <= 0) return 0;
    if (tid == (int)getpid()) return 1;
    return syscall(__NR_tgkill, (pid_t)getpid(), (pid_t)tid, 0) == 0;
}

/*
 * Heartbeat: in the field this distinguishes "supervisor alive, target
 * blocked" (state 0/1/2 with a frozen count) from "supervisor exited"
 * (state 3). It is created before the filter, so it is never trapped.
 */
static void *sup_watchdog(void *arg) {
    (void)arg;
    g_wd_tid = (pid_t)syscall(__NR_gettid);
    for (;;) {
        sleep(5);
        /* Trap backend: if the unfiltered helper thread is gone, trapped
         * threads must not wait forever. Wake them so they return -ENOSYS
         * (the best fail-open available without a second helper). */
        if (g_trap_mode && g_trap_tid > 0 && !g_trap_dead) {
            if (syscall(__NR_tgkill, (pid_t)getpid(), (pid_t)g_trap_tid, 0) !=
                    0 &&
                errno == ESRCH) {
                g_trap_dead = 1;
                gpp_futex(&g_trap_state, GPP_FUTEX_WAKE, 0x7fffffff);
                gpp_futex(&g_trap_lock, GPP_FUTEX_WAKE, 0x7fffffff);
                __android_log_print(
                    ANDROID_LOG_INFO, "GppSeccomp",
                    "trap helper died; trapped syscalls fail with ENOSYS");
            }
        }
        __android_log_print(ANDROID_LOG_INFO, "GppSeccomp",
                            "heartbeat count=%u state=%d nr=%d "
                            "sup_tid=%d wd_tid=%d trap=%d trap_tid=%d "
                            "trap_count=%u",
                            (unsigned)g_sup_count, (int)g_sup_state,
                            (int)g_sup_nr, (int)g_sup_tid, (int)g_wd_tid,
                            (int)g_trap_mode, (int)g_trap_tid,
                            (unsigned)g_trap_count);
    }
    return NULL;
}

/* Legacy file log used by the status hook (kept for the clone lab path). */
static void seccomp_log(const char *msg) {
    int fd = open("/data/user/0/com.grindrapp.android.plus/cache/gpp-seccomp.log",
                  O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (fd >= 0) {
        write(fd, msg, strlen(msg));
        close(fd);
    }
}

/* ---- status snapshot helpers (legacy mode) ----------------------------- */

static void patch_one(char *buf, size_t len, const char *prefix,
                      const char *value) {
    size_t pl = strlen(prefix);
    for (size_t i = 0; i + pl <= len; i++) {
        if (memcmp(buf + i, prefix, pl) == 0) {
            size_t vl = strlen(value);
            if (i + pl + vl <= len) memcpy(buf + i + pl, value, vl);
            return;
        }
    }
}

static void __attribute__((unused)) patch_status(char *buf, size_t len) {
    patch_one(buf, len, "Name:\t", "indrapp.android");
    patch_one(buf, len, "TracerPid:\t", "0");
    patch_one(buf, len, "Seccomp:\t", "0");
    patch_one(buf, len, "NoNewPrivs:\t", "0");
}

static void patch_pid(char *buf, const char *prefix, int pid) {
    char *p = strstr(buf, prefix);
    if (p == NULL) return;
    p += strlen(prefix);
    char *nl = strchr(p, '\n');
    if (nl == NULL) return;
    char tmp[32];
    int len = snprintf(tmp, sizeof(tmp), "%d", pid);
    size_t old = (size_t)(nl - p);
    if (len > 0 && (size_t)len <= old) {
        memcpy(p, tmp, (size_t)len);
        memset(p + len, ' ', old - (size_t)len);
    }
}

/* ---- target memory helpers --------------------------------------------- */

/* Strip the arm64 top-byte tag before handing a pointer to the kernel. */
static uintptr_t untag(uintptr_t p) {
    return p & 0x00FFFFFFFFFFFFFFULL;
}

/*
 * Copy a NUL-terminated string from the (same-process) target thread.
 * process_vm_readv validates the pointer instead of faulting the supervisor.
 * A missing NUL inside the readable window is treated as an error and the
 * caller fails open.
 */
static int read_target_str(uintptr_t addr, char *out, size_t outsz) {
    addr = untag(addr);
    if (addr == 0 || outsz < 2) return -1;
    struct iovec local;
    struct iovec remote;
    local.iov_base = out;
    local.iov_len = outsz - 1;
    remote.iov_base = (void *)addr;
    remote.iov_len = outsz - 1;
    long n = syscall(__NR_process_vm_readv, syscall(__NR_getpid), &local, 1,
                     &remote, 1, 0);
    if (n <= 0) return -1;
    if (memchr(out, '\0', (size_t)n) == NULL) return -1;
    return 0;
}

static int read_open_how(uintptr_t addr, struct open_how *how) {
    struct iovec local;
    struct iovec remote;
    local.iov_base = how;
    local.iov_len = sizeof(*how);
    remote.iov_base = (void *)untag(addr);
    remote.iov_len = sizeof(*how);
    long n = syscall(__NR_process_vm_readv, syscall(__NR_getpid), &local, 1,
                     &remote, 1, 0);
    return n == (long)sizeof(*how) ? 0 : -1;
}

/* ---- path classification ----------------------------------------------- */

/* Advance past "self" or the current pid. */
static int parse_self_prefix(const char **pp) {
    const char *p = *pp;
    if (strncmp(p, "self", 4) == 0) {
        *pp = p + 4;
        return 1;
    }
    char *end = NULL;
    long pid = strtol(p, &end, 10);
    if (end == p || pid != (long)syscall(__NR_getpid)) return 0;
    *pp = end;
    return 1;
}

/* /proc/self/maps, /proc/<ownpid>/maps, and the /task/<tid>/ variants. */
static int is_maps_path(const char *path) {
    if (strncmp(path, "/proc/", 6) != 0) return 0;
    const char *p = path + 6;
    if (!parse_self_prefix(&p)) return 0;
    if (strncmp(p, "/task/", 6) == 0) {
        char *end = NULL;
        long tid = strtol(p + 6, &end, 10);
        if (end == p + 6 || tid <= 0) return 0;
        p = end;
    }
    return strcmp(p, "/maps") == 0 || strcmp(p, "/smaps") == 0;
}

/* /proc/self/status and /proc/<ownpid>/status. */
static int is_status_path(const char *path) {
    if (strncmp(path, "/proc/", 6) != 0) return 0;
    const char *p = path + 6;
    if (!parse_self_prefix(&p)) return 0;
    return strcmp(p, "/status") == 0;
}

static int is_map_files_path(const char *path) {
    if (strncmp(path, "/proc/", 6) != 0) return 0;
    const char *p = path + 6;
    if (!parse_self_prefix(&p)) return 0;
    return strncmp(p, "/map_files/", 11) == 0;
}

/* Parse "start-end" with a hex range; suffix is '\0' or '/' in a path. */
static int parse_range_hex(const char *p, unsigned long long *start,
                           unsigned long long *end, int allow_suffix) {
    char *e1 = NULL;
    unsigned long long a = strtoull(p, &e1, 16);
    if (e1 == p || *e1 != '-') return 0;
    char *e2 = NULL;
    unsigned long long b = strtoull(e1 + 1, &e2, 16);
    if (e2 == e1 + 1) return 0;
    if (allow_suffix) {
        if (*e2 != '\0' && *e2 != '/') return 0;
    } else if (*e2 != '\0') {
        return 0;
    }
    *start = a;
    *end = b;
    return 1;
}

static int map_files_range(const char *path, unsigned long long *start,
                           unsigned long long *end) {
    const char *p = strstr(path, "/map_files/");
    if (p == NULL) return 0;
    return parse_range_hex(p + 11, start, end, 1);
}

/* /proc/self/map_files and /proc/<ownpid>/map_files (directory form). */
static int is_dir_suffix(const char *path, const char *suffix) {
    if (strncmp(path, "/proc/", 6) != 0) return 0;
    const char *p = path + 6;
    if (!parse_self_prefix(&p)) return 0;
    size_t plen = strlen(p);
    size_t slen = strlen(suffix);
    if (plen > 0 && p[plen - 1] == '/') plen--;
    return plen == slen && memcmp(p, suffix, slen) == 0;
}

/* Threads created by this library must not appear in /proc/<pid>/task. */
static int is_hidden_tid(pid_t tid) {
    return tid > 0 && (tid == g_sup_tid || tid == g_wd_tid);
}

enum {
    GPP_DIR_NONE = 0,
    GPP_DIR_MAP_FILES = 1,
    GPP_DIR_TASK = 2,
    GPP_DIR_PROC = 3,
};

/*
 * Resolve a getdents64 fd to its directory path through /proc/self/fd. The
 * supervisor shares the fd table, so this also works for fds opened before
 * the filter was installed.
 */
static int classify_dir_fd(int fd, char *out, size_t outsz) {
    char link[64];
    int n = snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    if (n <= 0 || (size_t)n >= sizeof(link)) return GPP_DIR_NONE;
    ssize_t r = readlink(link, out, outsz - 1);
    if (r <= 0) return GPP_DIR_NONE;
    out[r] = '\0';
    if (strncmp(out, "/proc/", 6) != 0) return GPP_DIR_NONE;
    if (is_dir_suffix(out, "/map_files")) return GPP_DIR_MAP_FILES;
    if (is_dir_suffix(out, "/task")) return GPP_DIR_TASK;
    return GPP_DIR_PROC;
}

/* LOG-only APK trace: true when the fd resolves to an .apk path. */
static int fd_is_apk(int fd, char *out, size_t outsz) {
    char link[64];
    int n = snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    if (n <= 0 || (size_t)n >= sizeof(link)) return 0;
    ssize_t r = readlink(link, out, outsz - 1);
    if (r <= 0) return 0;
    out[r] = '\0';
    return strstr(out, ".apk") != NULL;
}

/* FNV-1a 64 over the bytes the VM receives (content correlation on the host). */
static uint64_t fnv1a64(const void *data, size_t len) {
    const unsigned char *p = (const unsigned char *)data;
    uint64_t h = 1469598103934665603ull;
    for (size_t i = 0; i < len; i++) {
        h ^= p[i];
        h *= 1099511628211ull;
    }
    return h;
}

/* ---- maps sanitizer ---------------------------------------------------- */

/*
 * Case-insensitive substring match. The needle list is the lab filter:
 * anything that identifies the module, Vector/Zygisk/Magisk, LSPatch, the
 * seccomp helper, or the module APK path.
 */
static const char *const g_needles[] = {
    "lspatch",
    "lspd",
    "vector",
    "zygisk",
    "magisk",
    "/data/adb/",
    "dev.fatter.gpp",
    "gpp_",
    "libgpp",
    "/cache/lspatch",
};

static char lower_ascii(char c) {
    return (c >= 'A' && c <= 'Z') ? (char)(c - 'A' + 'a') : c;
}

static int contains_ci(const char *hay, size_t hlen, const char *needle) {
    size_t nlen = strlen(needle);
    if (nlen == 0 || nlen > hlen) return 0;
    for (size_t i = 0; i + nlen <= hlen; i++) {
        size_t j = 0;
        while (j < nlen && lower_ascii(hay[i + j]) == lower_ascii(needle[j])) {
            j++;
        }
        if (j == nlen) return 1;
    }
    return 0;
}

/* ---- maps/smaps reconstruction ----------------------------------------- */

struct maps_line {
    const char *raw;
    size_t raw_len;
    unsigned long long start;
    unsigned long long end;
    unsigned long long offset;
    unsigned long long inode;
    char perms[5];
    const char *dev;
    size_t dev_len;
    const char *path;
    size_t path_len;
};

/*
 * Parse one /proc/<pid>/maps line:
 *   start-end perms offset dev inode [pathname]
 * Returns -1 for a non-header line (smaps detail lines).
 */
static int parse_maps_line(const char *raw, size_t len, size_t full_len,
                           struct maps_line *out) {
    memset(out, 0, sizeof(*out));
    out->raw = raw;
    out->raw_len = full_len;
    const char *p = raw;
    const char *limit = raw + len;
    char *ep = NULL;

    if (p >= limit) return -1;
    out->start = strtoull(p, &ep, 16);
    if (ep == p || ep >= limit || *ep != '-') return -1;
    p = ep + 1;
    out->end = strtoull(p, &ep, 16);
    if (ep == p || ep >= limit || *ep != ' ') return -1;
    p = ep + 1;

    if (p + 4 > limit) return -1;
    memcpy(out->perms, p, 4);
    out->perms[4] = '\0';
    p += 4;
    if (p >= limit || *p != ' ') return -1;
    p++;

    out->offset = strtoull(p, &ep, 16);
    if (ep == p || ep >= limit || *ep != ' ') return -1;
    p = ep + 1;

    out->dev = p;
    while (p < limit && *p != ' ') p++;
    if (p >= limit) return -1;
    out->dev_len = (size_t)(p - out->dev);
    p++;

    out->inode = strtoull(p, &ep, 10);
    if (ep == p) return -1;
    p = ep;
    while (p < limit && *p == ' ') p++;
    out->path = p;
    out->path_len = (size_t)(limit - p);
    return 0;
}

static int is_hex_char(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') ||
           (c >= 'A' && c <= 'F');
}

/* An smaps block header starts with the hex address range. */
static int is_smaps_header(const char *line, size_t len) {
    if (len == 0 || !is_hex_char(line[0])) return 0;
    size_t i = 0;
    while (i < len && line[i] != ' ') i++;
    return memchr(line, '-', i) != NULL;
}

static int maps_line_libart(const struct maps_line *l) {
    return l->path_len > 0 &&
           contains_ci(l->path, l->path_len, "libart.so");
}

/*
 * Drop rules derived from the 2026-11-26 capture:
 * - 19 anonymous [anon:dalvik-DEX data] VMAs (Alloy/Vector dex, no pathname)
 * - LSPlant trampoline pool /memfd:... (deleted)
 * - the r--s whole-file libart ElfImage map
 * - the original pathname markers as a fallback
 */
static int maps_line_drop(const struct maps_line *l) {
    if (l->path_len == 0) return 0;
    const char *p = l->path;
    size_t n = l->path_len;

    /* The app's own in-memory dex (`dalvik-DEX data`) is legitimate and small;
     * only the module's huge merged in-memory block is dropped. Dropping the
     * app's own dex made the warm-start VM crash (2026-11-26 run 2). */
    if (contains_ci(p, n, "[anon:dalvik-DEX data]")) {
        if (!(g_rules & GPP_RULE_DEX)) return 0;
        return (l->end - l->start) >= (16ull * 1024ull * 1024ull);
    }
    /* LSPlant's trampoline pool is the unnamed `/memfd: (deleted)` pair. The
     * JIT caches (`/memfd:jit-cache`, `/memfd:jit-zygote-cache`) are stock
     * and must survive; the old substring match dropped them too. */
    if (contains_ci(p, n, "/memfd: (deleted)")) {
        return (g_rules & GPP_RULE_MEMFD) != 0;
    }
    if (l->perms[0] == 'r' && l->perms[1] == '-' && l->perms[2] == '-' &&
        l->perms[3] == 's' && maps_line_libart(l)) {
        return (g_rules & GPP_RULE_ELFIMAGE) != 0;
    }
    if (!(g_rules & GPP_RULE_NEEDLES)) return 0;
    for (size_t k = 0; k < sizeof(g_needles) / sizeof(g_needles[0]); k++) {
        if (contains_ci(p, n, g_needles[k])) return 1;
    }
    if (g_module_path[0] != '\0' &&
        contains_ci(p, n, g_module_path)) {
        return 1;
    }
    return 0;
}

/*
 * Merge adjacent libart VMAs with identical perms/dev/inode/pathname and
 * contiguous address and file-offset ranges. The injected per-page r-xp
 * splits then collapse back to the stock block. No clean layout is
 * hardcoded: the rule only merges what is contiguous.
 */
static int maps_line_mergeable(const struct maps_line *prev,
                               const struct maps_line *next) {
    if (!maps_line_libart(prev) || !maps_line_libart(next)) return 0;
    if (memcmp(prev->perms, next->perms, 4) != 0) return 0;
    if (prev->dev_len != next->dev_len ||
        memcmp(prev->dev, next->dev, prev->dev_len) != 0) {
        return 0;
    }
    if (prev->inode != next->inode) return 0;
    if (prev->path_len != next->path_len ||
        memcmp(prev->path, next->path, prev->path_len) != 0) {
        return 0;
    }
    if (next->start != prev->end) return 0;
    if (next->offset != prev->offset + (prev->end - prev->start)) return 0;
    return 1;
}

/*
 * Emit the pending libart line. With no merged followers the original bytes
 * are copied verbatim; with followers the start-end header is rewritten and
 * the first line's perms/offset/dev/inode/pathname are preserved.
 */
static int flush_maps_pending(char *out, size_t cap, size_t *w,
                              const struct maps_line *p,
                              unsigned long long end, unsigned merges) {
    if (merges == 0) {
        if (*w + p->raw_len > cap) return -1;
        memcpy(out + *w, p->raw, p->raw_len);
        *w += p->raw_len;
        return 0;
    }

    char hdr[64];
    int n = snprintf(hdr, sizeof(hdr), "%llx-%llx", p->start, end);
    if (n <= 0) return -1;
    const char *rest = memchr(p->raw, ' ', p->raw_len);
    if (rest == NULL) rest = p->raw + p->raw_len;
    size_t rest_len = (size_t)(p->raw + p->raw_len - rest);
    if (*w + (size_t)n + rest_len > cap) return -1;
    memcpy(out + *w, hdr, (size_t)n);
    memcpy(out + *w + (size_t)n, rest, rest_len);
    *w += (size_t)n + rest_len;
    return 0;
}

/*
 * Clone-only, opt-in (GPP_RULE_LIBPATH): rewrite the clone's app APK/lib/oat
 * pathnames in the maps text to the stock install paths, so the VM's maps
 * table and the content it opens agree. The clone's LSPatch origin/cache
 * paths are left alone; g_rewrite_map_files is true only for the clone.
 */
static void learn_self_split(const char *raw, size_t raw_len) {
    if (g_self_split_path[0] == '/') return;
    size_t i = 0;
    while (i < raw_len) {
        size_t e = i;
        while (e < raw_len && raw[e] != '\n') e++;
        size_t line_end = (e < raw_len) ? e + 1 : e;
        struct maps_line l;
        if (parse_maps_line(raw + i, e - i, line_end - i, &l) == 0 &&
            l.path_len > 1 && l.path[0] == '/' &&
            contains_ci(l.path, l.path_len, "split_config.arm64") &&
            !contains_ci(l.path, l.path_len, "/cache/")) {
            size_t plen = l.path_len;
            if (plen >= sizeof(g_self_split_path)) {
                plen = sizeof(g_self_split_path) - 1;
            }
            memcpy(g_self_split_path, l.path, plen);
            g_self_split_path[plen] = '\0';
            g_self_split_inode = l.inode;
            return;
        }
        i = line_end;
    }
}

static int maps_line_rewrite(const struct maps_line *l, char *out, size_t cap,
                             size_t *out_len) {
    int libpath = (g_rules & GPP_RULE_LIBPATH) != 0 && g_rewrite_map_files &&
                  g_stock_path[0] == '/';
    int selfapk = (g_rules & GPP_RULE_SELFAPK) != 0 && g_rewrite_map_files &&
                  g_self_split_path[0] == '/';
    if (!libpath && !selfapk) return 0;
    if (l->path_len == 0) return 0;
    if (selfapk && g_self_split_inode != 0 && g_stock_vma_offset != 0 &&
        contains_ci(l->path, l->path_len, "libpairipcore.so")) {
        /*
         * LAB: rebuild the lib line as an in-APK mapping of the clone's own
         * split APK (the shape a real extractNativeLibs=false install has).
         */
        int n = snprintf(out, cap, "%llx-%llx %s %llx %.*s %llu %s\n",
                         l->start, l->end, l->perms, g_stock_vma_offset,
                         (int)l->dev_len, l->dev, g_self_split_inode,
                         g_self_split_path);
        if (n <= 0 || (size_t)n >= cap) return -1;
        *out_len = (size_t)n;
        return 1;
    }
    if (!libpath) return 0;
    const char *stock = NULL;
    char oat[GPP_PATH_MAX];
    if (contains_ci(l->path, l->path_len, "base.apk") &&
        g_stock_base_path[0] == '/') {
        stock = g_stock_base_path;
    } else if (contains_ci(l->path, l->path_len, "split_config.arm64") &&
               g_stock_path[0] == '/') {
        stock = g_stock_path;
    } else if (contains_ci(l->path, l->path_len, "split_config.xxhdpi") &&
               g_stock_xxhdpi_path[0] == '/') {
        stock = g_stock_xxhdpi_path;
    } else if ((contains_ci(l->path, l->path_len, "libpairipcore.so") ||
                (contains_ci(l->path, l->path_len, "/lib/arm64/") &&
                 contains_ci(l->path, l->path_len, ".so"))) &&
               g_stock_path[0] == '/') {
        stock = g_stock_path;
    } else if (contains_ci(l->path, l->path_len, "/oat/arm64/") &&
               g_stock_dir[0] == '/') {
        const char *slash = strrchr(l->path, '/');
        if (slash != NULL) {
            int n = snprintf(oat, sizeof(oat), "%soat/arm64/%s", g_stock_dir,
                             slash + 1);
            if (n > 0 && (size_t)n < sizeof(oat)) stock = oat;
        }
    }
    if (stock == NULL) return 0;
    if ((g_rules & GPP_RULE_STOCKVMA) && g_stock_vma_offset != 0 &&
        contains_ci(l->path, l->path_len, "libpairipcore.so")) {
        /*
         * LAB: rebuild the whole line so the lib mapping looks like the
         * stock in-APK mapping (stock split path, page-aligned APK offset,
         * split inode). Start/end and perms stay real; the map_files
         * listing keeps using the real range.
         */
        int n = snprintf(out, cap, "%llx-%llx %s %llx %.*s %llu %s\n",
                         l->start, l->end, l->perms, g_stock_vma_offset,
                         (int)l->dev_len, l->dev, g_stock_vma_inode, stock);
        if (n <= 0 || (size_t)n >= cap) return -1;
        *out_len = (size_t)n;
        return 1;
    }
    size_t prefix = (size_t)(l->path - l->raw);
    size_t slen = strlen(stock);
    if (prefix + slen + 1 > cap) return -1;
    memcpy(out, l->raw, prefix);
    memcpy(out + prefix, stock, slen);
    out[prefix + slen] = '\n';
    *out_len = prefix + slen + 1;
    return 1;
}

static int sanitize_maps(const char *raw, size_t raw_len, char *out,
                         size_t cap, size_t *out_len, unsigned *dropped,
                         unsigned *merged) {
    if (raw_len > cap) return -1;
    if (g_rules & GPP_RULE_SELFAPK) learn_self_split(raw, raw_len);
    size_t r = 0;
    size_t w = 0;
    unsigned d = 0;
    unsigned m = 0;
    int have_pending = 0;
    unsigned pending_merges = 0;
    struct maps_line pending;
    memset(&pending, 0, sizeof(pending));

    while (r < raw_len) {
        size_t e = r;
        while (e < raw_len && raw[e] != '\n') e++;
        size_t line_end = (e < raw_len) ? e + 1 : e;
        struct maps_line l;
        int parsed = parse_maps_line(raw + r, e - r, line_end - r, &l);

        if (parsed != 0) {
            if (have_pending) {
                if (flush_maps_pending(out, cap, &w, &pending, pending.end,
                                       pending_merges) != 0) {
                    return -1;
                }
                have_pending = 0;
                pending_merges = 0;
            }
            if (w + (line_end - r) > cap) return -1;
            memcpy(out + w, raw + r, line_end - r);
            w += line_end - r;
            r = line_end;
            continue;
        }

        if (maps_line_drop(&l)) {
            d++;
            if (have_pending) {
                if (flush_maps_pending(out, cap, &w, &pending, pending.end,
                                       pending_merges) != 0) {
                    return -1;
                }
                have_pending = 0;
                pending_merges = 0;
            }
            r = line_end;
            continue;
        }

        if (have_pending && maps_line_mergeable(&pending, &l)) {
            pending.end = l.end;
            pending_merges++;
            m++;
            r = line_end;
            continue;
        }

        if (have_pending) {
            if (flush_maps_pending(out, cap, &w, &pending, pending.end,
                                   pending_merges) != 0) {
                return -1;
            }
            have_pending = 0;
            pending_merges = 0;
        }

        if ((g_rules & GPP_RULE_MERGE) && maps_line_libart(&l)) {
            pending = l;
            have_pending = 1;
        } else {
            char rw[GPP_PATH_MAX + 256];
            size_t rwlen = 0;
            int rr = maps_line_rewrite(&l, rw, sizeof(rw), &rwlen);
            if (rr < 0) return -1;
            if (rr > 0) {
                if (w + rwlen > cap) return -1;
                memcpy(out + w, rw, rwlen);
                w += rwlen;
            } else if (flush_maps_pending(out, cap, &w, &l, l.end, 0) != 0) {
                return -1;
            }
        }
        r = line_end;
    }

    if (have_pending &&
        flush_maps_pending(out, cap, &w, &pending, pending.end,
                           pending_merges) != 0) {
        return -1;
    }
    if (w < cap) out[w] = '\0';
    *out_len = w;
    *dropped = d;
    *merged = m;
    return 0;
}

/*
 * smaps: drop the whole block (header + detail lines) for a dropped
 * mapping. libart VMA merging is maps-only: merging smaps blocks would
 * require re-aggregating Size/Rss/Pss, which is not reconstructed here.
 */
static int sanitize_smaps(const char *raw, size_t raw_len, char *out,
                          size_t cap, size_t *out_len, unsigned *dropped,
                          unsigned *merged) {
    size_t r = 0;
    size_t w = 0;
    unsigned d = 0;
    int skip_block = 0;

    while (r < raw_len) {
        size_t e = r;
        while (e < raw_len && raw[e] != '\n') e++;
        size_t line_end = (e < raw_len) ? e + 1 : e;
        if (is_smaps_header(raw + r, e - r)) {
            struct maps_line l;
            if (parse_maps_line(raw + r, e - r, line_end - r, &l) == 0 &&
                maps_line_drop(&l)) {
                skip_block = 1;
                d++;
            } else {
                skip_block = 0;
            }
        }
        if (!skip_block) {
            if (w + (line_end - r) > cap) return -1;
            memcpy(out + w, raw + r, line_end - r);
            w += line_end - r;
        }
        r = line_end;
    }
    if (w < cap) out[w] = '\0';
    *out_len = w;
    *dropped = d;
    *merged = 0;
    return 0;
}

/*
 * Read the requested proc file and produce a stock-shaped view. Returns 0
 * on success, -1 on any failure (caller fails open). The result is NUL
 * terminated when capacity allows so range parsing is safe.
 */
static int build_sanitized(const char *source, char *buf, size_t cap,
                           int smaps, size_t *out_len, unsigned *dropped,
                           unsigned *merged) {
    int fd = open(source, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t len = 0;
    for (;;) {
        if (len >= GPP_MAPS_BUF_MAX) {
            close(fd);
            return -1;
        }
        ssize_t n = read(fd, g_raw_buf + len, GPP_MAPS_BUF_MAX - len);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return -1;
        }
        if (n == 0) break;
        len += (size_t)n;
    }
    close(fd);
    if (smaps) {
        return sanitize_smaps(g_raw_buf, len, buf, cap, out_len, dropped,
                              merged);
    }
    return sanitize_maps(g_raw_buf, len, buf, cap, out_len, dropped, merged);
}

static int range_in_sanitized(const char *buf, size_t len,
                              unsigned long long start,
                              unsigned long long end) {
    size_t i = 0;
    while (i < len) {
        char *e = NULL;
        unsigned long long a = strtoull(buf + i, &e, 16);
        if (e != buf + i && *e == '-') {
            char *e2 = NULL;
            unsigned long long b = strtoull(e + 1, &e2, 16);
            /* Containment: libart splits are merged into one larger VMA. */
            if (e2 != e + 1 && a <= start && b >= end) return 1;
        }
        while (i < len && buf[i] != '\n') i++;
        if (i < len) i++;
    }
    return 0;
}

/* ---- sanitized range-set cache ----------------------------------------- */

static void view_set(size_t len) {
    g_view_len = len;
    g_view_ms = gpp_mono_ms();
}

/*
 * Build the sanitized maps view on demand. It lives in g_scratch_buf, which
 * only ever holds a maps/smaps view; the VM reads maps before map_files, so
 * the cache normally reuses the exact snapshot the VM saw.
 */
static int view_ensure(void) {
    uint64_t now = gpp_mono_ms();
    if (g_view_len > 0 && now - g_view_ms < 2000u) return 0;
    unsigned dropped = 0;
    unsigned merged = 0;
    size_t len = 0;
    if (build_sanitized("/proc/self/maps", g_scratch_buf,
                        sizeof(g_scratch_buf), 0, &len, &dropped, &merged) !=
        0) {
        g_view_len = 0;
        return -1;
    }
    view_set(len);
    return 0;
}

/* ---- lab view dump (gpp.mapsan.dump) ------------------------------------ */

/*
 * The sanitized view is otherwise invisible from outside the process. Dump
 * the first and the last view the VM reads into the app cache, next to a
 * copy of the raw maps, so the rules can be diffed against the real view.
 */
static int app_cache_dir(char *out, size_t cap) {
    char cmd[256];
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, cmd, sizeof(cmd) - 1);
    close(fd);
    if (n <= 0) return -1;
    cmd[n] = '\0';
    size_t len = 0;
    while (len < (size_t)n && cmd[len] != '\0') len++;
    if (len == 0 || len > 200) return -1;
    for (size_t i = 0; i < len; i++) {
        char c = cmd[i];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
              (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-')) {
            return -1;
        }
    }
    int k = snprintf(out, cap, "/data/user/0/%.*s/cache", (int)len, cmd);
    return (k > 0 && (size_t)k < cap) ? 0 : -1;
}

static void dump_copy(const char *dir, const char *name, const char *source,
                      const char *data, size_t len) {
    char p[GPP_PATH_MAX];
    int k = snprintf(p, sizeof(p), "%s/%s", dir, name);
    if (k <= 0 || (size_t)k >= sizeof(p)) return;
    int out = open(p, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (out < 0) return;
    if (data != NULL) {
        size_t off = 0;
        while (off < len) {
            ssize_t w = write(out, data + off, len - off);
            if (w < 0) {
                if (errno == EINTR) continue;
                break;
            }
            off += (size_t)w;
        }
    } else if (source != NULL) {
        int in = open(source, O_RDONLY | O_CLOEXEC);
        if (in >= 0) {
            char tmp[4096];
            for (;;) {
                ssize_t r = read(in, tmp, sizeof(tmp));
                if (r < 0) {
                    if (errno == EINTR) continue;
                    break;
                }
                if (r == 0) break;
                size_t off = 0;
                while (off < (size_t)r) {
                    ssize_t w = write(out, tmp + off, (size_t)r - off);
                    if (w < 0) {
                        if (errno == EINTR) continue;
                        break;
                    }
                    off += (size_t)w;
                }
            }
            close(in);
        }
    }
    close(out);
}

static void dump_view(const char *source, const char *buf, size_t len) {
    if (!g_dump) return;
    char dir[GPP_PATH_MAX];
    if (app_cache_dir(dir, sizeof(dir)) != 0) return;
    if (g_dump_seq == 0) {
        dump_copy(dir, "gpp-mapsan-first.txt", NULL, buf, len);
        dump_copy(dir, "gpp-mapsan-raw-first.txt", source, NULL, 0);
    }
    g_dump_seq++;
    dump_copy(dir, "gpp-mapsan-last.txt", NULL, buf, len);
    dump_copy(dir, "gpp-mapsan-raw-last.txt", source, NULL, 0);
}

/* ---- memfd / ADDFD ----------------------------------------------------- */

static int make_memfd(const char *data, size_t len) {
    int fd = (int)syscall(__NR_memfd_create, "gpp-maps",
                          (unsigned)MFD_CLOEXEC);
    if (fd < 0) return -1;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            close(fd);
            return -1;
        }
        off += (size_t)n;
    }
    if (lseek(fd, 0, SEEK_SET) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

#ifdef SECCOMP_IOCTL_NOTIF_ADDFD
static int notif_addfd(int listen_fd, uint64_t id, int srcfd, int cloexec) {
    struct seccomp_notif_addfd add;
    memset(&add, 0, sizeof(add));
    add.id = id;
    add.flags = 0;
    add.srcfd = (uint32_t)srcfd;
    add.newfd = 0;
    add.newfd_flags = cloexec ? O_CLOEXEC : 0;
    return (int)ioctl(listen_fd, SECCOMP_IOCTL_NOTIF_ADDFD, &add);
}
#else
static int notif_addfd(int listen_fd, uint64_t id, int srcfd, int cloexec) {
    (void)listen_fd;
    (void)id;
    (void)srcfd;
    (void)cloexec;
    return -1;
}
#endif

/* ---- ADDFD probe ------------------------------------------------------- */

struct gpp_probe {
    int listener_fd;
    int ready;
    int abort;
};

/* Static: the detached probe thread may outlive a timeout return. */
static struct gpp_probe g_probe;

static void *gpp_probe_thread(void *arg) {
    struct gpp_probe *sh = (struct gpp_probe *)arg;
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 (uint32_t)offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_getpid, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
    };
    struct sock_fprog prog;
    memset(&prog, 0, sizeof(prog));
    prog.len = (unsigned short)(sizeof(filter) / sizeof(filter[0]));
    prog.filter = filter;

    int lfd = -1;
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) == 0) {
        lfd = (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER,
                           SECCOMP_FILTER_FLAG_NEW_LISTENER, &prog);
    }
    sh->listener_fd = lfd;
    __atomic_store_n(&sh->ready, 1, __ATOMIC_RELEASE);
    if (lfd < 0) return NULL;
    if (__atomic_load_n(&sh->abort, __ATOMIC_ACQUIRE)) return NULL;
    /* Blocks until the installer answers the notification. */
    syscall(__NR_getpid);
    return NULL;
}

/*
 * Detect the user-notification backend once. A throwaway thread installs a
 * filter that traps getpid(); the installer answers with ADDFD.
 *
 * Return: -1 = SECCOMP_FILTER_FLAG_NEW_LISTENER unsupported (pre-5.0 kernel,
 * use the SIGSYS trap backend); 0 = listener works but ADDFD does not;
 * 1 = listener + ADDFD.
 *
 * The listener fd is owned by this thread and closed after the probe
 * thread has exited, so there is no double close.
 */
static int probe_addfd(void) {
#ifdef SECCOMP_IOCTL_NOTIF_ADDFD
    memset(&g_probe, 0, sizeof(g_probe));
    g_probe.listener_fd = -1;

    pthread_t th;
    if (pthread_create(&th, NULL, gpp_probe_thread, &g_probe) != 0) return 0;

    for (int i = 0; i < 2000; i++) {
        if (__atomic_load_n(&g_probe.ready, __ATOMIC_ACQUIRE)) break;
        usleep(1000);
    }
    if (!__atomic_load_n(&g_probe.ready, __ATOMIC_ACQUIRE)) {
        __atomic_store_n(&g_probe.abort, 1, __ATOMIC_RELEASE);
        int lfd = g_probe.listener_fd;
        if (lfd >= 0) {
            /* Unblocks a probe thread already waiting in getpid(). */
            close(lfd);
            pthread_join(th, NULL);
        } else {
            pthread_join(th, NULL);
            lfd = g_probe.listener_fd;
            if (lfd >= 0) close(lfd);
        }
        return lfd >= 0 ? 0 : -1;
    }

    int lfd = g_probe.listener_fd;
    if (lfd < 0) {
        pthread_join(th, NULL);
        return -1;
    }

    struct pollfd pfd;
    pfd.fd = lfd;
    pfd.events = POLLIN;
    pfd.revents = 0;
    if (poll(&pfd, 1, 2000) <= 0) {
        close(lfd);
        pthread_join(th, NULL);
        return 0;
    }

    struct seccomp_notif req;
    memset(&req, 0, sizeof(req));
    if (ioctl(lfd, SECCOMP_IOCTL_NOTIF_RECV, &req) < 0) {
        close(lfd);
        pthread_join(th, NULL);
        return 0;
    }

    int supported = 0;
    int src = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (src >= 0) {
        int nfd = notif_addfd(lfd, req.id, src, 0);
        close(src);
        if (nfd >= 0) {
            supported = 1;
            close(nfd);
        }
    }

    struct seccomp_notif_resp resp;
    memset(&resp, 0, sizeof(resp));
    resp.id = req.id;
    resp.val = 0;
    ioctl(lfd, SECCOMP_IOCTL_NOTIF_SEND, &resp);
    pthread_join(th, NULL);
    close(lfd);
    return supported;
#else
    return 0;
#endif
}

/* ---- open helpers ------------------------------------------------------ */

/* Extract the flags for a sanitizer decision. */
static int open_flags_for(int nr, const struct seccomp_data *data,
                          int *flags_out, struct open_how *how_out) {
    if (nr == __NR_openat) {
        *flags_out = (int)data->args[2];
        return 0;
    }
#ifdef __NR_open
    if (nr == __NR_open) {
        *flags_out = (int)data->args[1];
        return 0;
    }
#endif
    if (nr == __NR_openat2) {
        if (read_open_how((uintptr_t)data->args[2], how_out) != 0) return -1;
        *flags_out = (int)how_out->flags;
        return 0;
    }
    return -1;
}

/* ---- fallback read-hook table ------------------------------------------ */

static int maps_fd_find(int fd) {
    for (int i = 0; i < GPP_MAX_MAPS_FDS; i++) {
        if (g_maps_fds[i].fd == fd) return i;
    }
    return -1;
}

static int maps_fd_slot(void) {
    for (int i = 0; i < GPP_MAX_MAPS_FDS; i++) {
        if (g_maps_fds[i].fd < 0) return i;
    }
    return -1;
}

/* Perform the target's open in the shared fd table. -2 = unsupported nr. */
static long open_target_proc(int nr, int dirfd, const char *path, int flags,
                             const struct open_how *how,
                             unsigned long long mode_arg) {
    if (nr == __NR_openat) {
        return openat(dirfd, path, flags, (mode_t)mode_arg);
    }
    if (nr == __NR_openat2) {
        return syscall(__NR_openat2, dirfd, path, how, sizeof(*how));
    }
#ifdef __NR_open
    if (nr == __NR_open) {
        return open(path, flags, (mode_t)mode_arg);
    }
#endif
    return -2;
}

/* ---- notification handlers --------------------------------------------- */

/* Derive the stock base/split/lib paths from the arm64 split path. */
static void derive_stock_paths(void) {
    g_stock_dir[0] = '\0';
    g_stock_base_path[0] = '\0';
    g_stock_xxhdpi_path[0] = '\0';
    g_stock_lib_path[0] = '\0';
    if (g_stock_path[0] != '/') return;
    const char *slash = strrchr(g_stock_path, '/');
    if (slash == NULL) return;
    size_t dlen = (size_t)(slash - g_stock_path) + 1;
    if (dlen >= sizeof(g_stock_dir)) return;
    memcpy(g_stock_dir, g_stock_path, dlen);
    g_stock_dir[dlen] = '\0';
    snprintf(g_stock_base_path, sizeof(g_stock_base_path), "%sbase.apk",
             g_stock_dir);
    snprintf(g_stock_xxhdpi_path, sizeof(g_stock_xxhdpi_path),
             "%ssplit_config.xxhdpi.apk", g_stock_dir);
    snprintf(g_stock_lib_path, sizeof(g_stock_lib_path),
             "%slib/arm64/libpairipcore.so", g_stock_dir);
}

/* Stock replacement for a clone APK/lib map_files target, or NULL. */
static const char *stock_target_for(const char *tgt, size_t len) {
    int rewrite = (g_mode == GPP_MODE_LEGACY) ||
                  (g_rules & (GPP_RULE_STOCKFD | GPP_RULE_LIBPATH |
                              GPP_RULE_SELFAPK)) != 0;
    if (!rewrite) return NULL;
    if ((g_rules & GPP_RULE_SELFAPK) && g_self_split_path[0] == '/' &&
        contains_ci(tgt, len, "libpairipcore.so")) {
        return g_self_split_path;
    }
    if (contains_ci(tgt, len, "libpairipcore.so") && g_stock_path[0] == '/') {
        return g_stock_path;
    }
    if (contains_ci(tgt, len, "base.apk") && g_stock_base_path[0] == '/') {
        return g_stock_base_path;
    }
    if (contains_ci(tgt, len, "split_config.arm64") &&
        g_stock_path[0] == '/') {
        return g_stock_path;
    }
    if (contains_ci(tgt, len, "split_config.xxhdpi") &&
        g_stock_xxhdpi_path[0] == '/') {
        return g_stock_xxhdpi_path;
    }
    return NULL;
}

/*
 * Pre-open the clone's real libpairipcore.so from the first sanitized maps
 * view. The helper is unfiltered; the fork child inherits the fd. The clone
 * lib bytes are the stock lib bytes, so the child's lib open returns a real
 * ELF even though the stock app maps the same lib from its split APK.
 */
static void preopen_host_lib_from_view(const char *buf, size_t len) {
    if (g_pre_host_lib_fd >= 0 || len == 0) return;
    size_t i = 0;
    while (i < len) {
        size_t e = i;
        while (e < len && buf[e] != '\n') e++;
        size_t line_end = (e < len) ? e + 1 : e;
        struct maps_line l;
        if (parse_maps_line(buf + i, e - i, line_end - i, &l) == 0 &&
            l.path_len > 0 &&
            contains_ci(l.path, l.path_len, "libpairipcore.so")) {
            size_t plen = l.path_len;
            if (plen >= sizeof(g_host_lib_path)) {
                plen = sizeof(g_host_lib_path) - 1;
            }
            memcpy(g_host_lib_path, l.path, plen);
            g_host_lib_path[plen] = '\0';
            g_pre_host_lib_fd = open(g_host_lib_path, O_RDONLY | O_CLOEXEC);
            gpp_log("host lib preopen fd=%d path=%s", g_pre_host_lib_fd,
                    g_host_lib_path);
            return;
        }
        i = line_end;
    }
}

/*
 * readlinkat: keep the libpairipcore -> stock split rewrite. In sanitize
 * mode a map_files range that is not visible in the sanitized maps view
 * returns -ENOENT so the VM cannot see the injected mapping.
 */
static int handle_readlinkat(struct seccomp_notif *req,
                             struct seccomp_notif_resp *resp) {
    int dirfd = (int)req->data.args[0];
    char path[GPP_PATH_MAX];
    if (read_target_str((uintptr_t)req->data.args[1], path, sizeof(path)) != 0) {
        return 0;
    }
    char *buf = (char *)(uintptr_t)untag(req->data.args[2]);
    size_t size = (size_t)req->data.args[3];

    /* LOG/SANITIZE only care about proc links; let everything else run. */
    if (g_mode != GPP_MODE_LEGACY && strncmp(path, "/proc/", 6) != 0) {
        return 0;
    }

    if (g_mode == GPP_MODE_SANITIZE && is_map_files_path(path)) {
        unsigned long long start = 0;
        unsigned long long end = 0;
        if (map_files_range(path, &start, &end)) {
            if (view_ensure() == 0 &&
                !range_in_sanitized(g_scratch_buf, g_view_len, start, end)) {
                gpp_log("map_files ENOENT %s", path);
                resp->error = ENOENT;
                resp->val = 0;
                return 1;
            }
        }
    }

    long ret = syscall(__NR_readlinkat, dirfd, path, buf, size);
    if (g_rewrite_map_files && ret > 0 &&
        strstr(path, "/map_files/") != NULL) {
        char tgt[GPP_PATH_MAX];
        size_t tn = (size_t)ret;
        if (tn >= sizeof(tgt)) tn = sizeof(tgt) - 1;
        memcpy(tgt, buf, tn);
        tgt[tn] = '\0';
        const char *stock = stock_target_for(tgt, tn);
        if (stock != NULL) {
            size_t sl = strlen(stock);
            if (sl < size) {
                memcpy(buf, stock, sl + 1);
                ret = (long)sl;
                if (g_mode == GPP_MODE_SANITIZE) {
                    gpp_log("readlinkat rewrite %s -> %s", tgt, stock);
                }
            }
        }
    }

    if (g_mode == GPP_MODE_LOG && strncmp(path, "/proc/", 6) == 0) {
        char tgt[192];
        size_t tn = 0;
        if (ret > 0) {
            tn = (size_t)ret;
            if (tn > sizeof(tgt) - 1) tn = sizeof(tgt) - 1;
            memcpy(tgt, buf, tn);
        }
        tgt[tn] = '\0';
        gpp_log("readlinkat path=%s ret=%ld target=%s", path, ret, tgt);
    }

    if (ret < 0) {
        resp->error = (int)-ret;
        resp->val = 0;
    } else {
        resp->val = ret;
    }
    return 1;
}

/* LOG mode: run /proc opens so the result is known, then log it. */
static int handle_log_open(struct seccomp_notif *req,
                           struct seccomp_notif_resp *resp) {
    int nr = (int)req->data.nr;
    int dirfd = (int)req->data.args[0];
    char path[GPP_PATH_MAX];
    if (read_target_str((uintptr_t)req->data.args[1], path, sizeof(path)) != 0) {
        return 0;
    }
    if (strncmp(path, "/proc/", 6) != 0) return 0;

    if (nr == __NR_openat2 &&
        (size_t)req->data.args[3] < sizeof(struct open_how)) {
        return 0;
    }
    int flags = 0;
    struct open_how how;
    memset(&how, 0, sizeof(how));
    if (nr == __NR_openat) {
        flags = (int)req->data.args[2];
    } else if (nr == __NR_openat2) {
        if (read_open_how((uintptr_t)req->data.args[2], &how) != 0) return 0;
        flags = (int)how.flags;
    }
#ifdef __NR_open
    else if (nr == __NR_open) {
        flags = (int)req->data.args[1];
    }
#endif
    else {
        return 0;
    }

    long ret = 0;
    int did = 0;
    if (nr == __NR_openat) {
        ret = openat(dirfd, path, flags, (mode_t)req->data.args[3]);
        did = 1;
    } else if (nr == __NR_openat2) {
        ret = syscall(__NR_openat2, dirfd, path, &how, sizeof(how));
        did = 1;
    }
#ifdef __NR_open
    else if (nr == __NR_open) {
        ret = open(path, flags, (mode_t)req->data.args[2]);
        did = 1;
    }
#endif
    if (!did) return 0;
    if (ret < 0) ret = -errno;

    gpp_log("open nr=%d path=%s flags=%#x ret=%ld", nr, path, flags, ret);
    if (ret < 0) {
        resp->error = (int)-ret;
        resp->val = 0;
    } else {
        resp->val = ret;
    }
    return 1;
}

/*
 * LOG mode: trace APK content reads. pread64 is served from the supervisor so
 * the logged FNV-1a covers the exact bytes the VM receives; the offset is
 * explicit, so a failed write-back does not consume anything.
 */
static int handle_log_pread64(struct seccomp_notif *req,
                              struct seccomp_notif_resp *resp) {
    int fd = (int)req->data.args[0];
    char path[GPP_PATH_MAX];
    if (!fd_is_apk(fd, path, sizeof(path))) return 0;
    uintptr_t ubuf = untag((uintptr_t)req->data.args[1]);
    size_t count = (size_t)req->data.args[2];
    off_t off = (off_t)req->data.args[3];
    size_t cap = count;
    if (cap > sizeof(g_scratch_buf)) cap = sizeof(g_scratch_buf);
    long n = syscall(__NR_pread64, fd, g_scratch_buf, cap, off);
    if (n < 0) {
        int e = errno;
        gpp_log("pread64 path=%s off=%lld len=%zu errno=%d", path,
                (long long)off, count, e);
        resp->error = e;
        resp->val = 0;
        return 1;
    }
    if (n > 0) {
        struct iovec local;
        struct iovec remote;
        local.iov_base = g_scratch_buf;
        local.iov_len = (size_t)n;
        remote.iov_base = (void *)ubuf;
        remote.iov_len = (size_t)n;
        long w = syscall(__NR_process_vm_writev, syscall(__NR_getpid), &local, 1, &remote,
                         1, 0);
        if (w != n) {
            int e = (w < 0) ? errno : EFAULT;
            gpp_log("pread64 copy failed path=%s n=%ld errno=%d", path, n, e);
            resp->error = e;
            resp->val = 0;
            return 1;
        }
    }
    gpp_log("pread64 path=%s off=%lld len=%zu n=%ld fnv=%016llx", path,
            (long long)off, count, n,
            (unsigned long long)fnv1a64(g_scratch_buf, (size_t)n));
    resp->val = n;
    return 1;
}

/* LOG mode: log APK mmap requests (fd, length, prot, flags, offset). */
static int handle_log_mmap(struct seccomp_notif *req,
                           struct seccomp_notif_resp *resp) {
    (void)resp;
    int fd = (int)req->data.args[4];
    char path[GPP_PATH_MAX];
    if (!fd_is_apk(fd, path, sizeof(path))) return 0;
    gpp_log("mmap path=%s len=%llu prot=%#llx flags=%#llx off=%lld", path,
            (unsigned long long)req->data.args[1],
            (unsigned long long)req->data.args[2],
            (unsigned long long)req->data.args[3],
            (long long)req->data.args[5]);
    return 0; /* CONTINUE */
}

/* LOG mode: log APK fstat (size) and serve the real struct. */
static int handle_log_fstat(struct seccomp_notif *req,
                            struct seccomp_notif_resp *resp) {
    int fd = (int)req->data.args[0];
    char path[GPP_PATH_MAX];
    if (!fd_is_apk(fd, path, sizeof(path))) return 0;
    struct stat st;
    memset(&st, 0, sizeof(st));
    if (fstat(fd, &st) != 0) {
        int e = errno;
        gpp_log("fstat path=%s errno=%d", path, e);
        resp->error = e;
        resp->val = 0;
        return 1;
    }
    struct iovec local;
    struct iovec remote;
    local.iov_base = &st;
    local.iov_len = sizeof(st);
    remote.iov_base = (void *)untag((uintptr_t)req->data.args[1]);
    remote.iov_len = sizeof(st);
    long w = syscall(__NR_process_vm_writev, syscall(__NR_getpid), &local, 1, &remote, 1,
                     0);
    if (w != (long)sizeof(st)) {
        int e = (w < 0) ? errno : EFAULT;
        gpp_log("fstat copy failed path=%s errno=%d", path, e);
        resp->error = e;
        resp->val = 0;
        return 1;
    }
    gpp_log("fstat path=%s size=%lld", path, (long long)st.st_size);
    resp->val = 0;
    return 1;
}

/* Forward declaration: defined with the getdents64 handler below. */
static int visible_task_count(void);

/*
 * SANITIZE mode: substitute a memfd for maps/smaps. Preferred path is
 * ADDFD; when the kernel lacks it, perform the open here and mark the fd
 * for the read hook.
 */
static int handle_sanitize_open(int listen_fd, struct seccomp_notif *req,
                                struct seccomp_notif_resp *resp) {
    int nr = (int)req->data.nr;
    int dirfd = (int)req->data.args[0];
    char path[GPP_PATH_MAX];
    if (read_target_str((uintptr_t)req->data.args[1], path, sizeof(path)) != 0) {
        return 0;
    }
    if (!is_maps_path(path) && !is_status_path(path)) return 0;

    if (nr == __NR_openat2 &&
        (size_t)req->data.args[3] < sizeof(struct open_how)) {
        return 0;
    }
    int flags = 0;
    struct open_how how;
    memset(&how, 0, sizeof(how));
    if (open_flags_for(nr, &req->data, &flags, &how) != 0) return 0;

    /* Only a plain read-only open can be substituted safely. */
    if ((flags & O_ACCMODE) != O_RDONLY ||
        (flags & (O_CREAT | O_EXCL | O_TRUNC | O_APPEND | O_DIRECTORY |
                  O_PATH)) != 0) {
        gpp_log("proc skip flags=%#x path=%s", flags, path);
        return 0;
    }

    int use_realfd = (g_rules & GPP_RULE_REALFD) != 0;

    /* status: the real file exposes the in-memory-dex footprint (RssAnon
     * 127 MB vs 46 MB clean). Serve the stock snapshot with our pid. */
    if (is_status_path(path)) {
        if (!(g_rules & GPP_RULE_STATUS)) return 0;
        char snap[2048];
        size_t slen = strlen(g_stock_status);
        if (slen > sizeof(snap) - 1) slen = sizeof(snap) - 1;
        memcpy(snap, g_stock_status, slen);
        snap[slen] = '\0';
        int pid = (int)syscall(__NR_getpid);
        patch_pid(snap, "Tgid:\t", pid);
        patch_pid(snap, "Pid:\t", pid);
        patch_pid(snap, "NSpid:\t", pid);
        patch_pid(snap, "NStgid:\t", pid);
        /* The stock snapshot's Threads is from another run. Report the count
         * the sanitized task listing exposes, so the two views agree. */
        int visible = visible_task_count();
        if (visible > 0) patch_pid(snap, "Threads:\t", visible);
        slen = strlen(snap);
        if (!use_realfd && g_addfd_ok) {
            int mfd = make_memfd(snap, slen);
            if (mfd >= 0) {
                int nfd = notif_addfd(listen_fd, req->id, mfd,
                                      (flags & O_CLOEXEC) != 0);
                close(mfd);
                if (nfd >= 0) {
                    resp->val = nfd;
                    gpp_log("status open pid=%d size=%zu threads=%d addfd=1",
                            pid, slen, visible);
                    return 1;
                }
                gpp_log("status ADDFD failed errno=%d; fail open", errno);
                g_addfd_ok = 0;
            } else {
                gpp_log("status memfd failed errno=%d", errno);
            }
        }
        if (!g_filter_has_read) {
            gpp_log("status no read filter; fail open");
            return 0;
        }
        int sslot = maps_fd_slot();
        if (sslot < 0) {
            gpp_log("status fd table full; fail open");
            return 0;
        }
        long sfd = open_target_proc(nr, dirfd, path, flags, &how,
                                    req->data.args[3]);
        if (sfd == -2) return 0;
        if (sfd < 0) {
            resp->error = errno;
            resp->val = 0;
            return 1;
        }
        memcpy(g_status_buf, snap, slen);
        g_maps_fds[sslot].fd = (int)sfd;
        g_maps_fds[sslot].off = 0;
        g_maps_fds[sslot].buf = g_status_buf;
        g_maps_fds[sslot].len = slen;
        resp->val = sfd;
        gpp_log("status fallback fd=%ld size=%zu threads=%d", sfd, slen,
                visible);
        return 1;
    }

    unsigned dropped = 0;
    unsigned merged = 0;
    size_t slen = 0;
    int smaps = strstr(path, "/smaps") != NULL;
    if (build_sanitized(path, g_scratch_buf, sizeof(g_scratch_buf), smaps,
                        &slen, &dropped, &merged) != 0) {
        gpp_log("maps sanitize failed path=%s", path);
        return 0;
    }
    view_set(slen);
    preopen_host_lib_from_view(g_scratch_buf, slen);
    dump_view(path, g_scratch_buf, slen);
    gpp_log("maps open path=%s flags=%#x size=%zu dropped=%u merged=%u "
            "addfd=%d",
            path, flags, slen, dropped, merged, g_addfd_ok);

    if (!use_realfd && g_addfd_ok) {
        int mfd = make_memfd(g_scratch_buf, slen);
        if (mfd >= 0) {
            int nfd = notif_addfd(listen_fd, req->id, mfd,
                                  (flags & O_CLOEXEC) != 0);
            close(mfd);
            if (nfd >= 0) {
                resp->val = nfd;
                return 1;
            }
            gpp_log("ADDFD failed errno=%d; fallback", errno);
            g_addfd_ok = 0;
        } else {
            gpp_log("memfd failed errno=%d", errno);
        }
    }

    if (!g_filter_has_read) {
        gpp_log("no read filter; fail open path=%s", path);
        return 0;
    }

    int slot = maps_fd_slot();
    if (slot < 0) {
        gpp_log("maps fd table full; fail open");
        return 0;
    }

    long fd = open_target_proc(nr, dirfd, path, flags, &how,
                               req->data.args[3]);
    if (fd == -2) return 0;
    if (fd < 0) {
        resp->error = errno;
        resp->val = 0;
        return 1;
    }

    memcpy(g_maps_buf, g_scratch_buf, slen);
    g_maps_len = slen;
    g_maps_fds[slot].fd = (int)fd;
    g_maps_fds[slot].off = 0;
    g_maps_fds[slot].buf = g_maps_buf;
    g_maps_fds[slot].len = slen;
    resp->val = fd;
    gpp_log("maps fallback fd=%ld size=%zu realfd=%d", fd, slen, use_realfd);
    return 1;
}

/* Read-hook fallback: serve the sanitized snapshot for marked fds. */
static int handle_sanitize_read(struct seccomp_notif *req,
                                struct seccomp_notif_resp *resp) {
    int fd = (int)req->data.args[0];
    int idx = maps_fd_find(fd);
    if (idx < 0) return 0;

    char *buf = (char *)(uintptr_t)req->data.args[1];
    size_t count = (size_t)req->data.args[2];
    off_t off = g_maps_fds[idx].off;
    const char *snap = g_maps_fds[idx].buf;
    size_t snap_len = g_maps_fds[idx].len;
    if (snap == NULL) return 0;
    if ((size_t)off >= snap_len) {
        resp->val = 0;
        return 1;
    }

    size_t n = snap_len - (size_t)off;
    if (n > count) n = count;
    struct iovec local;
    struct iovec remote;
    local.iov_base = (void *)(snap + off);
    local.iov_len = n;
    remote.iov_base = (void *)untag((uintptr_t)buf);
    remote.iov_len = n;
    long w = syscall(__NR_process_vm_writev, syscall(__NR_getpid), &local, 1, &remote, 1,
                     0);
    if (w < 0) {
        resp->error = errno;
        resp->val = 0;
        return 1;
    }
    g_maps_fds[idx].off += w;
    resp->val = w;
    return 1;
}

static void handle_sanitize_close(struct seccomp_notif *req) {
    int fd = (int)req->data.args[0];
    int idx = maps_fd_find(fd);
    if (idx >= 0) {
        g_maps_fds[idx].fd = -1;
        g_maps_fds[idx].off = 0;
        g_maps_fds[idx].buf = NULL;
        g_maps_fds[idx].len = 0;
    }
}

/* pread64 on a marked fd: serve the snapshot at the requested offset without
 * moving the tracked read position. */
static int handle_sanitize_pread64(struct seccomp_notif *req,
                                   struct seccomp_notif_resp *resp) {
    int fd = (int)req->data.args[0];
    int idx = maps_fd_find(fd);
    if (idx < 0) return 0;
    char *buf = (char *)(uintptr_t)req->data.args[1];
    size_t count = (size_t)req->data.args[2];
    off_t off = (off_t)req->data.args[3];
    const char *snap = g_maps_fds[idx].buf;
    size_t snap_len = g_maps_fds[idx].len;
    if (snap == NULL) return 0;
    if (off < 0 || (size_t)off >= snap_len) {
        resp->val = 0;
        return 1;
    }
    size_t n = snap_len - (size_t)off;
    if (n > count) n = count;
    struct iovec local;
    struct iovec remote;
    local.iov_base = (void *)(snap + off);
    local.iov_len = n;
    remote.iov_base = (void *)untag((uintptr_t)buf);
    remote.iov_len = n;
    long w = syscall(__NR_process_vm_writev, syscall(__NR_getpid), &local, 1, &remote, 1,
                     0);
    if (w < 0) {
        resp->error = errno;
        resp->val = 0;
        return 1;
    }
    resp->val = w;
    return 1;
}

/* lseek on a marked fd: keep the synthetic position in sync. */
static int handle_sanitize_lseek(struct seccomp_notif *req,
                                 struct seccomp_notif_resp *resp) {
    int fd = (int)req->data.args[0];
    int idx = maps_fd_find(fd);
    if (idx < 0) return 0;
    off_t off = (off_t)req->data.args[1];
    int whence = (int)req->data.args[2];
    off_t base = 0;
    if (whence == SEEK_CUR) {
        base = g_maps_fds[idx].off;
    } else if (whence == SEEK_END) {
        base = (off_t)g_maps_fds[idx].len;
    } else if (whence != SEEK_SET) {
        return 0;
    }
    off_t next = base + off;
    if (next < 0) {
        resp->error = EINVAL;
        resp->val = 0;
        return 1;
    }
    g_maps_fds[idx].off = next;
    resp->val = next;
    return 1;
}

/* ---- getdents64 sanitizer ---------------------------------------------- */

/*
 * Count the threads the sanitized /proc/<pid>/task listing exposes. The
 * supervisor is not trapped, so it can read the real directory.
 */
static int visible_task_count(void) {
    int fd = open("/proc/self/task", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return -1;
    int visible = 0;
    for (;;) {
        long n = syscall(__NR_getdents64, fd, g_dir_buf, sizeof(g_dir_buf));
        if (n < 0) {
            if (errno == EINTR) continue;
            visible = -1;
            break;
        }
        if (n == 0) break;
        size_t r = 0;
        int bad = 0;
        while (r + offsetof(struct gpp_dirent64, d_name) + 1 <= (size_t)n) {
            struct gpp_dirent64 *d =
                (struct gpp_dirent64 *)(void *)(g_dir_buf + r);
            if (d->d_reclen < offsetof(struct gpp_dirent64, d_name) + 1 ||
                r + d->d_reclen > (size_t)n) {
                bad = 1;
                break;
            }
            if (strcmp(d->d_name, ".") != 0 && strcmp(d->d_name, "..") != 0) {
                char *e = NULL;
                long tid = strtol(d->d_name, &e, 10);
                if (e == d->d_name || *e != '\0' || !is_hidden_tid((pid_t)tid)) {
                    visible++;
                }
            }
            r += d->d_reclen;
        }
        if (bad) {
            visible = -1;
            break;
        }
    }
    close(fd);
    return visible;
}

/*
 * Compact a getdents64 buffer in place. map_files entries are kept only when
 * their range is contained in the sanitized view; task entries are kept
 * unless the tid belongs to a helper thread of this library.
 */
static size_t filter_dirents64(int kind, char *buf, size_t len,
                               unsigned *dropped) {
    size_t r = 0;
    size_t w = 0;
    while (r + offsetof(struct gpp_dirent64, d_name) + 1 <= len) {
        struct gpp_dirent64 *d = (struct gpp_dirent64 *)(void *)(buf + r);
        if (d->d_reclen < offsetof(struct gpp_dirent64, d_name) + 1 ||
            r + d->d_reclen > len) {
            break;
        }
        int keep = 1;
        if (kind == GPP_DIR_MAP_FILES) {
            unsigned long long start = 0;
            unsigned long long end = 0;
            if (parse_range_hex(d->d_name, &start, &end, 0) &&
                !range_in_sanitized(g_scratch_buf, g_view_len, start, end)) {
                keep = 0;
            }
        } else if (kind == GPP_DIR_TASK) {
            char *e = NULL;
            long tid = strtol(d->d_name, &e, 10);
            if (e != d->d_name && *e == '\0' && is_hidden_tid((pid_t)tid)) {
                keep = 0;
            }
        }
        if (keep) {
            if (w != r) memmove(buf + w, buf + r, d->d_reclen);
            w += d->d_reclen;
        } else {
            (*dropped)++;
        }
        r += d->d_reclen;
    }
    return w;
}

/*
 * LOG mode logs every /proc directory listing. SANITIZE mode filters the
 * map_files and task directories; all other fds pass through untouched.
 * The fd's file position advances by the entries consumed here, exactly as
 * if the target had made the syscall itself.
 */
static int handle_getdents64(struct seccomp_notif *req,
                             struct seccomp_notif_resp *resp) {
    int fd = (int)req->data.args[0];
    char path[GPP_PATH_MAX];
    int kind = classify_dir_fd(fd, path, sizeof(path));
    if (kind == GPP_DIR_NONE) return 0;
    if (g_mode == GPP_MODE_SANITIZE) {
        if (kind == GPP_DIR_PROC) return 0;
        if (kind == GPP_DIR_MAP_FILES && view_ensure() != 0) {
            gpp_log("getdents64 view failed; fail open path=%s", path);
            return 0;
        }
    } else if (g_mode != GPP_MODE_LOG) {
        return 0;
    }

    size_t count = (size_t)req->data.args[2];
    if (count < offsetof(struct gpp_dirent64, d_name) + 1) return 0;
    size_t cap = count;
    if (cap > sizeof(g_dir_buf)) cap = sizeof(g_dir_buf);

    /* LOG mode only observes: pass every entry through. SANITIZE filters a
     * directory kind only when its rule is enabled. */
    int fkind = GPP_DIR_PROC;
    if (g_mode == GPP_MODE_SANITIZE) {
        if (kind == GPP_DIR_MAP_FILES && (g_rules & GPP_RULE_MAPFILES)) {
            fkind = kind;
        } else if (kind == GPP_DIR_TASK && (g_rules & GPP_RULE_TASK)) {
            fkind = kind;
        }
    }
    size_t kept = 0;
    unsigned dropped = 0;
    int eof = 0;
    /* A chunk that filters to zero is not EOF: fetch the next one. */
    for (int guard = 0; guard < 64 && kept == 0 && !eof; guard++) {
        long n = syscall(__NR_getdents64, fd, g_dir_buf, cap);
        if (n < 0) {
            int e = errno;
            gpp_log("getdents64 path=%s errno=%d", path, e);
            resp->error = e;
            resp->val = 0;
            return 1;
        }
        if (n == 0) {
            eof = 1;
            break;
        }
        kept = filter_dirents64(fkind, g_dir_buf, (size_t)n, &dropped);
    }

    if (kept > 0) {
        struct iovec local;
        struct iovec remote;
        local.iov_base = g_dir_buf;
        local.iov_len = kept;
        remote.iov_base = (void *)untag((uintptr_t)req->data.args[1]);
        remote.iov_len = kept;
        long w = syscall(__NR_process_vm_writev, syscall(__NR_getpid), &local, 1, &remote,
                         1, 0);
        if (w != (long)kept) {
            int e = (w < 0) ? errno : EFAULT;
            gpp_log("getdents64 copy failed path=%s kept=%zu errno=%d", path,
                    kept, e);
            resp->error = e;
            resp->val = 0;
            return 1;
        }
    }
    gpp_log("getdents64 path=%s kind=%d kept=%zu dropped=%u eof=%d", path,
            kind, kept, dropped, eof);
    resp->val = (long)kept;
    return 1;
}

/* ---- legacy handlers --------------------------------------------------- */

static int handle_legacy_readlinkat(struct seccomp_notif *req,
                                    struct seccomp_notif_resp *resp) {
    return handle_readlinkat(req, resp);
}

static int handle_legacy_read(struct seccomp_notif *req,
                              struct seccomp_notif_resp *resp) {
    int fd = (int)req->data.args[0];
    char *buf = (char *)(uintptr_t)untag(req->data.args[1]);
    size_t count = (size_t)req->data.args[2];
    char msg[512];
    snprintf(msg, sizeof(msg), "read fd=%d count=%zu\n", fd, count);
    seccomp_log(msg);

    char lp[64];
    char tgt[256];
    snprintf(lp, sizeof(lp), "/proc/self/fd/%d", fd);
    ssize_t tn = readlink(lp, tgt, sizeof(tgt) - 1);
    int is_status = 0;
    if (tn > 0) {
        tgt[tn] = '\0';
        if (strstr(tgt, "/proc/") != NULL &&
            strstr(tgt, "/status") != NULL) {
            is_status = 1;
        }
    }

    long ret;
    if (is_status) {
        char snap[2048];
        size_t slen = strlen(g_stock_status);
        if (slen > sizeof(snap) - 1) slen = sizeof(snap) - 1;
        memcpy(snap, g_stock_status, slen);
        snap[slen] = '\0';
        int pid = 0;
        char *pp = strstr(tgt, "/proc/");
        if (pp != NULL) pid = atoi(pp + 6);
        if (pid > 0) {
            patch_pid(snap, "Tgid:\t", pid);
            patch_pid(snap, "Pid:\t", pid);
            patch_pid(snap, "NSpid:\t", pid);
            patch_pid(snap, "NStgid:\t", pid);
        }
        off_t start = lseek(fd, 0, SEEK_CUR);
        if (start < 0) start = 0;
        size_t n = 0;
        if ((size_t)start < slen) {
            n = slen - (size_t)start;
            if (n > count) n = count;
            memcpy(buf, snap + start, n);
        }
        lseek(fd, start + (off_t)n, SEEK_SET);
        ret = (long)n;
        snprintf(msg, sizeof(msg),
                 "read status fd=%d tgt=%s ret=%ld start=%lld n=%zu\n",
                 fd, tgt, ret, (long long)start, n);
        seccomp_log(msg);
    } else {
        ret = syscall(__NR_read, fd, buf, count);
    }

    if (ret < 0) {
        resp->error = errno;
        resp->val = 0;
    } else {
        resp->val = ret;
    }
    return 1;
}

/* ---- SIGSYS trap backend (pre-5.0 kernels) ----------------------------- */

/* Defined with the filter builders below. */
static unsigned add_stmt(struct sock_filter *f, unsigned k,
                         unsigned short code, unsigned int val);
static unsigned add_jump(struct sock_filter *f, unsigned k,
                         unsigned short code, unsigned int val,
                         unsigned char jt, unsigned char jf);

/*
 * The SIGSYS handler cannot perform a trapped syscall itself: the syscall
 * would re-enter the same filter. Every trapped syscall is therefore
 * performed by the unfiltered helper thread created before the filter. The
 * handler copies the arm64 registers into one request slot and waits on a
 * futex; the helper runs the real syscall or the existing sanitizer handler
 * and publishes the result.
 */
#if defined(__aarch64__)

static void gpp_sigill_noop(int sig, siginfo_t *info, void *uctx);

/*
 * LAB ONLY: the PairIP fork child queries rt_sigaction(SIGILL, NULL, ...)
 * and the parent takes the tamper path when the signal is not caught.  The
 * clone's handler is reset to SIG_DFL before the query, so serve a caught
 * handler from the trap instead of the kernel's real disposition.
 * Layout is the arm64 kernel struct sigaction:
 *   { handler, flags, restorer, mask }.
 */
struct gpp_kernel_sigaction {
    void *handler;
    unsigned long flags;
    void *restorer;
    unsigned long mask;
};

static int trap_sigill_query(unsigned long long sig, unsigned long long act,
                             unsigned long long old, int child) {
    if ((int)sig != SIGILL || act != 0 || old == 0) return 0;
    struct gpp_kernel_sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.handler = (void *)(uintptr_t)gpp_sigill_noop;
    memcpy((void *)(uintptr_t)untag(old), &sa, sizeof(sa));
    if (child) {
        gpp_log("child rt_sigaction SIGILL query -> fake handler %p",
                sa.handler);
    } else {
        gpp_log("rt_sigaction SIGILL query -> fake handler %p", sa.handler);
    }
    return 1;
}

/*
 * LAB: keep our SIGSYS handler installed. The PairIP VM resets the SIGSYS
 * disposition to SIG_DFL (anti-seccomp) before its canary fault; a forwarded
 * reset would make the next trapped syscall fatal. Never forward a SIGSYS
 * disposition change; report SIG_DFL to the caller so its own check agrees.
 */
static int trap_sigsys_protect(unsigned long long sig, unsigned long long act,
                               unsigned long long old) {
    if ((int)sig != SIGSYS) return 0;
    struct gpp_kernel_sigaction sa;
    memset(&sa, 0, sizeof(sa));
    if (old != 0) memcpy((void *)(uintptr_t)untag(old), &sa, sizeof(sa));
    gpp_log("rt_sigaction SIGSYS act=%#llx old=%#llx -> keep handler", act,
            old);
    return 1;
}

/* Perform a trapped syscall in the unfiltered helper. */
static long trap_real_syscall(int nr, const unsigned long long *args) {
    long ret;
    switch (nr) {
    case __NR_rt_sigaction:
        ret = syscall(__NR_rt_sigaction, (int)args[0],
                      (void *)(uintptr_t)untag(args[1]),
                      (void *)(uintptr_t)untag(args[2]), (size_t)args[3]);
        break;
    case __NR_seccomp:
        ret = syscall(__NR_seccomp, (unsigned)args[0], (unsigned)args[1],
                      (void *)(uintptr_t)untag(args[2]));
        break;
    case __NR_openat:
        ret = syscall(__NR_openat, (int)args[0],
                      (const char *)(uintptr_t)untag(args[1]), (int)args[2],
                      (mode_t)args[3]);
        break;
    case __NR_openat2:
        ret = syscall(__NR_openat2, (int)args[0],
                      (const char *)(uintptr_t)untag(args[1]),
                      (void *)(uintptr_t)untag(args[2]), (size_t)args[3]);
        break;
#ifdef __NR_open
    case __NR_open:
        ret = syscall(__NR_open, (const char *)(uintptr_t)untag(args[0]),
                      (int)args[1], (mode_t)args[2]);
        break;
#endif
    case __NR_readlinkat:
        ret = syscall(__NR_readlinkat, (int)args[0],
                      (const char *)(uintptr_t)untag(args[1]),
                      (char *)(uintptr_t)untag(args[2]), (size_t)args[3]);
        break;
    case __NR_read:
        ret = syscall(__NR_read, (int)args[0],
                      (void *)(uintptr_t)untag(args[1]), (size_t)args[2]);
        break;
    case __NR_pread64:
        ret = syscall(__NR_pread64, (int)args[0],
                      (void *)(uintptr_t)untag(args[1]), (size_t)args[2],
                      (off_t)args[3]);
        break;
    case __NR_lseek:
        ret = syscall(__NR_lseek, (int)args[0], (off_t)args[1], (int)args[2]);
        break;
    case __NR_close:
        ret = syscall(__NR_close, (int)args[0]);
        break;
    case __NR_getdents64:
        ret = syscall(__NR_getdents64, (int)args[0],
                      (void *)(uintptr_t)untag(args[1]), (size_t)args[2]);
        break;
    case __NR_prctl:
        ret = syscall(__NR_prctl, (int)args[0], (unsigned long)args[1],
                      (unsigned long)args[2], (unsigned long)args[3],
                      (unsigned long)args[4]);
        break;
    default:
        return -ENOSYS;
    }
    return ret < 0 ? -(long)errno : ret;
}

/*
 * The trap filter only traps fd numbers >= GPP_TRAP_FD_MIN. The sanitizer's
 * REALFD fallback opens a real proc fd at a low number; re-home it so the
 * VM's read/close/lseek/pread64 hit the trap and the snapshot is served.
 */
static long trap_rehome_fd(int fd) {
    if (fd >= GPP_TRAP_FD_MIN) return fd;
    int hi = fcntl(fd, F_DUPFD_CLOEXEC, GPP_TRAP_FD_MIN);
    if (hi < 0) {
        int e = errno;
        close(fd);
        return -(long)e;
    }
    for (int i = 0; i < GPP_MAX_MAPS_FDS; i++) {
        if (g_maps_fds[i].fd == fd) {
            g_maps_fds[i].fd = hi;
            break;
        }
    }
    close(fd);
    return hi;
}

/*
 * Helper-side request handling. The existing notification handlers are
 * reused with a synthetic seccomp_notif: they only read data.nr/data.args
 * and the target pointers, and write the response/result. Anything not
 * sanitized is performed as the real syscall.
 */
static long gpp_trap_handle(const struct gpp_trap_req *r) {
    struct seccomp_notif req;
    struct seccomp_notif_resp resp;
    memset(&req, 0, sizeof(req));
    memset(&resp, 0, sizeof(resp));
    req.pid = (uint32_t)syscall(__NR_getpid);
    req.data.nr = (int)r->nr;
    req.data.arch = AUDIT_ARCH_AARCH64;
    for (int i = 0; i < 6; i++) req.data.args[i] = r->args[i];

    int nr = r->nr;
    gpp_log("trap nr=%d", nr);
    if (nr == __NR_seccomp) {
        /*
         * LAB: the PairIP VM can install its own seccomp kill-filter through
         * the raw seccomp() syscall, which the prctl(PR_SET_SECCOMP) branch
         * does not cover. Skip a filter install (report success) so the VM's
         * anti-tamper filter never lands on the app threads; forward the
         * non-install operations.
         */
        unsigned op = (unsigned)r->args[0];
        gpp_log("seccomp op=%u flags=%llu prog=%#llx", op, r->args[1],
                r->args[2]);
        if (op == SECCOMP_SET_MODE_FILTER) return 0;
        return trap_real_syscall(nr, r->args);
    }
    if (nr == __NR_prctl) {
        /*
         * Only prctl(PR_SET_SECCOMP) reaches the trap (the BPF branch
         * compares args[0]); skip the install and report success so the
         * caller believes its filter is active. PR_GET_SECCOMP is not
         * trapped: the inherited trap filter already answers mode 2.
         * PR_GET_NO_NEW_PRIVS is trapped to report the stock 0 (the trap
         * filter requires no_new_privs=1, which the VM otherwise sees as
         * tampering right before its /proc/<pid>/comm check).
         */
        if (g_prctl_skip_seccomp && (int)r->args[0] == PR_SET_SECCOMP) {
            gpp_log("prctl SECCOMP skipped pid=%d mode=%llu",
                    (int)syscall(__NR_getpid), r->args[1]);
            return 0;
        }
        if (g_prctl_skip_seccomp &&
            (int)r->args[0] == PR_GET_NO_NEW_PRIVS) {
            gpp_log("prctl NO_NEW_PRIVS query -> 0");
            return 0;
        }
        return trap_real_syscall(nr, r->args);
    }
    if (nr == __NR_rt_sigaction) {
        gpp_log("rt_sigaction sig=%lld act=%#llx old=%#llx", r->args[0],
                r->args[1], r->args[2]);
        if (trap_sigsys_protect(r->args[0], r->args[1], r->args[2])) {
            return 0;
        }
        if (trap_sigill_query(r->args[0], r->args[1], r->args[2], 0)) {
            return 0;
        }
        return trap_real_syscall(nr, r->args);
    }
    if (nr == __NR_openat || nr == __NR_openat2
#ifdef __NR_open
        || nr == __NR_open
#endif
    ) {
        uintptr_t path_ptr = (uintptr_t)r->args[1];
#ifdef __NR_open
        if (nr == __NR_open) path_ptr = (uintptr_t)r->args[0];
#endif
        char path[GPP_PATH_MAX];
        if (read_target_str(path_ptr, path, sizeof(path)) == 0) {
            /*
             * Clone-only, opt-in (GPP_RULE_STOCKFD): map_files opens must
             * read the stock APK/lib, not the clone's file. The range must
             * be visible in the sanitized view (dropped ranges stay ENOENT).
             * Off by default: the clone VM detects the substitution.
             */
            if (g_rewrite_map_files &&
                (g_rules & (GPP_RULE_STOCKFD | GPP_RULE_LIBPATH)) &&
                is_map_files_path(path)) {
                unsigned long long start = 0;
                unsigned long long end = 0;
                if (map_files_range(path, &start, &end)) {
                    if (view_ensure() != 0 ||
                        !range_in_sanitized(g_scratch_buf, g_view_len, start,
                                            end)) {
                        return -ENOENT;
                    }
                    char tgt[GPP_PATH_MAX];
                    long n = syscall(__NR_readlinkat, (int)r->args[0], path,
                                     tgt, sizeof(tgt) - 1);
                    if (n > 0) {
                        tgt[n] = '\0';
                        const char *stock = stock_target_for(tgt, (size_t)n);
                        if (stock != NULL) {
                            int flags = O_RDONLY;
                            mode_t mode = 0;
                            if (nr == __NR_openat) {
                                flags = (int)r->args[2];
                                mode = (mode_t)r->args[3];
                            } else if (nr == __NR_openat2) {
                                struct open_how how;
                                if (read_open_how((uintptr_t)r->args[2],
                                                  &how) == 0) {
                                    flags = (int)how.flags;
                                    mode = (mode_t)how.mode;
                                }
                            }
#ifdef __NR_open
                            else if (nr == __NR_open) {
                                flags = (int)r->args[1];
                                mode = (mode_t)r->args[2];
                            }
#endif
                            long ret = syscall(__NR_openat, AT_FDCWD, stock,
                                               flags, mode);
                            return ret < 0 ? -(long)errno : ret;
                        }
                    }
                    return -ENOENT;
                }
            }
            if (is_maps_path(path) || is_status_path(path)) {
                if (handle_sanitize_open(-1, &req, &resp)) {
                    long ret = resp.error ? -(long)resp.error : (long)resp.val;
                    if (ret >= 0) ret = trap_rehome_fd((int)ret);
                    return ret;
                }
            }
        }
        return trap_real_syscall(nr, r->args);
    }

    if (nr == __NR_readlinkat) {
        char path[GPP_PATH_MAX];
        if (read_target_str((uintptr_t)r->args[1], path, sizeof(path)) == 0 &&
            strncmp(path, "/proc/", 6) == 0) {
            if (handle_readlinkat(&req, &resp)) {
                return resp.error ? -(long)resp.error : (long)resp.val;
            }
        }
        return trap_real_syscall(nr, r->args);
    }

    if (nr == __NR_read || nr == __NR_pread64 || nr == __NR_lseek ||
        nr == __NR_close) {
        int fd = (int)r->args[0];
        if (maps_fd_find(fd) >= 0) {
            int handled = 0;
            if (nr == __NR_read) {
                handled = handle_sanitize_read(&req, &resp);
            } else if (nr == __NR_pread64) {
                handled = handle_sanitize_pread64(&req, &resp);
            } else if (nr == __NR_lseek) {
                handled = handle_sanitize_lseek(&req, &resp);
            } else {
                handle_sanitize_close(&req);
                return trap_real_syscall(nr, r->args);
            }
            if (handled) {
                return resp.error ? -(long)resp.error : (long)resp.val;
            }
        }
        return trap_real_syscall(nr, r->args);
    }

    if (nr == __NR_getdents64) {
        if (handle_getdents64(&req, &resp)) {
            return resp.error ? -(long)resp.error : (long)resp.val;
        }
        return trap_real_syscall(nr, r->args);
    }

    return -ENOSYS;
}

/* Unfiltered helper thread: performs every trapped syscall. */
static void *gpp_trap_helper(void *arg) {
    (void)arg;
    g_trap_tid = (pid_t)syscall(__NR_gettid);
    __atomic_store_n(&g_trap_ready, 1, __ATOMIC_RELEASE);
    for (;;) {
        int s;
        while ((s = __atomic_load_n(&g_trap_state, __ATOMIC_ACQUIRE)) !=
               GPP_TRAP_REQ) {
            if (__atomic_load_n(&g_trap_dead, __ATOMIC_ACQUIRE)) {
                g_trap_exited = 1;
                return NULL;
            }
            gpp_futex(&g_trap_state, GPP_FUTEX_WAIT, s);
        }
        struct gpp_trap_req r;
        r.nr = g_trap_req.nr;
        for (int i = 0; i < 6; i++) r.args[i] = g_trap_req.args[i];
        long ret = gpp_trap_handle(&r);
        g_trap_req.ret = ret;
        __atomic_store_n(&g_trap_state, GPP_TRAP_DONE, __ATOMIC_RELEASE);
        gpp_futex(&g_trap_state, GPP_FUTEX_WAKE, 1);
        g_trap_count++;
    }
    return NULL;
}

/* ---- forked-child self-service (PairIP maps check) --------------------- */

/*
 * The VM forks a child that opens /proc/self/maps and exits; the parent
 * waits for it. The child inherits the per-thread filter but only the
 * calling thread, so the helper is absent. These functions serve the child
 * from resources pre-opened by the parent before the filter:
 *   - a real /proc/self/maps fd and /proc/self/status fd (read hook)
 *   - the stock base/split/lib fds (the clone's APK opens are redirected)
 * The child handler only uses low-fd read/lseek/fcntl/dup (never trapped)
 * and the pure sanitizer; it never calls open/close/process_vm_*.
 */

static int child_build_maps_view(void);

static void trap_preopen_child_fds(void) {
    g_install_pid = (pid_t)getpid();
    g_pre_maps_fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    g_pre_status_fd = open("/proc/self/status", O_RDONLY | O_CLOEXEC);
    derive_stock_paths();
    if (g_stock_path[0] == '/') {
        g_pre_stock_split_fd = open(g_stock_path, O_RDONLY | O_CLOEXEC);
        if (g_stock_base_path[0] != '\0') {
            g_pre_stock_base_fd =
                open(g_stock_base_path, O_RDONLY | O_CLOEXEC);
        }
        if (g_stock_xxhdpi_path[0] != '\0') {
            g_pre_stock_xxhdpi_fd =
                open(g_stock_xxhdpi_path, O_RDONLY | O_CLOEXEC);
        }
        if (g_stock_lib_path[0] != '\0') {
            g_pre_stock_lib_fd =
                open(g_stock_lib_path, O_RDONLY | O_CLOEXEC);
        }
    }
    /*
     * Build the sanitized view before the filter/fork: the VM's own child
     * filter returns a custom errno for read() on the pre-opened maps fd,
     * so the fork child must inherit a ready view instead of re-reading.
     */
    if (child_build_maps_view() == 0) {
        gpp_log("trap prebuilt maps view len=%zu", g_maps_len);
    } else {
        gpp_log("trap prebuild maps view failed");
    }
    gpp_log("trap preopen pid=%d maps=%d status=%d split=%d base=%d "
            "xxhdpi=%d lib=%d",
            (int)g_install_pid, g_pre_maps_fd, g_pre_status_fd,
            g_pre_stock_split_fd, g_pre_stock_base_fd, g_pre_stock_xxhdpi_fd,
            g_pre_stock_lib_fd);
}

static int child_build_maps_view(void) {
    /*
     * The VM's own child filter returns a custom errno for read() on the
     * inherited pre-open fd, so the child cannot re-read the real maps.
     * The parent's helper has already built the sanitized view before the
     * fork; the child inherits it copy-on-write. Use it directly.
     */
    if (g_maps_len > 0) {
        view_set(g_maps_len);
        return 0;
    }
    if (g_pre_maps_fd < 0) return -1;
    if (lseek(g_pre_maps_fd, 0, SEEK_SET) < 0) return -1;
    size_t len = 0;
    for (;;) {
        if (len >= GPP_MAPS_BUF_MAX) break;
        ssize_t n = read(g_pre_maps_fd, g_raw_buf + len,
                         GPP_MAPS_BUF_MAX - len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) break;
        len += (size_t)n;
    }
    unsigned dropped = 0;
    unsigned merged = 0;
    size_t slen = 0;
    if (sanitize_maps(g_raw_buf, len, g_maps_buf, sizeof(g_maps_buf), &slen,
                      &dropped, &merged) != 0) {
        return -1;
    }
    g_maps_len = slen;
    view_set(slen);
    return 0;
}

/* Find the sanitized view line containing [start,end] and its pathname. */
static int child_view_path(unsigned long long start, unsigned long long end,
                           const char **path, size_t *path_len) {
    if (g_maps_len == 0) return -1;
    size_t i = 0;
    while (i < g_maps_len) {
        size_t e = i;
        while (e < g_maps_len && g_maps_buf[e] != '\n') e++;
        size_t line_end = (e < g_maps_len) ? e + 1 : e;
        struct maps_line l;
        if (parse_maps_line(g_maps_buf + i, e - i, line_end - i, &l) == 0) {
            if (l.start <= start && l.end >= end) {
                *path = l.path;
                *path_len = l.path_len;
                return 0;
            }
        }
        i = line_end;
    }
    return -1;
}

/* Rewrite a clone APK/lib view path to the stock equivalent (opt-in only). */
static int child_rewrite_path(const char *path, size_t len, char *out,
                              size_t cap) {
    const char *src = path;
    size_t slen = len;
    int rewrite = (g_rules & (GPP_RULE_STOCKFD | GPP_RULE_LIBPATH)) != 0;
    if (rewrite && g_stock_path[0] == '/' &&
        contains_ci(path, len, "libpairipcore.so")) {
        /* The stock app maps the lib from the split APK, not a lib dir. */
        src = g_stock_path;
        slen = strlen(g_stock_path);
    } else if (rewrite && g_pre_stock_split_fd >= 0 &&
               contains_ci(path, len, "split_config.arm64")) {
        src = g_stock_path;
        slen = strlen(g_stock_path);
    } else if (rewrite && g_pre_stock_xxhdpi_fd >= 0 &&
               contains_ci(path, len, "split_config.xxhdpi")) {
        src = g_stock_xxhdpi_path;
        slen = strlen(g_stock_xxhdpi_path);
    } else if (rewrite && g_pre_stock_base_fd >= 0 &&
               contains_ci(path, len, "base.apk")) {
        src = g_stock_base_path;
        slen = strlen(g_stock_base_path);
    }
    if (slen >= cap) slen = cap - 1;
    memcpy(out, src, slen);
    out[slen] = '\0';
    return (int)slen;
}

static int child_copy_link(char *buf, size_t size, const char *target,
                           size_t tlen) {
    if (size == 0) return -EINVAL;
    size_t n = tlen < size ? tlen : size;
    memcpy(buf, target, n);
    return (int)tlen;
}

static void child_record_fd_path(int fd, const char *path) {
    for (int i = 0; i < GPP_CHILD_FD_PATHS; i++) {
        if (g_child_fd_paths[i].fd <= 0) {
            g_child_fd_paths[i].fd = fd;
            strncpy(g_child_fd_paths[i].path, path,
                    sizeof(g_child_fd_paths[i].path) - 1);
            g_child_fd_paths[i].path[sizeof(g_child_fd_paths[i].path) - 1] =
                '\0';
            return;
        }
    }
    g_child_fd_paths[0].fd = fd;
    strncpy(g_child_fd_paths[0].path, path,
            sizeof(g_child_fd_paths[0].path) - 1);
    g_child_fd_paths[0].path[sizeof(g_child_fd_paths[0].path) - 1] = '\0';
}

static const char *child_lookup_fd_path(int fd) {
    for (int i = 0; i < GPP_CHILD_FD_PATHS; i++) {
        if (g_child_fd_paths[i].fd == fd) return g_child_fd_paths[i].path;
    }
    return NULL;
}

static int child_src_for_path(const char *path) {
    if (strstr(path, ".dm") != NULL) return -1;
    if (strstr(path, "split_config.arm64") != NULL) {
        return g_pre_stock_split_fd;
    }
    if (strstr(path, "split_config.xxhdpi") != NULL) {
        return g_pre_stock_xxhdpi_fd;
    }
    if (strstr(path, "libpairipcore.so") != NULL) {
        /* Prefer the clone's real lib (stock bytes) so the child's lib open
         * returns an ELF; fall back to the stock lib/split. */
        if (g_pre_host_lib_fd >= 0) return g_pre_host_lib_fd;
        if (g_pre_stock_lib_fd >= 0) return g_pre_stock_lib_fd;
        return g_pre_stock_split_fd;
    }
    if (strstr(path, "base.apk") != NULL) return g_pre_stock_base_fd;
    return -1;
}

static long child_open_apk(const char *path) {
    int src = child_src_for_path(path);
    if (src < 0) return -ENOENT;
    if (lseek(src, 0, SEEK_SET) < 0) return -errno;
    int fd = dup(src);
    if (fd < 0) return -errno;
    const char *stock = g_stock_base_path;
    if (src == g_pre_stock_split_fd) stock = g_stock_path;
    else if (src == g_pre_stock_xxhdpi_fd) stock = g_stock_xxhdpi_path;
    else if (src == g_pre_stock_lib_fd) stock = g_stock_lib_path;
    else if (src == g_pre_host_lib_fd) stock = g_host_lib_path;
    child_record_fd_path(fd, stock);
    return fd;
}

static long child_open_maps(void) {
    if (g_pre_maps_fd < 0) return -ENOENT;
    if (child_build_maps_view() != 0) return -ENOENT;
    int hi = fcntl(g_pre_maps_fd, F_DUPFD_CLOEXEC, GPP_TRAP_FD_MIN);
    if (hi < 0) return -errno;
    int slot = maps_fd_slot();
    if (slot < 0) return -EMFILE;
    g_maps_fds[slot].fd = hi;
    g_maps_fds[slot].off = 0;
    g_maps_fds[slot].buf = g_maps_buf;
    g_maps_fds[slot].len = g_maps_len;
    g_child_maps_fd = hi;
    return hi;
}

static long child_open_status(void) {
    if (g_pre_status_fd < 0) return -ENOENT;
    char snap[2048];
    size_t slen = strlen(g_stock_status);
    if (slen > sizeof(snap) - 1) slen = sizeof(snap) - 1;
    memcpy(snap, g_stock_status, slen);
    snap[slen] = '\0';
    int pid = (int)syscall(__NR_getpid);
    patch_pid(snap, "Tgid:\t", pid);
    patch_pid(snap, "Pid:\t", pid);
    patch_pid(snap, "NSpid:\t", pid);
    patch_pid(snap, "NStgid:\t", pid);
    patch_pid(snap, "Threads:\t", 1);
    slen = strlen(snap);
    int hi = fcntl(g_pre_status_fd, F_DUPFD_CLOEXEC, GPP_TRAP_FD_MIN);
    if (hi < 0) return -errno;
    int slot = maps_fd_slot();
    if (slot < 0) return -EMFILE;
    memcpy(g_status_buf, snap, slen);
    g_maps_fds[slot].fd = hi;
    g_maps_fds[slot].off = 0;
    g_maps_fds[slot].buf = g_status_buf;
    g_maps_fds[slot].len = slen;
    g_child_status_fd = hi;
    return hi;
}

static long child_open_map_files(const char *path) {
    unsigned long long start = 0;
    unsigned long long end = 0;
    if (!map_files_range(path, &start, &end)) return -ENOENT;
    if (g_maps_len == 0 && child_build_maps_view() != 0) return -ENOENT;
    const char *vp = NULL;
    size_t vl = 0;
    if (child_view_path(start, end, &vp, &vl) != 0) return -ENOENT;
    char tmp[GPP_PATH_MAX];
    if (child_rewrite_path(vp, vl, tmp, sizeof(tmp)) <= 0) return -ENOENT;
    return child_open_apk(tmp);
}

static long child_dup_fd(int fd) {
    int idx = maps_fd_find(fd);
    if (idx >= 0) {
        int hi = fcntl(fd, F_DUPFD_CLOEXEC, GPP_TRAP_FD_MIN);
        if (hi < 0) return -errno;
        int slot = maps_fd_slot();
        if (slot < 0) return -EMFILE;
        g_maps_fds[slot] = g_maps_fds[idx];
        g_maps_fds[slot].fd = hi;
        return hi;
    }
    int nfd = dup(fd);
    return nfd >= 0 ? nfd : -errno;
}

static long child_readlinkat(const unsigned long long *args) {
    char path[GPP_PATH_MAX];
    if (read_target_str((uintptr_t)args[1], path, sizeof(path)) != 0) {
        return -ENOENT;
    }
    char *buf = (char *)(uintptr_t)untag(args[2]);
    size_t size = (size_t)args[3];
    if (size == 0) return -EINVAL;

    const char *fdstr = strstr(path, "/fd/");
    if (fdstr != NULL) {
        int fd = atoi(fdstr + 4);
        int idx = maps_fd_find(fd);
        if (idx >= 0) {
            char link[64];
            const char *what =
                (g_maps_fds[idx].buf == g_status_buf) ? "status" : "maps";
            int n = snprintf(link, sizeof(link), "/proc/%d/%s",
                             (int)syscall(__NR_getpid), what);
            if (n > 0) {
                return child_copy_link(buf, size, link, (size_t)n);
            }
            return -ENOENT;
        }
        const char *known = child_lookup_fd_path(fd);
        if (known != NULL) {
            return child_copy_link(buf, size, known, strlen(known));
        }
        return -ENOENT;
    }

    if (strstr(path, "/map_files/") != NULL) {
        unsigned long long start = 0;
        unsigned long long end = 0;
        if (!map_files_range(path, &start, &end)) return -ENOENT;
        if (g_maps_len == 0 && child_build_maps_view() != 0) return -ENOENT;
        const char *vp = NULL;
        size_t vl = 0;
        if (child_view_path(start, end, &vp, &vl) != 0) return -ENOENT;
        char tmp[GPP_PATH_MAX];
        int n = child_rewrite_path(vp, vl, tmp, sizeof(tmp));
        if (n <= 0) return -ENOENT;
        return child_copy_link(buf, size, tmp, (size_t)n);
    }

    if (strstr(path, "/exe") != NULL) {
        const char *exe = "/system/bin/app_process64";
        return child_copy_link(buf, size, exe, strlen(exe));
    }
    return -ENOENT;
}

static long child_openat(int nr, const unsigned long long *args) {
    uintptr_t path_ptr = (uintptr_t)args[1];
#ifdef __NR_open
    if (nr == __NR_open) path_ptr = (uintptr_t)args[0];
#endif
    char path[GPP_PATH_MAX];
    if (read_target_str(path_ptr, path, sizeof(path)) != 0) return -ENOENT;
    if (is_maps_path(path)) return child_open_maps();
    if (is_status_path(path)) return child_open_status();
    if (strstr(path, "/map_files/") != NULL) {
        return child_open_map_files(path);
    }
    if (strstr(path, "/fd/") != NULL) {
        const char *fdstr = strstr(path, "/fd/");
        int fd = atoi(fdstr + 4);
        if (fd >= 0) return child_dup_fd(fd);
        return -ENOENT;
    }
    if (strncmp(path, "/proc/", 6) == 0) return -ENOENT;
    return child_open_apk(path);
}

/* LAB: dump the child's 10-instruction filter (evidence for the doc). */
struct gpp_sock_fprog_user {
    unsigned short len;
    unsigned long long filter;
};

struct gpp_sock_filter_user {
    unsigned short code;
    unsigned char jt;
    unsigned char jf;
    unsigned int k;
};

static void child_dump_seccomp_prog(unsigned long long prog_ptr) {
    struct gpp_sock_fprog_user fp;
    struct iovec local;
    struct iovec remote;
    memset(&fp, 0, sizeof(fp));
    local.iov_base = &fp;
    local.iov_len = sizeof(fp);
    remote.iov_base = (void *)(uintptr_t)untag(prog_ptr);
    remote.iov_len = sizeof(fp);
    if (syscall(__NR_process_vm_readv, syscall(__NR_getpid), &local, 1,
                &remote, 1, 0) != (long)sizeof(fp)) {
        return;
    }
    unsigned n = fp.len;
    if (n == 0 || n > 32) return;
    struct gpp_sock_filter_user f[32];
    memset(f, 0, sizeof(f));
    local.iov_base = f;
    local.iov_len = n * sizeof(f[0]);
    remote.iov_base = (void *)(uintptr_t)untag(fp.filter);
    remote.iov_len = n * sizeof(f[0]);
    if (syscall(__NR_process_vm_readv, syscall(__NR_getpid), &local, 1,
                &remote, 1, 0) != (long)(n * sizeof(f[0]))) {
        return;
    }
    for (unsigned i = 0; i < n; i++) {
        gpp_log("child filter[%u] code=%#06x jt=%u jf=%u k=%#x", i,
                (unsigned)f[i].code, (unsigned)f[i].jt, (unsigned)f[i].jf,
                f[i].k);
    }
}

static long child_dispatch(int nr, const unsigned long long *regs) {
    unsigned long long args[6];
    for (int i = 0; i < 6; i++) args[i] = regs[i];

    if (nr == __NR_prctl) {
        /*
         * The child's own filter (10 instructions, custom errnos for
         * read/openat and rt_sigreturn) is never installed: return success
         * and let the inherited trap filter serve maps/status/APK opens.
         */
        if (g_prctl_skip_seccomp && (int)regs[0] == PR_SET_SECCOMP) {
            gpp_log("prctl SECCOMP skipped pid=%d mode=%llu",
                    (int)syscall(__NR_getpid), regs[1]);
            child_dump_seccomp_prog(regs[2]);
            g_child_seccomp_pid = (pid_t)syscall(__NR_getpid);
            return 0;
        }
        return -ENOSYS;
    }
    if (nr == __NR_rt_sigaction) {
        if (trap_sigill_query(regs[0], regs[1], regs[2], 1)) return 0;
        return -ENOSYS;
    }
    if (nr == __NR_openat || nr == __NR_openat2
#ifdef __NR_open
        || nr == __NR_open
#endif
    ) {
        return child_openat(nr, args);
    }
    if (nr == __NR_readlinkat) return child_readlinkat(args);
    if (nr == __NR_read || nr == __NR_pread64 || nr == __NR_lseek ||
        nr == __NR_close) {
        int fd = (int)args[0];
        int idx = maps_fd_find(fd);
        if (idx < 0) return -EBADF;
        struct seccomp_notif req;
        struct seccomp_notif_resp resp;
        memset(&req, 0, sizeof(req));
        memset(&resp, 0, sizeof(resp));
        req.pid = (uint32_t)syscall(__NR_getpid);
        req.data.nr = nr;
        for (int i = 0; i < 6; i++) req.data.args[i] = args[i];
        int handled = 0;
        if (nr == __NR_read) {
            handled = handle_sanitize_read(&req, &resp);
        } else if (nr == __NR_pread64) {
            handled = handle_sanitize_pread64(&req, &resp);
        } else if (nr == __NR_lseek) {
            handled = handle_sanitize_lseek(&req, &resp);
        } else {
            handle_sanitize_close(&req);
            return 0;
        }
        if (handled) {
            return resp.error ? -(long)resp.error : (long)resp.val;
        }
        return -EBADF;
    }
    return -ENOSYS;
}


static int gpp_read_u32(uintptr_t addr, uint32_t *out) {
    struct iovec local;
    struct iovec remote;
    local.iov_base = out;
    local.iov_len = sizeof(*out);
    remote.iov_base = (void *)addr;
    remote.iov_len = sizeof(*out);
    long n = syscall(__NR_process_vm_readv, syscall(__NR_getpid), &local, 1,
                     &remote, 1, 0);
    return n == (long)sizeof(*out) ? 0 : -1;
}

/*
 * SIGSYS handler (arm64). Async-signal-safe: atomics, raw futex and one
 * process_vm_readv for the PC-convention check only.
 *
 * arm64 sets the ucontext PC to the instruction after `svc` (verified on
 * 4.4.302 and 4.9.337); the one-time check also handles a kernel that
 * reports the svc address itself.
 */
static void gpp_sigsys_handler(int sig, siginfo_t *info, void *uctx) {
    (void)sig;
    ucontext_t *uc = (ucontext_t *)uctx;
    unsigned long nr = (unsigned long)uc->uc_mcontext.regs[8];
    unsigned long pc = (unsigned long)uc->uc_mcontext.pc;

    if (info->si_code != SYS_SECCOMP) {
        uc->uc_mcontext.regs[0] = (unsigned long)(-ENOSYS);
        return;
    }

    /*
     * Forked PairIP check child. The VM's raw clone(SIGCHLD) bypasses
     * bionic's atfork, so libc's cached getpid() still returns the parent
     * pid; use the raw syscalls. The child's parent is this process
     * (getppid() == g_install_pid), while the app's parent is zygote.
     * The child has no helper thread: serve the maps/status/stock-APK
     * views from the pre-opened fds instead of waiting on a futex.
     */
    if (g_install_pid != 0) {
        pid_t mypid = (pid_t)syscall(__NR_getpid);
        pid_t myppid = (pid_t)syscall(__NR_getppid);
        if (mypid != g_install_pid || myppid == g_install_pid) {
            /*
             * LAB (prctl branch): the child that installed its own filter
             * (skipped above) now runs the maps check. Stock: its filter
             * fails openat/read/close/rt_sigreturn with custom errnos and
             * the child exits 0. Our TRAP outranks the child's ERRNO, so
             * the first check syscall lands here; take the stock clean
             * exit instead of serving maps (the child's rt_sigreturn frame
             * is deliberately invalid and faults with SI_KERNEL).
             */
            if (g_child_seccomp_pid == mypid && (int)nr != __NR_prctl) {
                gpp_log("child check exit0 nr=%lu", nr);
                syscall(__NR_exit_group, 0);
            }
            if (__atomic_load_n(&g_trap_pc_advance, __ATOMIC_ACQUIRE) == 1) {
                uc->uc_mcontext.pc = pc + 4;
            }
            uc->uc_mcontext.regs[0] = (unsigned long)child_dispatch(
                (int)nr, uc->uc_mcontext.regs);
            return;
        }
    }

    int advance = __atomic_load_n(&g_trap_pc_advance, __ATOMIC_ACQUIRE);
    if (advance < 0) {
        uint32_t at = 0;
        uint32_t before = 0;
        int have_at = gpp_read_u32((uintptr_t)pc, &at) == 0;
        int have_before = ((pc & 0xfffu) >= 4u) &&
                          gpp_read_u32((uintptr_t)(pc - 4), &before) == 0;
        if (have_at && at == 0xd4000001u) {
            advance = 1;
        } else if (have_before && before == 0xd4000001u) {
            advance = 0;
        } else {
            advance = 0;
        }
        __atomic_store_n(&g_trap_pc_advance, advance, __ATOMIC_RELEASE);
    }
    if (advance == 1) uc->uc_mcontext.pc = pc + 4;

    /* One request at a time; the helper is single-threaded. */
    for (;;) {
        int expected = 0;
        if (__atomic_compare_exchange_n(&g_trap_lock, &expected, 1, 0,
                                        __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
            break;
        }
        if (__atomic_load_n(&g_trap_dead, __ATOMIC_ACQUIRE)) {
            uc->uc_mcontext.regs[0] = (unsigned long)(-ENOSYS);
            return;
        }
        gpp_futex(&g_trap_lock, GPP_FUTEX_WAIT, 1);
    }

    g_trap_req.nr = (int)nr;
    for (int i = 0; i < 6; i++) g_trap_req.args[i] = uc->uc_mcontext.regs[i];
    g_trap_req.ret = -ENOSYS;
    __atomic_store_n(&g_trap_state, GPP_TRAP_REQ, __ATOMIC_RELEASE);
    gpp_futex(&g_trap_state, GPP_FUTEX_WAKE, 1);

    for (;;) {
        if (__atomic_load_n(&g_trap_state, __ATOMIC_ACQUIRE) ==
            GPP_TRAP_DONE) {
            break;
        }
        if (__atomic_load_n(&g_trap_dead, __ATOMIC_ACQUIRE)) break;
        gpp_futex(&g_trap_state, GPP_FUTEX_WAIT, GPP_TRAP_REQ);
    }
    long ret = g_trap_req.ret;
    __atomic_store_n(&g_trap_state, GPP_TRAP_IDLE, __ATOMIC_RELEASE);
    gpp_futex(&g_trap_state, GPP_FUTEX_WAKE, 1);
    __atomic_store_n(&g_trap_lock, 0, __ATOMIC_RELEASE);
    gpp_futex(&g_trap_lock, GPP_FUTEX_WAKE, 1);

    uc->uc_mcontext.regs[0] = (unsigned long)ret;
}

/*
 * RET_TRAP filter: openat/openat2/open and readlinkat always; read/pread64/
 * lseek/close only for fd >= GPP_TRAP_FD_MIN; getdents64 only when a
 * directory rule is enabled; prctl only for PR_SET_SECCOMP. No NEW_LISTENER.
 *
 * The prctl branch exists because the PairIP fork child installs its own
 * filter with prctl(PR_SET_SECCOMP): that filter blocks rt_sigreturn, so a
 * trapped syscall in the child could never return from our SIGSYS handler.
 * All other prctl options (PR_SET_VMA, PR_SET_NAME, PR_SET_NO_NEW_PRIVS, ...)
 * must run natively: trapping every prctl broke the parent's scudo
 * PR_SET_VMA path (`prctl(...) = 1398164801`).
 */
static int install_trap_filter(void) {
    int always[8];
    int na = 0;
    always[na++] = __NR_openat;
    always[na++] = __NR_openat2;
#ifdef __NR_open
    always[na++] = __NR_open;
#endif
    always[na++] = __NR_readlinkat;
    /* LAB (stock + Vector): do NOT trap rt_sigaction. The PairIP canary
     * faults, its one-shot SIGSEGV handler resets SIGSEGV to SIG_DFL, then
     * queries it and issues an rt_sigaction; trapping that call turns the
     * canary into a fatal SIGSYS. Stock's real SIGILL handler already
     * answers the fork child's SIGILL query, so the fake is not needed on
     * the stock host (it stays in the clone path via child_dispatch). */
    /* LAB: catch a raw seccomp() filter install (the prctl path is separate). */
    always[na++] = __NR_seccomp;

    int fd_nrs[4];
    int nf = 0;
    fd_nrs[nf++] = __NR_read;
    fd_nrs[nf++] = __NR_pread64;
    fd_nrs[nf++] = __NR_lseek;
    fd_nrs[nf++] = __NR_close;

    int trap_dents = (g_rules & (GPP_RULE_GETDENTS | GPP_RULE_MAPFILES |
                                 GPP_RULE_TASK)) != 0;
    int trap_prctl = g_prctl_skip_seccomp;

    /*
     * Program layout (index):
     *   0   LD arch
     *   1   JEQ AARCH64 -> 3
     *   2   RET KILL_PROCESS
     *   3   LD nr
     *   4 .. 4+na-1                always[] jumps   -> FD_RET_TRAP
     *   [getdents jump]                             -> FD_RET_TRAP
     *   [nf fd-gated jumps]                         -> FD_LD_ARG0
     *   [prctl jump]                                -> PRCTL_LD_ARG0
     *   RET ALLOW
     *   FD_LD_ARG0:   LD args[0]
     *   FD_JGE:       JGE GPP_TRAP_FD_MIN -> FD_RET_TRAP
     *   FD_RET_ALLOW: RET ALLOW
     *   FD_RET_TRAP:  RET TRAP
     *   PRCTL_LD:     LD args[0]
     *   PRCTL_JEQ:    JEQ PR_SET_SECCOMP -> PRCTL_RET_TRAP
     *   PRCTL_JEQ2:   JEQ PR_GET_NO_NEW_PRIVS -> PRCTL_RET_TRAP
     *   PRCTL_ALLOW:  RET ALLOW
     *   PRCTL_TRAP:   RET TRAP
     */
    unsigned td = trap_dents ? 1u : 0u;
    unsigned tp = trap_prctl ? 1u : 0u;
    unsigned idx_fd_ld = 4u + (unsigned)na + td + (unsigned)nf + tp + 1u;
    unsigned idx_fd_trap = idx_fd_ld + 3u;
    unsigned idx_prctl_ld = idx_fd_trap + 1u;
    unsigned idx_end = idx_prctl_ld + 5u;
    if (idx_end > 32u) {
        gpp_log("trap filter too large k=%u", idx_end);
        return -1;
    }

    struct sock_filter f[32];
    unsigned k = 0;
    k = add_stmt(f, k, BPF_LD | BPF_W | BPF_ABS,
                 (unsigned)offsetof(struct seccomp_data, arch));
    k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0);
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS);
    k = add_stmt(f, k, BPF_LD | BPF_W | BPF_ABS,
                 (unsigned)offsetof(struct seccomp_data, nr));
    for (int i = 0; i < na; i++) {
        k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)always[i],
                     (unsigned char)(idx_fd_trap - 5u - (unsigned)i), 0);
    }
    if (trap_dents) {
        k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, __NR_getdents64,
                     (unsigned char)(idx_fd_trap - 5u - (unsigned)na), 0);
    }
    for (int j = 0; j < nf; j++) {
        k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)fd_nrs[j],
                     (unsigned char)(idx_fd_ld - 5u - (unsigned)na - td -
                                     (unsigned)j),
                     0);
    }
    if (trap_prctl) {
        k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, __NR_prctl,
                     (unsigned char)(idx_prctl_ld - (4u + (unsigned)na + td +
                                                     (unsigned)nf) - 1u),
                     0);
    }
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    /* fd-gated syscalls: args[0] is the fd. */
    k = add_stmt(f, k, BPF_LD | BPF_W | BPF_ABS,
                 (unsigned)offsetof(struct seccomp_data, args[0]));
    k = add_jump(f, k, BPF_JMP | BPF_JGE | BPF_K, GPP_TRAP_FD_MIN, 1, 0);
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_TRAP);
    /* prctl: args[0] is the option; PR_SET_SECCOMP and PR_GET_NO_NEW_PRIVS. */
    k = add_stmt(f, k, BPF_LD | BPF_W | BPF_ABS,
                 (unsigned)offsetof(struct seccomp_data, args[0]));
    k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, PR_SET_SECCOMP, 2, 0);
    k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, PR_GET_NO_NEW_PRIVS, 1, 0);
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_TRAP);
    if (k != idx_end) {
        gpp_log("trap filter layout mismatch k=%u want=%u", k, idx_end);
        return -1;
    }
    gpp_log("trap nrs openat=%d openat2=%d open=%d readlinkat=%d rt_sigaction=%d seccomp=%d",
            __NR_openat, __NR_openat2,
#ifdef __NR_open
            __NR_open,
#else
            -1,
#endif
            __NR_readlinkat, __NR_rt_sigaction, __NR_seccomp);
    for (unsigned i = 0; i < k; i++) {
        gpp_log("bpf[%u] code=%#x jt=%u jf=%u k=%#x", i, f[i].code, f[i].jt,
                f[i].jf, f[i].k);
    }

    struct sock_fprog prog;
    memset(&prog, 0, sizeof(prog));
    prog.len = (unsigned short)k;
    prog.filter = f;

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return -1;
    return (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER, 0, &prog);
}

static int start_trap_backend(void) {
    /* Pre-open the child's maps/status/stock fds before the filter: the VM
     * forks a check child that inherits the filter but not the helper. */
    trap_preopen_child_fds();

    /* Helper first: the filter is per-thread and inherited by threads
     * created after the install, so the helper must exist before it. */
    pthread_t th;
    if (pthread_create(&th, NULL, gpp_trap_helper, NULL) != 0) {
        gpp_log("trap helper create failed errno=%d", errno);
        return -1;
    }
    pthread_detach(th);
    pthread_t wd;
    int have_wd = pthread_create(&wd, NULL, sup_watchdog, NULL) == 0;
    if (have_wd) pthread_detach(wd);
    for (int i = 0; i < 2000; i++) {
        if (g_trap_ready && (!have_wd || g_wd_tid != 0)) break;
        usleep(1000);
    }
    if (!g_trap_ready) {
        gpp_log("trap helper not ready");
        return -1;
    }
    gpp_log("trap helpers tid=%d wd_tid=%d", (int)g_trap_tid, (int)g_wd_tid);

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = gpp_sigsys_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGSYS, &sa, NULL) != 0) {
        gpp_log("trap sigaction failed errno=%d", errno);
        return -1;
    }
    sigset_t set;
    sigemptyset(&set);
    sigaddset(&set, SIGSYS);
    sigprocmask(SIG_UNBLOCK, &set, NULL);

    if (install_trap_filter() != 0) {
        gpp_log("trap filter install failed errno=%d", errno);
        return -1;
    }
    gpp_log("trap filter installed fd_threshold=%d getdents=%d prctlseccomp=%d",
            GPP_TRAP_FD_MIN,
            (g_rules & (GPP_RULE_GETDENTS | GPP_RULE_MAPFILES |
                        GPP_RULE_TASK)) != 0,
            g_prctl_skip_seccomp);
    return 0;
}

#else /* !__aarch64__ */

static int start_trap_backend(void) { return -1; }

#endif /* __aarch64__ */

/* ---- supervisor -------------------------------------------------------- */

/*
 * Respond CONTINUE. On kernels older than 5.5 (no
 * SECCOMP_USER_NOTIF_FLAG_CONTINUE) the SEND fails and the target stays
 * blocked, so emulate the trapped syscall in the supervisor as a last
 * resort. The kernel validates user pointers, so a bad target pointer
 * yields EFAULT rather than a supervisor fault.
 */
static void continue_or_emulate(int listen_fd, struct seccomp_notif *req,
                                struct seccomp_notif_resp *resp) {
    resp->flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
    resp->val = 0;
    resp->error = 0;
    if (ioctl(listen_fd, SECCOMP_IOCTL_NOTIF_SEND, resp) == 0) return;
    if (errno != EINVAL && errno != EOPNOTSUPP && errno != ENOSYS) return;

    memset(resp, 0, sizeof(*resp));
    resp->id = req->id;
    int nr = (int)req->data.nr;
    long ret = -ENOSYS;
    if (nr == __NR_openat) {
        ret = openat((int)req->data.args[0],
                     (const char *)(uintptr_t)untag(req->data.args[1]),
                     (int)req->data.args[2], (mode_t)req->data.args[3]);
        if (ret < 0) ret = -errno;
    } else if (nr == __NR_openat2) {
        struct open_how how;
        if (read_open_how(req->data.args[2], &how) == 0) {
            ret = syscall(__NR_openat2, (int)req->data.args[0],
                          (const char *)(uintptr_t)untag(req->data.args[1]),
                          &how, sizeof(how));
            if (ret < 0) ret = -errno;
        } else {
            ret = -EFAULT;
        }
    }
#ifdef __NR_open
    else if (nr == __NR_open) {
        ret = open((const char *)(uintptr_t)untag(req->data.args[0]),
                   (int)req->data.args[1], (mode_t)req->data.args[2]);
        if (ret < 0) ret = -errno;
    }
#endif
    else if (nr == __NR_read) {
        ret = syscall(__NR_read, (int)req->data.args[0],
                      (void *)(uintptr_t)untag(req->data.args[1]),
                      (size_t)req->data.args[2]);
        if (ret < 0) ret = -errno;
    } else if (nr == __NR_close) {
        ret = close((int)req->data.args[0]);
        if (ret < 0) ret = -errno;
    } else if (nr == __NR_getdents64) {
        ret = syscall(__NR_getdents64, (int)req->data.args[0],
                      (void *)(uintptr_t)untag(req->data.args[1]),
                      (size_t)req->data.args[2]);
        if (ret < 0) ret = -errno;
    } else if (nr == __NR_pread64) {
        ret = syscall(__NR_pread64, (int)req->data.args[0],
                      (void *)(uintptr_t)untag(req->data.args[1]),
                      (size_t)req->data.args[2], (off_t)req->data.args[3]);
        if (ret < 0) ret = -errno;
    } else if (nr == __NR_lseek) {
        ret = lseek((int)req->data.args[0], (off_t)req->data.args[1],
                    (int)req->data.args[2]);
        if (ret < 0) ret = -errno;
    } else if (nr == __NR_fstat) {
        ret = fstat((int)req->data.args[0],
                    (struct stat *)(uintptr_t)untag(req->data.args[1]));
        if (ret < 0) ret = -errno;
    }
    if (ret < 0) {
        resp->error = (int)-ret;
        resp->val = 0;
    } else {
        resp->val = ret;
    }
    ioctl(listen_fd, SECCOMP_IOCTL_NOTIF_SEND, resp);
}

static void *supervisor(void *arg) {
    int pipe_fd = (int)(intptr_t)arg;
    g_sup_tid = (pid_t)syscall(__NR_gettid);
    int listen_fd = -1;
    if (read(pipe_fd, &listen_fd, sizeof(listen_fd)) !=
        (ssize_t)sizeof(listen_fd)) {
        close(pipe_fd);
        return NULL;
    }
    close(pipe_fd);

    for (;;) {
        struct seccomp_notif req;
        memset(&req, 0, sizeof(req));
        g_sup_state = 0;
        if (ioctl(listen_fd, SECCOMP_IOCTL_NOTIF_RECV, &req) < 0) {
            int e = errno;
            if (e == EINTR) continue;
            g_sup_state = 3;
            gpp_log("sup recv failed errno=%d count=%u", e, g_sup_count);
            break;
        }
        g_sup_count++;

        struct seccomp_notif_resp resp;
        memset(&resp, 0, sizeof(resp));
        resp.id = req.id;

        int nr = (int)req.data.nr;
        g_sup_state = 1;
        g_sup_nr = nr;
        int handled = 0;

        /* Forked children inherit the filter but not our address space:
         * let their syscalls run natively instead of dereferencing their
         * pointers in this process. */
        if (!is_self_tid((int)req.pid)) {
            continue_or_emulate(listen_fd, &req, &resp);
            continue;
        }

        if (g_mode == GPP_MODE_LEGACY) {
            if (nr == __NR_readlinkat) {
                handled = handle_legacy_readlinkat(&req, &resp);
            } else if (nr == __NR_read) {
                handled = handle_legacy_read(&req, &resp);
            }
        } else if (g_mode == GPP_MODE_LOG) {
            if (nr == __NR_readlinkat) {
                handled = handle_readlinkat(&req, &resp);
            } else if (nr == __NR_openat || nr == __NR_openat2
#ifdef __NR_open
                       || nr == __NR_open
#endif
            ) {
                handled = handle_log_open(&req, &resp);
            } else if (nr == __NR_getdents64) {
                handled = handle_getdents64(&req, &resp);
            } else if (nr == __NR_pread64) {
                handled = handle_log_pread64(&req, &resp);
            } else if (nr == __NR_mmap) {
                handled = handle_log_mmap(&req, &resp);
            } else if (nr == __NR_fstat) {
                handled = handle_log_fstat(&req, &resp);
            }
        } else { /* GPP_MODE_SANITIZE */
            if (nr == __NR_readlinkat) {
                handled = handle_readlinkat(&req, &resp);
            } else if (nr == __NR_openat || nr == __NR_openat2
#ifdef __NR_open
                       || nr == __NR_open
#endif
            ) {
                handled = handle_sanitize_open(listen_fd, &req, &resp);
            } else if (nr == __NR_read) {
                handled = handle_sanitize_read(&req, &resp);
            } else if (nr == __NR_close) {
                handle_sanitize_close(&req);
                handled = 0;
            } else if (nr == __NR_getdents64) {
                handled = handle_getdents64(&req, &resp);
            } else if (nr == __NR_pread64) {
                handled = handle_sanitize_pread64(&req, &resp);
            } else if (nr == __NR_lseek) {
                handled = handle_sanitize_lseek(&req, &resp);
            }
        }

        if (!handled) {
            continue_or_emulate(listen_fd, &req, &resp);
            continue;
        }
        g_sup_state = 2;
        if (ioctl(listen_fd, SECCOMP_IOCTL_NOTIF_SEND, &resp) < 0) {
            int e = errno;
            gpp_log("sup send failed id=%llu nr=%d errno=%d",
                    (unsigned long long)resp.id, nr, e);
            if (e == EINVAL) {
                /* Invalid response (val+error both set, bad flags, ...).
                 * Unblock the target with ENOSYS instead of leaving it in
                 * __seccomp_filter forever. */
                struct seccomp_notif_resp r2;
                memset(&r2, 0, sizeof(r2));
                r2.id = resp.id;
                r2.error = ENOSYS;
                ioctl(listen_fd, SECCOMP_IOCTL_NOTIF_SEND, &r2);
            }
        }
    }
    g_sup_state = 3;
    return NULL;
}

/* ---- filter installation ----------------------------------------------- */

static unsigned add_stmt(struct sock_filter *f, unsigned k,
                         unsigned short code, unsigned int val) {
    f[k].code = code;
    f[k].jt = 0;
    f[k].jf = 0;
    f[k].k = val;
    return k + 1;
}

static unsigned add_jump(struct sock_filter *f, unsigned k,
                         unsigned short code, unsigned int val,
                         unsigned char jt, unsigned char jf) {
    f[k].code = code;
    f[k].jt = jt;
    f[k].jf = jf;
    f[k].k = val;
    return k + 1;
}

/* Legacy filter: readlinkat (any dirfd) and read(fd 68) only. */
static int install_legacy_filter(void) {
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 (uint32_t)offsetof(struct seccomp_data, arch)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 (uint32_t)offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_readlinkat, 5, 0),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_read, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS,
                 (uint32_t)offsetof(struct seccomp_data, args[0])),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, 68, 1, 0),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
    };
    struct sock_fprog prog;
    memset(&prog, 0, sizeof(prog));
    prog.len = (unsigned short)(sizeof(filter) / sizeof(filter[0]));
    prog.filter = filter;

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return -1;
    return (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER,
                        SECCOMP_FILTER_FLAG_NEW_LISTENER, &prog);
}

/* LOG/SANITIZE filter: all opens, readlinkat, getdents64 (+ read/close
 * fallback). */
static int install_ext_filter(int with_read) {
    int nrs[12];
    int n = 0;
    nrs[n++] = __NR_readlinkat;
    nrs[n++] = __NR_openat;
#ifdef __NR_openat2
    nrs[n++] = __NR_openat2;
#endif
#ifdef __NR_open
    nrs[n++] = __NR_open;
#endif
    if (g_mode == GPP_MODE_LOG || (g_rules & GPP_RULE_GETDENTS)) {
        nrs[n++] = __NR_getdents64;
    }
    if (g_mode == GPP_MODE_LOG) {
        /* APK-content trace: pread64/mmap/fstat on .apk fds. */
        nrs[n++] = __NR_pread64;
        nrs[n++] = __NR_mmap;
        nrs[n++] = __NR_fstat;
    }
    if (with_read) {
        nrs[n++] = __NR_read;
        nrs[n++] = __NR_close;
        if (g_mode == GPP_MODE_SANITIZE) {
            nrs[n++] = __NR_pread64;
            nrs[n++] = __NR_lseek;
        }
    }

    struct sock_filter f[16];
    unsigned k = 0;
    k = add_stmt(f, k, BPF_LD | BPF_W | BPF_ABS,
                 (unsigned)offsetof(struct seccomp_data, arch));
    k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0);
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_KILL_PROCESS);
    k = add_stmt(f, k, BPF_LD | BPF_W | BPF_ABS,
                 (unsigned)offsetof(struct seccomp_data, nr));
    for (int i = 0; i < n; i++) {
        k = add_jump(f, k, BPF_JMP | BPF_JEQ | BPF_K, (unsigned)nrs[i],
                     (unsigned char)(n - i), 0);
    }
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_ALLOW);
    k = add_stmt(f, k, BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF);

    struct sock_fprog prog;
    memset(&prog, 0, sizeof(prog));
    prog.len = (unsigned short)k;
    prog.filter = f;

    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return -1;
    return (int)syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER,
                        SECCOMP_FILTER_FLAG_NEW_LISTENER, &prog);
}

/*
 * LAB ONLY: the stock PairIP VM keeps SIGILL caught (SigCgt bit 2); the
 * LSPatch clone does not.  The VM's fork child queries
 * rt_sigaction(SIGILL, NULL, ...) and the parent takes the tamper path when
 * the signal is not caught.  Install a no-op handler in the clone only
 * (rewrite_map_files is true for the clone, false for the stock host); if
 * libpairipcore later installs its own handler it simply replaces this one.
 */
static void gpp_sigill_noop(int sig, siginfo_t *info, void *uctx) {
    (void)sig;
    (void)info;
    /*
     * The PairIP child deliberately executes an illegal instruction in the
     * vdso; the expected SIGILL handler skips it. Advance past the 4-byte
     * instruction so the child continues instead of re-faulting.
     */
    ucontext_t *uc = (ucontext_t *)uctx;
    uc->uc_mcontext.pc += 4;
}

static void install_sigill_handler(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = gpp_sigill_noop;
    sa.sa_flags = SA_SIGINFO | SA_RESTART;
    sigemptyset(&sa.sa_mask);
    if (sigaction(SIGILL, &sa, NULL) == 0) {
        gpp_log("sigill handler installed");
    } else {
        gpp_log("sigill handler failed errno=%d", errno);
    }
}

static int start_supervisor(int mode, const char *stock_path,
                            const char *module_path, int rewrite_map_files,
                            unsigned rules, int dump, int prctl_seccomp) {
    if (g_installed) {
        gpp_log("already installed mode=%d", g_mode);
        return 0;
    }
    g_installed = 1;
    g_mode = mode;
    g_rewrite_map_files = rewrite_map_files;
    if (mode == GPP_MODE_SANITIZE && rewrite_map_files) {
        install_sigill_handler();
    }
    if (stock_path != NULL) {
        strncpy(g_stock_path, stock_path, sizeof(g_stock_path) - 1);
        g_stock_path[sizeof(g_stock_path) - 1] = '\0';
        derive_stock_paths();
    }
    if (module_path != NULL) {
        strncpy(g_module_path, module_path, sizeof(g_module_path) - 1);
        g_module_path[sizeof(g_module_path) - 1] = '\0';
    }
    for (int i = 0; i < GPP_MAX_MAPS_FDS; i++) {
        g_maps_fds[i].fd = -1;
        g_maps_fds[i].off = 0;
    }

    if (mode == GPP_MODE_SANITIZE) {
        /* Pack-driven config (JNI): applied first, then the lab property
         * overrides below (gpp.mapsan.*) for on-device experiments. */
        if (rules != 0) g_rules = rules;
        g_dump = dump ? 1 : 0;
        g_prctl_skip_seccomp = prctl_seccomp ? 1 : 0;
        char prop[PROP_VALUE_MAX];
        int n = __system_property_get("gpp.mapsan.rules", prop);
        if (n > 0) g_rules = (unsigned)strtoul(prop, NULL, 0);
        n = __system_property_get("gpp.mapsan.dump", prop);
        g_dump = (n > 0 && prop[0] != '0');
        n = __system_property_get("gpp.mapsan.prctlseccomp", prop);
        if (n > 0) g_prctl_skip_seccomp = prop[0] != '0';
        n = __system_property_get("gpp.mapsan.stockvma", prop);
        if (n > 0) {
            char *sep = strchr(prop, ':');
            if (sep != NULL) {
                *sep = '\0';
                g_stock_vma_offset = strtoull(prop, NULL, 0);
                g_stock_vma_inode = strtoull(sep + 1, NULL, 10);
            }
        }
        int probe = probe_addfd();
        if (probe < 0) {
#if GPP_ENABLE_PRE_5_TRAP
            /* Linux < 5.0: no SECCOMP_FILTER_FLAG_NEW_LISTENER. Use the
             * SIGSYS trap backend with an unfiltered helper thread.
             * LAB ARCHIVE ONLY (2026-11-28 scope: kernel >= 5). */
            g_trap_mode = 1;
            g_addfd_ok = 0;
            g_filter_has_read = 1;
            gpp_log("mapsan rules=%#x dump=%d backend=trap prctlseccomp=%d "
                    "stockvma=%#llx:%llu selfsplit=%s",
                    g_rules, g_dump, g_prctl_skip_seccomp,
                    g_stock_vma_offset, g_stock_vma_inode,
                    g_self_split_path[0] ? g_self_split_path : "-");
            gpp_log("stockPathLen=%zu moduleLen=%zu", strlen(g_stock_path),
                    strlen(g_module_path));
            if (start_trap_backend() != 0) {
                gpp_log("trap backend failed");
                return -2;
            }
            return 0;
#else
            /* 2026-11-28 scope: kernel >= 5 only. The SIGSYS trap backend is
             * not shipped; report unsupported and do not install a filter. */
            gpp_log("mapsan rules=%#x backend=unsupported kernel<5 "
                    "reason=no_new_listener", g_rules);
            gpp_log("stockPathLen=%zu moduleLen=%zu", strlen(g_stock_path),
                    strlen(g_module_path));
            return -1;
#endif
        }
        g_addfd_ok = probe;
        /* REALFD serves maps/status through a real proc fd + read hook, so
         * the read filter is required even when ADDFD works. */
        g_filter_has_read = (g_rules & GPP_RULE_REALFD) ? 1 : !g_addfd_ok;
        gpp_log("mapsan rules=%#x dump=%d backend=usernotif", g_rules,
                g_dump);
    } else {
        g_addfd_ok = 0;
        g_filter_has_read = 0;
    }
    gpp_log("install mode=%d addfd=%d read_filter=%d", mode, g_addfd_ok,
            g_filter_has_read);

    int p[2];
    if (pipe(p) != 0) {
        gpp_log("pipe failed errno=%d", errno);
        return -2;
    }
    pthread_t th;
    if (pthread_create(&th, NULL, supervisor, (void *)(intptr_t)p[0]) != 0) {
        close(p[0]);
        close(p[1]);
        gpp_log("supervisor thread failed errno=%d", errno);
        return -2;
    }
    pthread_detach(th);
    pthread_t wd;
    int have_wd = pthread_create(&wd, NULL, sup_watchdog, NULL) == 0;
    if (have_wd) {
        pthread_detach(wd);
    }

    /* The task listing hides helper threads by tid; both tids must be known
     * before the filter goes in (the VM runs ~500 ms later, but be exact). */
    for (int i = 0; i < 200; i++) {
        if (g_sup_tid != 0 && (!have_wd || g_wd_tid != 0)) break;
        usleep(1000);
    }
    gpp_log("helpers sup_tid=%d wd_tid=%d", (int)g_sup_tid, (int)g_wd_tid);

    int fd = (mode == GPP_MODE_LEGACY)
                 ? install_legacy_filter()
                 : install_ext_filter(g_filter_has_read);
    if (fd < 0) {
        gpp_log("filter install failed errno=%d", errno);
        close(p[1]); /* supervisor's read returns 0 and it exits */
        return -2;
    }
    /* Keep the listener out of the app's low-fd range: a library that
     * closes low fds would otherwise kill the supervisor and leave every
     * trapped syscall blocked in __seccomp_filter. */
    int hi = fcntl(fd, F_DUPFD_CLOEXEC, 512);
    int orig = fd;
    if (hi >= 0) fd = hi;
    size_t off = 0;
    while (off < sizeof(fd)) {
        ssize_t n = write(p[1], (char *)&fd + off, sizeof(fd) - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            gpp_log("pipe write failed errno=%d", errno);
            break;
        }
        off += (size_t)n;
    }
    /* close() is itself trapped when the read hook is on; the supervisor has
     * the listener fd now, so this close can be served. Do not close before
     * the pipe write: that deadlocks the installer in __seccomp_filter. */
    if (hi >= 0) close(orig);
    close(p[1]);
    gpp_log("filter installed fd=%d", fd);
    return 0;
}

/* ---- JNI --------------------------------------------------------------- */

JNIEXPORT void JNICALL
Java_dev_fatter_gpp_lab_PairIpSeccompHook_install(
    JNIEnv *env, jclass clazz, jstring stockPath) {
    (void)clazz;
    if (stockPath == NULL) return;
    const char *sp = (*env)->GetStringUTFChars(env, stockPath, NULL);
    if (sp == NULL) return;
    char stock[GPP_PATH_MAX];
    strncpy(stock, sp, sizeof(stock) - 1);
    stock[sizeof(stock) - 1] = '\0';
    (*env)->ReleaseStringUTFChars(env, stockPath, sp);
    if (stock[0] == '\0') return;
    (void)start_supervisor(GPP_MODE_LEGACY, stock, NULL, 1, 0, 0, 1);
}

JNIEXPORT void JNICALL
Java_dev_fatter_gpp_lab_PairIpSeccompHook_installMapsLog(
    JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    (void)start_supervisor(GPP_MODE_LOG, NULL, NULL, 0, 0, 0, 1);
}

JNIEXPORT jint JNICALL
Java_dev_fatter_gpp_lab_PairIpSeccompHook_installMapsSanitizer(
    JNIEnv *env, jclass clazz, jstring stockPath, jstring moduleApkPath,
    jboolean rewriteMapFiles, jint rules, jboolean dump,
    jboolean prctlSeccomp) {
    (void)clazz;
    char stock[GPP_PATH_MAX];
    char module[GPP_PATH_MAX];
    stock[0] = '\0';
    module[0] = '\0';

    if (stockPath != NULL) {
        const char *sp = (*env)->GetStringUTFChars(env, stockPath, NULL);
        if (sp != NULL) {
            strncpy(stock, sp, sizeof(stock) - 1);
            stock[sizeof(stock) - 1] = '\0';
            (*env)->ReleaseStringUTFChars(env, stockPath, sp);
        }
    }
    if (moduleApkPath != NULL) {
        const char *mp = (*env)->GetStringUTFChars(env, moduleApkPath, NULL);
        if (mp != NULL) {
            strncpy(module, mp, sizeof(module) - 1);
            module[sizeof(module) - 1] = '\0';
            (*env)->ReleaseStringUTFChars(env, moduleApkPath, mp);
        }
    }
    /*
     * The stock split path comes from the Kotlin caller (a JNI string, no
     * Android property 92-byte cap). The phone path is ~110 bytes, so the
     * old `gpp.stockSplitPath` property override is intentionally gone.
     */
    return (jint)start_supervisor(GPP_MODE_SANITIZE,
                                  stock[0] != '\0' ? stock : NULL,
                                  module[0] != '\0' ? module : NULL,
                                  rewriteMapFiles == JNI_TRUE ? 1 : 0,
                                  (unsigned)rules,
                                  dump == JNI_TRUE ? 1 : 0,
                                  prctlSeccomp == JNI_TRUE ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_dev_fatter_gpp_lab_PairIpSeccompHook_setComm(
    JNIEnv *env, jclass clazz, jstring name) {
    (void)clazz;
    if (name == NULL) return;
    const char *n = (*env)->GetStringUTFChars(env, name, NULL);
    if (n == NULL) return;
    prctl(PR_SET_NAME, n, 0, 0, 0);
    (*env)->ReleaseStringUTFChars(env, name, n);
}
