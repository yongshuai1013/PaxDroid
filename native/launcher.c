// PaxDroid service launcher (host side, musl static).
//
// Guest init creates each service's unix socket before exec and
// passes the listening fd via ANDROID_SOCKET_<name>. The Java
// shell cannot hand a raw fd to a child, so this helper does it:
//   launcher name=/host/path/dev/socket/name [...] -- cmd [args...]
// It binds+listens each socket (mode 0666, guest is fake-root),
// exports ANDROID_SOCKET_<name>=<fd>, clears CLOEXEC, then execs.
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/stat.h>

int main(int argc, char **argv) {
    int i = 1;
    for (; i < argc; i++) {
        if (strcmp(argv[i], "--") == 0) { i++; break; }
        char *eq = strchr(argv[i], '=');
        if (!eq) { fprintf(stderr, "launcher: bad spec %s\n", argv[i]); return 2; }
        *eq = 0;
        const char *name = argv[i];
        const char *path = eq + 1;
        if (strcmp(name, "proparea") == 0) {
            // Gingerbread bionic does NOT open /dev/__properties__;
            // it only mmaps the fd named by ANDROID_PROPERTY_WORKSPACE
            // ("fd,size", verified in soju libc.so: no __properties__
            // path string, workspace env present). Hand the prop
            // area file over on a high fd (>=32).
            int pfd = open(path, O_RDWR);
            if (pfd < 0) { perror("launcher proparea"); return 2; }
            // Park the area on a high fd (>=32): low fds are
            // where qemu/guest opens land, and a guest open
            // reusing the workspace number would alias the area.
            int wfd = fcntl(pfd, F_DUPFD, 32);
            if (wfd < 0) { perror("launcher dupfd"); return 2; }
            close(pfd);
            int fl = fcntl(wfd, F_GETFD);
            if (fl >= 0) fcntl(wfd, F_SETFD, fl & ~FD_CLOEXEC);
            char ws[32];
            snprintf(ws, sizeof(ws), "%d,131072", wfd);
            setenv("ANDROID_PROPERTY_WORKSPACE", ws, 1);
            fprintf(stderr, "launcher: proparea fd=%d path=%s\n",
                    wfd, path);
            continue;
        }
        int fd = socket(AF_UNIX, SOCK_STREAM, 0);
        if (fd < 0) { perror("launcher socket"); return 2; }
        struct sockaddr_un un;
        memset(&un, 0, sizeof(un));
        un.sun_family = AF_UNIX;
        if (strlen(path) >= sizeof(un.sun_path)) {
            fprintf(stderr, "launcher: path too long %s\n", path);
            return 2;
        }
        strcpy(un.sun_path, path);
        unlink(path);
        if (bind(fd, (struct sockaddr *)&un, sizeof(un)) < 0) {
            perror("launcher bind"); return 2;
        }
        chmod(path, 0666);
        if (listen(fd, 8) < 0) { perror("launcher listen"); return 2; }
        int fl = fcntl(fd, F_GETFD);
        if (fl >= 0) fcntl(fd, F_SETFD, fl & ~FD_CLOEXEC);
        char envname[128], envval[32];
        snprintf(envname, sizeof(envname), "ANDROID_SOCKET_%s", name);
        snprintf(envval, sizeof(envval), "%d", fd);
        setenv(envname, envval, 1);
        fprintf(stderr, "launcher: socket %s fd=%d path=%s\n",
                name, fd, path);
    }
    if (i >= argc) { fprintf(stderr, "launcher: no command\n"); return 2; }
    execvp(argv[i], &argv[i]);
    perror("launcher exec");
    return 2;
}
