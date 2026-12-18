#include "vcred.h"
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

#define MEM_SIZE 4096
/* >4GB on purpose: guest pointers must survive pending storage
 * untruncated (arm64 addresses exceed 32 bits). */
#define MEM_BASE 0x100010000ULL
struct cap_header { uint32_t version; int pid; };
struct cap_data { uint32_t effective, permitted, inheritable; };
static unsigned char mem[MEM_SIZE];
static int checks;

static ssize_t mem_xfer(pid_t pid, void *local, unsigned long long remote,
    size_t len, int write_to_guest) {
    (void)pid;
    assert(remote >= MEM_BASE);
    size_t off = (size_t)(remote - MEM_BASE);
    assert(off <= MEM_SIZE && len <= MEM_SIZE - off);
    if (write_to_guest) memcpy(mem + off, local, len);
    else memcpy(local, mem + off, len);
    return (ssize_t)len;
}

static long call(long nr, unsigned long long a0, unsigned long long a1,
    unsigned long long a2) {
    struct guest_regs r;
    memset(&r, 0, sizeof(r));
    r.x[0] = a0; r.x[1] = a1; r.x[2] = a2; r.x[8] = nr;
    assert(vcred_on_entry(42, &r));
    assert(vcred_on_exit(42, &r));
    checks++;
    return (long long)r.x[0];
}

static void reset(void) {
    vcred_init(42);
    memset(mem, 0, sizeof(mem));
}

static void test_roundtrip(void) {
    reset();
    assert(call(174, 0, 0, 0) == 1000);
    assert(call(175, 0, 0, 0) == 1000);
    assert(call(176, 0, 0, 0) == 1000);
    assert(call(177, 0, 0, 0) == 1000);
    assert(call(146, 0, 0, 0) == 0);
    assert(call(174, 0, 0, 0) == 0);
    assert(call(175, 0, 0, 0) == 0);
    assert(call(144, 0, 0, 0) == 0);
    assert(call(177, 0, 0, 0) == 0);
    assert(call(146, 1000, 0, 0) == 0);
    assert(call(174, 0, 0, 0) == 1000);
    assert(call(146, 12345, 0, 0) == -EPERM);
    assert(call(174, 0, 0, 0) == 1000);
    assert(vcred_saw_roundtrip());
}

static void test_groups_and_fsids(void) {
    reset();
    assert(call(158, 0, 0, 0) == 1);
    assert(call(158, 1, MEM_BASE, 0) == 1);
    uint32_t groups[3] = {10, 20, 30};
    memcpy(mem, groups, sizeof(groups));
    assert(call(159, 2, MEM_BASE, 0) == -EPERM);
    assert(call(146, 0, 0, 0) == 0);
    assert(call(159, 3, MEM_BASE, 0) == 0);
    assert(call(158, 3, MEM_BASE + 32, 0) == 3);
    assert(memcmp(mem + 32, groups, sizeof(groups)) == 0);
    assert(call(159, 65, MEM_BASE, 0) == 0);
    assert(call(158, 0, 0, 0) == 64);
    assert(call(152, 0, 0, 0) == 1000);
    assert(call(146, 1000, 0, 0) == 0);
    assert(call(151, 12345, 0, 0) == 1000);
    assert(call(151, 1000, 0, 0) == 1000);
}

static void test_capabilities(void) {
    reset();
    struct cap_header *hdr = (void *)mem;
    struct cap_data *lo = (void *)(mem + sizeof(*hdr));
    struct cap_data *hi = (void *)(mem + sizeof(*hdr) + sizeof(*lo));
    hdr->version = UINT32_C(0x20080522); hdr->pid = 0;
    assert(call(90, MEM_BASE, MEM_BASE + 8, 0) == 0);
    assert(lo->effective == 0 && lo->permitted == 0 && hi->effective == 0);
    assert(call(146, 0, 0, 0) == 0);
    assert(call(167, 38, 1, 0) == 0);
    assert(call(167, 39, 0, 0) == 1);
    assert(call(167, 38, 0, 0) == 0);
    assert(call(167, 39, 0, 0) == 1);
    assert(call(167, 4, 1, 0) == 0);
    assert(call(167, 3, 0, 0) == 1);
    assert(call(167, 28, 0, 0) == 0);
    assert(call(167, 27, 0, 0) == 0);
    assert(call(167, 23, 0, 0) == 0);
    assert(call(167, 24, 0, 0) == 0);
    assert(call(167, 23, 0, 0) == 0);
    lo->effective = 1; lo->permitted = 1;
    assert(call(91, MEM_BASE, MEM_BASE + 8, 0) == -EPERM);
    lo->effective = lo->permitted = 0;
    assert(call(91, MEM_BASE, MEM_BASE + 8, 0) == 0);
    assert(call(90, MEM_BASE, MEM_BASE + 8, 0) == 0);
    assert(lo->effective == 0 && lo->permitted == 0);
    hdr->version = 1;
    assert(call(90, MEM_BASE, MEM_BASE + 8, 0) == -EINVAL);
    assert(hdr->version == UINT32_C(0x20080522));
    assert(call(146, 1000, 0, 0) == 0);
    assert(call(167, 24, 0, 0) == -EPERM);
}

static void test_saved_ids_and_pending(void) {
    reset();
    assert(call(167, 38, 1, 0) == 0);
    assert(call(146, 0, 0, 0) == -EPERM);
    assert(call(146, 1000, 0, 0) == 0);
    /* Recreate the unrestricted birth state for saved-id checks. */
    reset();
    assert(call(146, 0, 0, 0) == 0);
    struct guest_regs r;
    memset(&r, 0, sizeof(r));
    r.x[0] = 1000; r.x[1] = 1000; r.x[2] = UINT32_MAX; r.x[8] = 147;
    assert(vcred_on_entry(42, &r));
    assert(vcred_on_exit(42, &r) && r.x[0] == 0);
    checks++;
    assert(call(174, 0, 0, 0) == 1000);
    assert(call(145, UINT32_MAX, 0, 0) == 0);
    assert(call(175, 0, 0, 0) == 0);
    assert(call(145, UINT32_MAX, 1000, 0) == 0);
    assert(call(146, 12345, 0, 0) == -EPERM);
    assert(call(175, 0, 0, 0) == 1000);
    r.x[8] = 174;
    assert(vcred_on_entry(42, &r));
    vcred_on_sigsys(42);
    r.x[0] = 999;
    assert(vcred_on_exit(42, &r) == 0);
    assert(r.x[0] == 999);
    checks++;
}

int main(void) {
    vcred_set_memory(mem_xfer, mem_xfer);
    test_roundtrip();
    test_groups_and_fsids();
    test_capabilities();
    test_saved_ids_and_pending();
    printf("vcred tests PASS (%d checks)\n", checks);
    return 0;
}
