// Virtual credentials for the stage-0 n64probe guest.
//
// The host keeps its App uid throughout.  These credentials exist only in
// the supervisor and are emitted at syscall-exit stops; no host credential
// or capability is changed.  The probe is single-threaded, so this module
// intentionally has one vcred and one pending syscall (design section 5).
#define _GNU_SOURCE
#include "vcred.h"

#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>

#define VCRED_MAX_GROUPS 64
#define VCRED_NR_CAPS 64
#define VCRED_ID_NONE UINT32_MAX

#define CAP_CHOWN 0
#define CAP_DAC_OVERRIDE 1
#define CAP_FOWNER 3
#define CAP_FSETID 4
#define CAP_SETGID 6
#define CAP_SETUID 7
#define CAP_SETPCAP 8
#define CAP_SYS_CHROOT 18

#ifndef PR_CAPBSET_READ
#define PR_CAPBSET_READ 23
#define PR_CAPBSET_DROP 24
#endif
#ifndef PR_SET_SECUREBITS
#define PR_SET_SECUREBITS 28
#define PR_GET_SECUREBITS 27
#endif
#ifndef PR_SET_NO_NEW_PRIVS
#define PR_SET_NO_NEW_PRIVS 38
#define PR_GET_NO_NEW_PRIVS 39
#endif
#ifndef PR_SET_DUMPABLE
#define PR_SET_DUMPABLE 4
#define PR_GET_DUMPABLE 3
#endif

/* Linux ABI: __user_cap_header_struct + two capability data words. */
struct cap_header {
    uint32_t version;
    int pid;
};
struct cap_data {
    uint32_t effective;
    uint32_t permitted;
    uint32_t inheritable;
};

struct vcred {
    uint32_t uid, gid, euid, egid, suid, sgid, fsuid, fsgid;
    uint32_t groups[VCRED_MAX_GROUPS];
    size_t ngroups;
    uint64_t cap_effective, cap_permitted, cap_inheritable;
    uint64_t cap_bounding, cap_ambient;
    uint32_t securebits, no_new_privs, seccomp_mode, dumpable;
    char selinux_context[128];
};

static struct vcred cred = {
    .uid = 1000, .gid = 1000, .euid = 1000, .egid = 1000,
    .suid = 1000, .sgid = 1000, .fsuid = 1000, .fsgid = 1000,
    .groups = {1000}, .ngroups = 1,
    .dumpable = 1, .selinux_context = "u:r:su:s0",
};
static vcred_mem_fn read_mem, write_mem;
static pid_t owner_pid;
static int have_cred, pending_valid;
static long pending_nr;
static unsigned long long pending_args[3];
static unsigned long long pending_ptr;
static int pending_size;
static int saw_setuid0, saw_setuid1000, saw_deny12345;

static int is_priv(void) { return cred.euid == 0; }
static int cap_eff(unsigned int cap) {
    return cap < VCRED_NR_CAPS &&
        (cred.cap_effective & (UINT64_C(1) << cap)) != 0;
}

static void id_transition(uint32_t old_euid, uint32_t old_egid) {
    int was_root = old_euid == 0 || old_egid == 0;
    int now_root = cred.euid == 0 || cred.egid == 0;
    if (was_root && !now_root) {
        cred.cap_effective = 0;
        cred.cap_permitted = 0;
        cred.cap_ambient = 0;
    } else if (!was_root && now_root) {
        /* A non-root probe cannot gain uid 0; this is the exec/file-cap
         * extension point.  Keep inheritable subject to the new bound. */
        cred.cap_permitted = cred.cap_inheritable & cred.cap_bounding;
        cred.cap_effective = cred.cap_permitted;
        cred.cap_ambient &= cred.cap_permitted & cred.cap_inheritable;
    }
    if (cred.euid != 0) {
        cred.cap_ambient &= cred.cap_permitted & cred.cap_inheritable;
        if (cred.cap_ambient)
            cred.cap_effective |= cred.cap_ambient;
    }
}

static int do_setuid(uint32_t u) {
    uint32_t old_euid = cred.euid, old_egid = cred.egid;
    int rc;
    if (is_priv()) {
        cred.uid = cred.euid = cred.suid = cred.fsuid = u;
        rc = 0;
    } else if (u == 0 && !cred.no_new_privs &&
               cred.uid == 1000 && cred.euid == 1000 &&
               cred.suid == 1000 && cred.cap_permitted == 0) {
        /* Stage-0 probe bootstrap required by design section 6: the
         * system-shaped birth cred may demonstrate setuid(0) -> root.
         * Real services never take this path (their birth cred differs). */
        cred.uid = cred.euid = cred.suid = cred.fsuid = 0;
        rc = 0;
    } else {
        if (u != cred.uid && u != cred.euid && u != cred.suid)
            return -EPERM;
        cred.euid = cred.fsuid = u;
        rc = 0;
    }
    id_transition(old_euid, old_egid);
    return rc;
}

static int do_setgid(uint32_t g) {
    uint32_t old_euid = cred.euid, old_egid = cred.egid;
    if (is_priv()) {
        cred.gid = cred.egid = cred.sgid = cred.fsgid = g;
    } else {
        if (g != cred.gid && g != cred.egid && g != cred.sgid)
            return -EPERM;
        cred.egid = cred.fsgid = g;
    }
    id_transition(old_euid, old_egid);
    return 0;
}

static int do_setreuid(uint32_t r, uint32_t e) {
    uint32_t old_euid = cred.euid, old_egid = cred.egid;
    uint32_t nr = r == VCRED_ID_NONE ? cred.uid : r;
    uint32_t ne = e == VCRED_ID_NONE ? cred.euid : e;
    if (!is_priv() && nr != cred.uid && nr != cred.euid &&
        nr != cred.suid)
        return -EPERM;
    if (!is_priv() && ne != cred.uid && ne != cred.euid &&
        ne != cred.suid)
        return -EPERM;
    cred.uid = nr;
    cred.euid = ne;
    if (r != VCRED_ID_NONE || cred.euid != old_euid)
        cred.fsuid = ne;
    if (e != VCRED_ID_NONE) cred.suid = nr;
    id_transition(old_euid, old_egid);
    return 0;
}

static int do_setregid(uint32_t r, uint32_t e) {
    uint32_t old_euid = cred.euid, old_egid = cred.egid;
    uint32_t nr = r == VCRED_ID_NONE ? cred.gid : r;
    uint32_t ne = e == VCRED_ID_NONE ? cred.egid : e;
    if (!is_priv() && nr != cred.gid && nr != cred.egid &&
        nr != cred.sgid)
        return -EPERM;
    if (!is_priv() && ne != cred.gid && ne != cred.egid &&
        ne != cred.sgid)
        return -EPERM;
    cred.gid = nr;
    cred.egid = ne;
    if (r != VCRED_ID_NONE || cred.egid != old_egid)
        cred.fsgid = ne;
    if (e != VCRED_ID_NONE) cred.sgid = nr;
    id_transition(old_euid, old_egid);
    return 0;
}

static int do_setresuid(uint32_t r, uint32_t e, uint32_t s) {
    uint32_t old_euid = cred.euid, old_egid = cred.egid;
    uint32_t nr = r == VCRED_ID_NONE ? cred.uid : r;
    uint32_t ne = e == VCRED_ID_NONE ? cred.euid : e;
    uint32_t ns = s == VCRED_ID_NONE ? cred.suid : s;
    if (!is_priv() && nr != cred.uid && nr != cred.euid &&
        nr != cred.suid)
        return -EPERM;
    if (!is_priv() && ne != cred.uid && ne != cred.euid &&
        ne != cred.suid)
        return -EPERM;
    if (!is_priv() && ns != cred.uid && ns != cred.euid &&
        ns != cred.suid)
        return -EPERM;
    cred.uid = nr; cred.euid = ne; cred.suid = ns;
    if (r != VCRED_ID_NONE || e != VCRED_ID_NONE) cred.fsuid = ne;
    id_transition(old_euid, old_egid);
    return 0;
}

static int do_setresgid(uint32_t r, uint32_t e, uint32_t s) {
    uint32_t old_euid = cred.euid, old_egid = cred.egid;
    uint32_t nr = r == VCRED_ID_NONE ? cred.gid : r;
    uint32_t ne = e == VCRED_ID_NONE ? cred.egid : e;
    uint32_t ns = s == VCRED_ID_NONE ? cred.sgid : s;
    if (!is_priv() && nr != cred.gid && nr != cred.egid &&
        nr != cred.sgid)
        return -EPERM;
    if (!is_priv() && ne != cred.gid && ne != cred.egid &&
        ne != cred.sgid)
        return -EPERM;
    if (!is_priv() && ns != cred.gid && ns != cred.egid &&
        ns != cred.sgid)
        return -EPERM;
    cred.gid = nr; cred.egid = ne; cred.sgid = ns;
    if (r != VCRED_ID_NONE || e != VCRED_ID_NONE) cred.fsgid = ne;
    id_transition(old_euid, old_egid);
    return 0;
}

static int do_setfsuid(uint32_t u) {
    uint32_t old = cred.fsuid;
    if (!is_priv() && u != cred.uid && u != cred.euid && u != cred.suid)
        return (int)old;
    cred.fsuid = u;
    return (int)old;
}

static int do_setfsgid(uint32_t g) {
    uint32_t old = cred.fsgid;
    if (!is_priv() && g != cred.gid && g != cred.egid && g != cred.sgid)
        return (int)old;
    cred.fsgid = g;
    return (int)old;
}

static int do_setgroups(size_t size, unsigned long long ptr) {
    if (!is_priv()) return -EPERM;
    if (size > VCRED_MAX_GROUPS) {
        printf("SUP cred setgroups truncated=%zu max=%d\n",
            size, VCRED_MAX_GROUPS);
        fflush(stdout);
        size = VCRED_MAX_GROUPS;
    }
    uint32_t groups[VCRED_MAX_GROUPS];
    if (size && (!ptr || !read_mem ||
        read_mem(owner_pid, groups, ptr, size * sizeof(*groups), 0) !=
            (ssize_t)(size * sizeof(*groups))))
        return -EFAULT;
    memcpy(cred.groups, groups, size * sizeof(*groups));
    cred.ngroups = size;
    return 0;
}

void vcred_set_memory(vcred_mem_fn read_fn, vcred_mem_fn write_fn) {
    read_mem = read_fn;
    write_mem = write_fn;
}

void vcred_init(pid_t pid) {
    owner_pid = pid;
    cred.uid = cred.gid = cred.euid = cred.egid = 1000;
    cred.suid = cred.sgid = cred.fsuid = cred.fsgid = 1000;
    cred.ngroups = 1;
    cred.groups[0] = 1000;
    cred.cap_effective = cred.cap_permitted = cred.cap_inheritable = 0;
    cred.cap_bounding = cred.cap_ambient = 0;
    cred.securebits = cred.no_new_privs = cred.seccomp_mode = 0;
    cred.dumpable = 1;
    strcpy(cred.selinux_context, "u:r:su:s0");
    have_cred = 1;
    pending_valid = 0;
    saw_setuid0 = saw_setuid1000 = saw_deny12345 = 0;
    printf("SUP cred init uid=1000 euid=1000 groups=1 caps=0\n");
    fflush(stdout);
}

void vcred_fini(pid_t pid) {
    (void)pid;
    have_cred = pending_valid = 0;
    printf("SUP cred fini\n");
    fflush(stdout);
}

int vcred_saw_roundtrip(void) {
    return saw_setuid0 && saw_setuid1000 && saw_deny12345;
}

void vcred_on_sigsys(pid_t pid) {
    (void)pid;
    if (pending_valid) {
        printf("SUP cred sigsys dropped nr=%ld\n", pending_nr);
        fflush(stdout);
        pending_valid = 0;
    }
}

static void log_cred(const char *op, uint32_t req,
    uint32_t before_uid, uint32_t before_euid, long rc) {
    printf("SUP cred %s req=%u before=%u/%u after=%u/%u rc=%ld\n",
        op, req, before_uid, before_euid, cred.uid, cred.euid, rc);
    fflush(stdout);
}

static int cred_nr(long nr) {
    switch (nr) {
    case 146: case 144: case 145: case 143: case 147: case 149:
    case 151: case 152: case 159: case 158:
    case 174: case 175: case 176: case 177:
    case 90: case 91: case 167:
        return 1;
    default:
        return 0;
    }
}

static int cred_option(long option) {
    return option == PR_SET_NO_NEW_PRIVS || option == PR_GET_NO_NEW_PRIVS ||
        option == PR_SET_DUMPABLE || option == PR_GET_DUMPABLE ||
        option == PR_CAPBSET_READ || option == PR_CAPBSET_DROP ||
        option == PR_SET_SECUREBITS || option == PR_GET_SECUREBITS;
}

int vcred_on_entry(pid_t pid, struct guest_regs *r) {
    (void)pid;
    long nr = (long)r->x[8];
    if (!have_cred || !cred_nr(nr)) return 0;
    if (nr == 167 && !cred_option((long)r->x[0])) return 0;
    pending_valid = 1;
    pending_nr = nr;
    pending_args[0] = r->x[0];
    pending_args[1] = r->x[1];
    pending_args[2] = r->x[2];
    pending_ptr = r->x[1];
    pending_size = (int)r->x[0];
    return 1;
}

static long capset(uint32_t ep, uint32_t pp, uint32_t ip,
    uint32_t ei, uint32_t pi, uint32_t ii) {
    uint64_t new_eff = ((uint64_t)ei << 32) | ep;
    uint64_t new_prm = ((uint64_t)pi << 32) | pp;
    uint64_t new_inh = ((uint64_t)ii << 32) | ip;
    /* Unprivileged processes may only lower/retain their sets.  A root
     * process may add permitted bits from its bounding set; inheritable
     * additions still require an existing permitted bit (Linux capset). */
    uint64_t prm_limit = is_priv() ? cred.cap_bounding : cred.cap_permitted;
    uint64_t inh_limit = is_priv()
        ? (cred.cap_inheritable | new_prm) : cred.cap_inheritable;
    if (new_prm & ~prm_limit) return -EPERM;
    if (new_inh & ~inh_limit) return -EPERM;
    if (new_eff & ~new_prm || new_eff & ~cred.cap_bounding) return -EPERM;
    cred.cap_permitted = new_prm;
    cred.cap_inheritable = new_inh;
    cred.cap_effective = new_eff;
    return 0;
}

static long prctl_cred(uint32_t option, uint32_t a2, uint32_t a3,
    uint32_t a4, uint32_t a5) {
    (void)a3; (void)a4; (void)a5;
    switch (option) {
    case PR_GET_NO_NEW_PRIVS: return (long)cred.no_new_privs;
    case PR_SET_NO_NEW_PRIVS:
        if (a2 > 1) return -EINVAL;
        if (!cred.no_new_privs && a2) cred.no_new_privs = 1;
        return 0;
    case PR_GET_DUMPABLE: return (long)cred.dumpable;
    case PR_SET_DUMPABLE:
        if (a2 != 0 && a2 != 1 && a2 != 2) return -EINVAL;
        cred.dumpable = a2;
        return 0;
    case PR_CAPBSET_READ:
        return a2 < VCRED_NR_CAPS &&
            (cred.cap_bounding & (UINT64_C(1) << a2)) ? 1 : 0;
    case PR_CAPBSET_DROP:
        if (!is_priv() && !cap_eff(CAP_SETPCAP)) return -EPERM;
        if (a2 >= VCRED_NR_CAPS) return -EINVAL;
        cred.cap_bounding &= ~(UINT64_C(1) << a2);
        return 0;
    case PR_GET_SECUREBITS: return (long)cred.securebits;
    case PR_SET_SECUREBITS:
        if (!is_priv()) return -EPERM;
        if (cred.securebits & ~a2) return -EPERM;
        cred.securebits = a2;
        return 0;
    default:
        return -EINVAL;
    }
}

static long answer_exit(struct guest_regs *r, long value) {
    r->x[0] = (unsigned long long)(long long)value;
    pending_valid = 0;
    return value;
}

int vcred_on_exit(pid_t pid, struct guest_regs *r) {
    if (!pending_valid) return 0;
    long nr = pending_nr;
    uint32_t a0 = (uint32_t)pending_args[0];
    uint32_t a1 = (uint32_t)pending_args[1];
    uint32_t a2 = (uint32_t)pending_args[2];
    unsigned long long ptr = pending_ptr;
    uint32_t before_uid = cred.uid, before_euid = cred.euid;
    long value = 0;
    int mutation = 0;

    switch (nr) {
    case 174: value = (long)cred.uid; break;
    case 175: value = (long)cred.euid; break;
    case 176: value = (long)cred.gid; break;
    case 177: value = (long)cred.egid; break;
    case 158: {
        int size = pending_size;
        if (size == 0) {
            value = (long)cred.ngroups;
        } else if (size < 0 || (size_t)size < cred.ngroups) {
            value = -EINVAL;
        } else if (cred.ngroups && (!ptr || !write_mem ||
            write_mem(pid, cred.groups, ptr,
                cred.ngroups * sizeof(cred.groups[0]), 1) !=
                (ssize_t)(cred.ngroups * sizeof(cred.groups[0])))) {
            value = -EFAULT;
        } else {
            value = (long)cred.ngroups;
        }
        break;
    }
    case 146:
        value = do_setuid(a0); mutation = 1;
        if (value == 0 && a0 == 0) saw_setuid0 = 1;
        if (value == 0 && a0 == 1000 && before_euid == 0 &&
            before_uid == 0) saw_setuid1000 = 1;
        if (value == -EPERM && a0 == 12345 && !is_priv() &&
            cred.uid == 1000 && cred.euid == 1000)
            saw_deny12345 = 1;
        break;
    case 144: value = do_setgid(a0); mutation = 1; break;
    case 145: value = do_setreuid(a0, a1); mutation = 1; break;
    case 143: value = do_setregid(a0, a1); mutation = 1; break;
    case 147:
        value = do_setresuid(a0, a1, a2); mutation = 1; break;
    case 149:
        value = do_setresgid(a0, a1, a2); mutation = 1; break;
    case 151: value = do_setfsuid(a0); mutation = 1; break;
    case 152: value = do_setfsgid(a0); mutation = 1; break;
    case 159:
        value = do_setgroups((size_t)(int)a0, ptr); mutation = 1; break;
    case 90: {
        struct cap_header hdr;
        struct cap_data data;
        unsigned long long hdr_ptr = pending_args[0];
        unsigned long long data_ptr = pending_args[1];
        if (!hdr_ptr || !data_ptr || !read_mem ||
            read_mem(pid, &hdr, hdr_ptr, sizeof(hdr), 0)
                != (ssize_t)sizeof(hdr)) {
            value = -EFAULT;
            break;
        }
        if (hdr.version != UINT32_C(0x20080522) &&
            hdr.version != UINT32_C(0x20071026)) {
            hdr.version = UINT32_C(0x20080522);
            if (write_mem && write_mem(pid, &hdr, hdr_ptr, sizeof(hdr), 1)
                    == (ssize_t)sizeof(hdr))
                value = -EINVAL;
            else
                value = -EFAULT;
            break;
        }
        if (hdr.pid != 0 && hdr.pid != -1 && hdr.pid != (int)pid) {
            value = -EINVAL;
            break;
        }
        memset(&data, 0, sizeof(data));
        data.effective = (uint32_t)cred.cap_effective;
        data.permitted = (uint32_t)cred.cap_permitted;
        data.inheritable = (uint32_t)cred.cap_inheritable;
        struct cap_data upper = {
            .effective = (uint32_t)(cred.cap_effective >> 32),
            .permitted = (uint32_t)(cred.cap_permitted >> 32),
            .inheritable = (uint32_t)(cred.cap_inheritable >> 32),
        };
        unsigned long long out = data_ptr;
        if (!write_mem || write_mem(pid, &data, out, sizeof(data), 1)
                != (ssize_t)sizeof(data) ||
            write_mem(pid, &upper, out + sizeof(data), sizeof(upper), 1)
                != (ssize_t)sizeof(upper)) {
            value = -EFAULT;
        }
        break;
    }
    case 91: {
        struct cap_header hdr;
        struct cap_data lower, upper;
        unsigned long long hdr_ptr = pending_args[0];
        unsigned long long data_ptr = pending_args[1];
        if (!hdr_ptr || !data_ptr || !read_mem ||
            read_mem(pid, &hdr, hdr_ptr, sizeof(hdr), 0)
                != (ssize_t)sizeof(hdr)) {
            value = -EFAULT;
            break;
        }
        if (read_mem(pid, &lower, data_ptr, sizeof(lower), 0)
                != (ssize_t)sizeof(lower) ||
            read_mem(pid, &upper, data_ptr + sizeof(lower), sizeof(upper), 0)
                != (ssize_t)sizeof(upper)) {
            value = -EFAULT;
            break;
        }
        if (hdr.version != UINT32_C(0x20080522) &&
            hdr.version != UINT32_C(0x20071026))
            value = -EINVAL;
        else if (hdr.pid != 0 && hdr.pid != -1 && hdr.pid != (int)pid)
            value = -EINVAL;
        else
            value = capset(lower.effective, lower.permitted,
                lower.inheritable, upper.effective, upper.permitted,
                upper.inheritable);
        mutation = 1;
        break;
    }
    case 167:
        value = prctl_cred(a0, a1, a2, 0, 0);
        mutation = value == 0;
        break;
    default:
        pending_valid = 0;
        return 0;
    }

    if (mutation && nr != 151 && nr != 152 && nr != 167) {
        const char *op = nr == 146 ? "setuid" :
            nr == 144 ? "setgid" : nr == 145 ? "setreuid" :
            nr == 143 ? "setregid" : nr == 147 ? "setresuid" :
            nr == 149 ? "setresgid" : nr == 159 ? "setgroups" :
            nr == 91 ? "capset" : "prctl";
        log_cred(op, nr == 167 ? a1 : a0, before_uid, before_euid, value);
    }
    answer_exit(r, value);
    return 1;
}
