#include <stdio.h>
#include <sys/utsname.h>
int main(void) {
    struct utsname u;
    printf("hello from arm32 guest\n");
    if (uname(&u) == 0)
        printf("uname: %s %s %s %s\n", u.sysname, u.release,
               u.version, u.machine);
    return 0;
}
