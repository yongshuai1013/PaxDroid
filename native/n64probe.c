// PaxDroid native-engine stage 0 probe (host side, musl static).
//
// Shape: ptrace supervisor. The guest payload is this same
// binary re-execed with --guest, running natively as arm64
// under PTRACE_SYSCALL tracing. Every syscall is logged;
// the supervisor answers the guest-visible ones:
//   - openat of guest-absolute paths (/system, /data) is
//     rewritten into the probe guest tree (path translation)
//   - uname result is overwritten with guest values.
// Stage 0 (2026-12-18): uname + path translation + virtual
// cred. The host keeps its App uid; vcred answers the guest's
// identity/capability syscalls from supervisor-owned state.
// Why ptrace, not seccomp-notify: path translation must
// rewrite a pointer argument and guest memory, which
// seccomp-notify cannot do (SECCOMP_IOCTL_NOTIF_ADDFD
// needs kernel 5.9; host is 5.4). Why not rewrite the
// syscall number to skip: on arm64 regs[8] is not
// regs->syscallno (PaxVM 2026-11-05 finding), so skipping
// by number rewrite is unreliable; exit overwrite plus
// SIGSYS suppression avoids that field entirely.
// Stage 0 only: no KernelSU protocol, no binder, no zygote.
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <signal.h>
#include <time.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <sys/uio.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <elf.h>
#include "vcred.h"

#ifndef NT_PRSTATUS
#define NT_PRSTATUS 1
#endif

// arm64 syscall numbers used here.
enum {
    NR_openat = 56, NR_close = 57, NR_read = 63,
    NR_write = 64, NR_exit_group = 94, NR_uname = 160,
    NR_setregid = 143, NR_setgid = 144, NR_setreuid = 145,
    NR_setuid = 146, NR_setresuid = 147, NR_setresgid = 149,
    NR_setfsuid = 151, NR_setfsgid = 152, NR_getgroups = 158,
    NR_setgroups = 159, NR_capget = 90, NR_capset = 91,
    NR_getuid = 174, NR_geteuid = 175, NR_getgid = 176,
    NR_getegid = 177, NR_prctl = 167,
};

static const char *nr_name(long nr) {
    switch (nr) {
    case 56: return "openat"; case 57: return "close";
    case 63: return "read"; case 64: return "write";
    case 94: return "exit_group"; case 160: return "uname";
    case NR_setregid: return "setregid";
    case NR_setgid: return "setgid";
    case NR_setreuid: return "setreuid";
    case NR_setuid: return "setuid";
    case NR_setresuid: return "setresuid";
    case NR_setresgid: return "setresgid";
    case NR_setfsuid: return "setfsuid";
    case NR_setfsgid: return "setfsgid";
    case NR_getgroups: return "getgroups";
    case NR_setgroups: return "setgroups";
    case NR_capget: return "capget";
    case NR_capset: return "capset";
    case NR_getuid: return "getuid";
    case NR_geteuid: return "geteuid";
    case NR_getgid: return "getgid";
    case NR_getegid: return "getegid";
    case NR_prctl: return "prctl";
    case 172: return "getpid"; case 214: return "brk";
    case 222: return "mmap"; case 226: return "mprotect";
    case 134: return "rt_sigaction";
    case 135: return "rt_sigprocmask";
    case 98: return "futex"; case 261: return "prlimit64";
    case 278: return "getrandom"; case 291: return "statx";
    case 79: return "fstatat"; case 80: return "fstat";
    case 17: return "getcwd"; case 278 + 1000: return "?";
    default: return "?";
    }
}

// ---- guest payload: raw svc, no libc uid caching ----
static long raw_syscall(long nr, long a0, long a1,
                        long a2, long a3) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    __asm__ volatile("svc 0" : "+r"(x0)
                     : "r"(x8), "r"(x1), "r"(x2), "r"(x3)
                     : "memory");
    return x0;
}

struct guest_utsname {
    char sysname[65], nodename[65], release[65];
    char version[65], machine[65], domainname[65];
};

static int guest_main(void) {
    int fails = 0;
    // Command 1: uname (supervisor overwrites result).
    struct guest_utsname u;
    memset(&u, 0, sizeof(u));
    long r = raw_syscall(NR_uname, (long)&u, 0, 0, 0);
    printf("GUEST uname r=%ld %s %s %s\n", r, u.sysname,
           u.release, u.machine);
    fflush(stdout);
    if (r != 0 || strncmp(u.release, "4.14", 4) != 0) {
        printf("GUEST FAIL uname\n"); fails++;
    }
    // Command 2: open guest-absolute path (translated).
    int fd = (int)raw_syscall(NR_openat, -100,
        (long)"/system/build.prop", O_RDONLY, 0);
    char buf[256];
    long n = fd >= 0 ? raw_syscall(NR_read, fd,
        (long)buf, sizeof(buf) - 1, 0) : -1;
    if (n > 0) buf[n] = 0; else buf[0] = 0;
    printf("GUEST openat fd=%d n=%ld first=%.40s\n",
           fd, n, buf);
    fflush(stdout);
    if (fd < 0 || !strstr(buf, "release=10")) {
        printf("GUEST FAIL openat\n"); fails++;
    }
    if (fd >= 0) raw_syscall(NR_close, fd, 0, 0, 0);

    // Command 3: virtual cred round-trip (raw svc, no libc cache).
    long uid0 = raw_syscall(NR_getuid, 0, 0, 0, 0);
    long euid0 = raw_syscall(NR_geteuid, 0, 0, 0, 0);
    long setuid0 = raw_syscall(NR_setuid, 0, 0, 0, 0);
    long uid1 = raw_syscall(NR_getuid, 0, 0, 0, 0);
    long euid1 = raw_syscall(NR_geteuid, 0, 0, 0, 0);
    long setgid0 = raw_syscall(NR_setgid, 0, 0, 0, 0);
    long gid1 = raw_syscall(NR_getgid, 0, 0, 0, 0);
    long setuid_back = raw_syscall(NR_setuid, 1000, 0, 0, 0);
    long uid2 = raw_syscall(NR_getuid, 0, 0, 0, 0);
    long deny = raw_syscall(NR_setuid, 12345, 0, 0, 0);
    long uid_after_deny = raw_syscall(NR_getuid, 0, 0, 0, 0);
    printf("GUEST cred uid0=%ld euid0=%ld setuid0=%ld "
           "uid1=%ld euid1=%ld gid1=%ld uid2=%ld deny=%ld\n",
           uid0, euid0, setuid0, uid1, euid1, gid1, uid2, deny);
    fflush(stdout);
    if (uid0 != 1000 || euid0 != 1000 || setuid0 != 0 ||
        uid1 != 0 || euid1 != 0 || setgid0 != 0 || gid1 != 0 ||
        setuid_back != 0 || uid2 != 1000 || deny != -EPERM ||
        uid_after_deny != 1000) {
        printf("GUEST FAIL cred uid_after_deny=%ld\n", uid_after_deny);
        fails++;
    }
    printf("GUEST done fails=%d\n", fails);
    fflush(stdout);
    return fails ? 3 : 0;
}

// ---- supervisor ----
static char guest_root[512];
static int saw_uname, saw_openat;

static int get_regs(pid_t pid, struct guest_regs *r) {
    struct iovec iov = { r, sizeof(*r) };
    return ptrace(PTRACE_GETREGSET, pid,
                  (void *)(long)NT_PRSTATUS, &iov);
}
static int set_regs(pid_t pid, struct guest_regs *r) {
    struct iovec iov = { r, sizeof(*r) };
    return ptrace(PTRACE_SETREGSET, pid,
                  (void *)(long)NT_PRSTATUS, &iov);
}
static ssize_t xfer(pid_t pid, void *local,
                    unsigned long long remote, size_t len,
                    int write_to_guest) {
    struct iovec l = { local, len };
    struct iovec rm = { (void *)(long)remote, len };
    return write_to_guest
        ? process_vm_writev(pid, &l, 1, &rm, 1, 0)
        : process_vm_readv(pid, &l, 1, &rm, 1, 0);
}

static void seed_tree(void) {
    char dir[640], file[768];
    snprintf(dir, sizeof(dir), "%s/system", guest_root);
    mkdir(guest_root, 0700);
    mkdir(dir, 0700);
    snprintf(file, sizeof(file), "%s/build.prop", dir);
    int fd = open(file, O_WRONLY | O_CREAT | O_EXCL, 0600);
    if (fd >= 0) {
        const char *s =
            "ro.build.version.release=10\n"
            "ro.build.version.sdk=29\n";
        (void)!write(fd, s, strlen(s));
        close(fd);
    }
}

// Read a NUL-terminated string out of guest memory.
static int read_guest_str(pid_t pid,
        unsigned long long addr, char *out, size_t cap) {
    size_t done = 0;
    while (done + 1 < cap) {
        char chunk[32];
        size_t want = cap - 1 - done;
        if (want > sizeof(chunk)) want = sizeof(chunk);
        ssize_t n = xfer(pid, chunk, addr + done, want, 0);
        if (n <= 0) return -1;
        for (ssize_t i = 0; i < n; i++) {
            if (chunk[i] == 0) {
                out[done] = 0;
                return 0;
            }
            out[done++] = chunk[i];
        }
    }
    out[cap - 1] = 0;
    return 0;
}

// Guest-absolute paths under these prefixes translate
// into the probe guest tree; anything else passes as-is.
static int translatable(const char *path) {
    return strncmp(path, "/system/", 8) == 0
        || strncmp(path, "/data/", 6) == 0
        || strcmp(path, "/system") == 0
        || strcmp(path, "/data") == 0;
}

static unsigned long long pending_uname_ptr;
static long pending_nr = -1;

static void translate_openat(pid_t pid, struct guest_regs *r) {
    char path[512];
    if (read_guest_str(pid, r->x[1], path,
                       sizeof(path)) != 0) {
        printf("SUP openat path unreadable\n");
        fflush(stdout);
        return;
    }
    printf("SUP openat path=%s\n", path);
    fflush(stdout);
    if (!translatable(path)) return;
    char host[1024];
    snprintf(host, sizeof(host), "%s%s", guest_root, path);
    // Scratch below the guest stack pointer; the guest
    // string literal itself is never modified.
    unsigned long long scratch = (r->sp - 8192) & ~15ULL;
    if (xfer(pid, host, scratch, strlen(host) + 1, 1)
            != (ssize_t)(strlen(host) + 1)) {
        printf("SUP translate write failed errno=%d\n", errno);
        fflush(stdout);
        return;
    }
    r->x[1] = scratch;
    if (set_regs(pid, r) != 0) {
        printf("SUP set_regs failed errno=%d\n", errno);
        fflush(stdout);
        return;
    }
    printf("SUP translated %s -> %s\n", path, host);
    fflush(stdout);
    if (strcmp(path, "/system/build.prop") == 0)
        saw_openat = 1;
}

// Entry stop: log, translate openat paths, remember the uname
// result pointer, and record virtual-credential arguments.
static void on_syscall_entry(pid_t pid,
        struct guest_regs *r) {
    long nr = (long)r->x[8];
    pending_nr = nr;
    printf("SUP enter %ld %s x0=%lld x1=%lld\n", nr,
           nr_name(nr), (long long)r->x[0],
           (long long)r->x[1]);
    fflush(stdout);
    if (nr == NR_uname) {
        pending_uname_ptr = r->x[0];
        return;
    }
    if (nr == NR_openat) translate_openat(pid, r);
    (void)vcred_on_entry(pid, r);
}

// Exit stop: log the return; answer uname with guest
// values (Android 10 era kernel string, arm64 machine).
static void on_syscall_exit(pid_t pid,
        struct guest_regs *r) {
    if (vcred_on_exit(pid, r)) {
        if (set_regs(pid, r) != 0) {
            printf("SUP cred set_regs failed errno=%d\n", errno);
            fflush(stdout);
        }
    }
    printf("SUP exit %ld %s ret=%lld\n", pending_nr,
           nr_name(pending_nr), (long long)r->x[0]);
    fflush(stdout);
    if (pending_nr == NR_uname && pending_uname_ptr) {
        struct guest_utsname u;
        memset(&u, 0, sizeof(u));
        snprintf(u.sysname, sizeof(u.sysname), "Linux");
        snprintf(u.nodename, sizeof(u.nodename),
                 "paxdroid-guest");
        snprintf(u.release, sizeof(u.release),
                 "4.14.180-paxdroid");
        snprintf(u.version, sizeof(u.version),
                 "#1 SMP PREEMPT paxdroid stage0");
        snprintf(u.machine, sizeof(u.machine), "aarch64");
        if (xfer(pid, &u, pending_uname_ptr,
                 sizeof(u), 1) == (ssize_t)sizeof(u)) {
            r->x[0] = 0;
            set_regs(pid, r);
            saw_uname = 1;
            printf("SUP uname answered release=%s\n",
                   u.release);
        } else {
            printf("SUP uname write failed errno=%d\n",
                   errno);
        }
        fflush(stdout);
        pending_uname_ptr = 0;
    }
    pending_nr = -1;
}

int main(int argc, char **argv) {
    if (argc > 1 && strcmp(argv[1], "--guest") == 0)
        return guest_main();
    snprintf(guest_root, sizeof(guest_root), "%s",
             argc > 1 ? argv[1] : ".");
    seed_tree();
    vcred_set_memory(xfer, xfer);
    printf("SUP stage0 probe root=%s\n", guest_root);
    fflush(stdout);
    pid_t pid = fork();
    if (pid == 0) {
        ptrace(PTRACE_TRACEME, 0, 0, 0);
        raise(SIGSTOP);
        execl("/proc/self/exe", "n64probe", "--guest",
              (char *)NULL);
        _exit(127);
    }
    if (pid < 0) {
        printf("SUP fork failed errno=%d\n", errno);
        return 2;
    }
    int status;
    if (waitpid(pid, &status, 0) < 0) {
        printf("SUP initial wait failed errno=%d\n", errno);
        return 2;
    }
    vcred_init(pid);
    ptrace(PTRACE_SETOPTIONS, pid, 0,
           (void *)(long)PTRACE_O_TRACESYSGOOD);
    int in_syscall = 0, guest_exit = -1, stops = 0;
    ptrace(PTRACE_SYSCALL, pid, 0, 0);
    for (;;) {
        if (waitpid(pid, &status, 0) < 0) {
            if (errno == EINTR) continue;
            printf("SUP wait failed errno=%d\n", errno);
            break;
        }
        if (WIFEXITED(status)) {
            guest_exit = WEXITSTATUS(status);
            break;
        }
        if (WIFSIGNALED(status)) {
            printf("SUP guest killed by signal %d\n",
                   WTERMSIG(status));
            break;
        }
        if (!WIFSTOPPED(status)) continue;
        int sig = WSTOPSIG(status);
        stops++;
        if (sig == (SIGTRAP | 0x80)) {
            struct guest_regs r;
            if (get_regs(pid, &r) == 0) {
                if (!in_syscall) on_syscall_entry(pid, &r);
                else on_syscall_exit(pid, &r);
            } else {
                printf("SUP get_regs failed errno=%d\n",
                       errno);
                fflush(stdout);
            }
            in_syscall = !in_syscall;
            ptrace(PTRACE_SYSCALL, pid, 0, 0);
        } else if (sig == SIGTRAP) {
            // exec trap: suppress, keep tracing.
            ptrace(PTRACE_SYSCALL, pid, 0, 0);
        } else if (sig == SIGSYS) {
            // Host seccomp trap for a syscall we answer at exit
            // (e.g. setuid): suppress, never deliver to guest.
            vcred_on_sigsys(pid);
            printf("SUP signal %d suppressed\n", sig);
            fflush(stdout);
            ptrace(PTRACE_SYSCALL, pid, 0, 0);
        } else {
            printf("SUP signal %d delivered\n", sig);
            fflush(stdout);
            ptrace(PTRACE_SYSCALL, pid, 0,
                   (void *)(long)sig);
        }
    }
    int saw_cred = vcred_saw_roundtrip();
    vcred_fini(pid);
    int pass = saw_uname && saw_openat && saw_cred && guest_exit == 0;
    printf("SUP verdict uname=%d openat=%d cred=%d exit=%d "
           "stops=%d %s\n", saw_uname, saw_openat, saw_cred,
           guest_exit, stops, pass ? "PASS" : "FAIL");
    fflush(stdout);
    return pass ? 0 : 1;
}
