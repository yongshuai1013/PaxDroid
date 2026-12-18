#ifndef PAXDROID_VCRED_H
#define PAXDROID_VCRED_H

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

/* The supervisor's view of arm64 NT_PRSTATUS.  Only x[0..8] are used. */
struct guest_regs {
    unsigned long long x[31];
    unsigned long long sp, pc, pstate;
};

/* Guest memory access is supplied by n64probe so vcred stays testable. */
typedef ssize_t (*vcred_mem_fn)(pid_t pid, void *local,
    unsigned long long remote, size_t len, int write_to_guest);

void vcred_set_memory(vcred_mem_fn read_fn, vcred_mem_fn write_fn);
void vcred_init(pid_t pid);
void vcred_fini(pid_t pid);
int vcred_on_entry(pid_t pid, struct guest_regs *r);
int vcred_on_exit(pid_t pid, struct guest_regs *r);
int vcred_saw_roundtrip(void);
void vcred_on_sigsys(pid_t pid);

#endif
