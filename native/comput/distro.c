/* Launch a Linux rootfs as a sibling of the embedded Termux PRoot, not inside
 * its ptrace tree. This is an app-UID-only PTY transport, never a root service. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <sys/stat.h>
#include <unistd.h>

static volatile sig_atomic_t stopping;
static void stop(int sig) { stopping = sig; }
static int status_code(int status) {
    return WIFEXITED(status) ? WEXITSTATUS(status) : WIFSIGNALED(status) ? 128 + WTERMSIG(status) : 1;
}
static int address(struct sockaddr_un *addr) {
    const char *name = getenv("SHEVERY_DISTRO_SOCKET");
    if (!name || !*name || strlen(name) >= sizeof(addr->sun_path) - 1) return -1;
    memset(addr, 0, sizeof(*addr));
    addr->sun_family = AF_UNIX;
    memcpy(addr->sun_path + 1, name, strlen(name));
    return (int)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name));
}
static int socket_for(int listening) {
    struct sockaddr_un addr;
    int len = address(&addr);
    if (len < 0) return -1;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    int result = listening ? bind(fd, (void *)&addr, (socklen_t)len) :
                             connect(fd, (void *)&addr, (socklen_t)len);
    if (result < 0 || (listening && listen(fd, 4) < 0)) {
        close(fd);
        return -1;
    }
    return fd;
}
static int send_fds(int fd) {
    int fds[] = {0, 1, 2};
    char byte = 'U';
    struct iovec iov = {.iov_base = &byte, .iov_len = 1};
    union { struct cmsghdr align; char data[CMSG_SPACE(sizeof(fds))]; } control = {0};
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = control.data,
                         .msg_controllen = sizeof(control.data)};
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(fds));
    memcpy(CMSG_DATA(cmsg), fds, sizeof(fds));
    return sendmsg(fd, &msg, MSG_NOSIGNAL) == 1 ? 0 : -1;
}
static int receive_fds(int fd, int fds[3]) {
    char byte;
    struct iovec iov = {.iov_base = &byte, .iov_len = 1};
    union { struct cmsghdr align; char data[CMSG_SPACE(sizeof(int) * 3)]; } control = {0};
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = control.data,
                         .msg_controllen = sizeof(control.data)};
    ssize_t n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
    if (n != 1) return -1;
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    if (!cmsg || cmsg->cmsg_level != SOL_SOCKET || cmsg->cmsg_type != SCM_RIGHTS) return -1;
    size_t count = (cmsg->cmsg_len - CMSG_LEN(0)) / sizeof(int);
    if (count > 3) count = 3;
    memcpy(fds, CMSG_DATA(cmsg), count * sizeof(int));
    return byte == 'U' && count == 3 && !(msg.msg_flags & MSG_CTRUNC) ? 0 : -1;
}
static int reply(int fd, int code) {
    unsigned char value = (unsigned char)code;
    return send(fd, &value, 1, MSG_NOSIGNAL) == 1 ? 0 : -1;
}
static void child_lifetime(pid_t parent) {
    if (prctl(PR_SET_PDEATHSIG, SIGTERM) < 0 || getppid() != parent) _exit(1);
    signal(SIGTERM, SIG_DFL);
    signal(SIGHUP, SIG_DFL);
    signal(SIGINT, SIG_DFL);
    signal(SIGQUIT, SIG_DFL);
    signal(SIGPIPE, SIG_DFL);
}
static pid_t launch_login(int fd, const char *root, const char *proot, int listener) {
    struct ucred peer;
    socklen_t len = sizeof(peer);
    struct timeval timeout = {.tv_sec = 3};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    int fds[3] = {-1, -1, -1};
    pid_t group = -1, result = -1;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) == 0 &&
        peer.uid == getuid() && getsid(peer.pid) == getsid(0)) group = getpgid(peer.pid);
    if (group <= 0 || receive_fds(fd, fds) < 0) goto done;
    struct stat st;
    if (stat(root, &st) < 0 || !S_ISDIR(st.st_mode)) {
        dprintf(fds[2], "Ubuntu is not installed. Run proot-distro install ubuntu first.\n");
        goto done;
    }
    pid_t parent = getpid();
    result = fork();
    if (result == 0) {
        child_lifetime(parent);
        if (setpgid(0, group) < 0) _exit(1);
        close(listener);
        close(fd);
        for (int i = 0; i < 3; i++) {
            if (dup2(fds[i], i) < 0) _exit(1);
        }
        for (int i = 0; i < 3; i++) close(fds[i]);
        // The guest sees a clean Linux environment; host loader variables are
        // retained only by PRoot itself. Never expose Shevery's rish socket.
        char *const args[] = {(char *)proot, "--kill-on-exit", "--link2symlink", "-0", "-r", (char *)root,
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "-w", "/root",
            "/usr/bin/env", "-i", "HOME=/root", "USER=root", "LOGNAME=root",
            "SHELL=/bin/bash", "LANG=C.UTF-8", "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "/bin/bash", "--login", "-i", NULL};
        execv(proot, args);
        perror("Unable to start Ubuntu");
        _exit(127);
    }
    if (result > 0) (void)setpgid(result, group);
done:
    for (int i = 0; i < 3; i++) if (fds[i] >= 0) close(fds[i]);
    return result;
}
static int supervise(int argc, char **argv) {
    if (argc < 5) return 2;
    int listener = socket_for(1);
    if (listener < 0) {
        // Retain the existing Termux experience even if distro setup is unavailable.
        perror("Comput distro bridge unavailable");
        execv(argv[3], argv + 3);
        return 127;
    }
    struct sigaction sa = {.sa_handler = stop};
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGHUP, &sa, NULL);
    signal(SIGINT, SIG_IGN);
    signal(SIGQUIT, SIG_IGN);
    signal(SIGPIPE, SIG_IGN);
    pid_t parent = getpid(), outer = fork(), login = -1;
    if (outer == 0) {
        child_lifetime(parent);
        close(listener);
        execv(argv[3], argv + 3);
        _exit(127);
    }
    if (outer < 0) { close(listener); return 1; }
    int active = -1, outer_status = 0;
    while (!stopping) {
        int s;
        pid_t exited = waitpid(outer, &outer_status, WNOHANG);
        if (exited == outer || (exited < 0 && errno != EINTR)) break;
        if (login > 0 && waitpid(login, &s, WNOHANG) == login) {
            if (active >= 0) { reply(active, status_code(s)); close(active); }
            login = -1;
            active = -1;
        }
        struct pollfd p[] = {{.fd = listener, .events = POLLIN},
                            {.fd = active, .events = POLLIN}};
        int ready = poll(p, 2, 100);
        if (ready < 0 && errno != EINTR) break;
        if (ready <= 0) continue;
        if (active >= 0 && p[1].revents) {
            // The caller disappeared (or sent an unexpected message).
            close(active);
            active = -1;
            if (login > 0) kill(login, SIGTERM);
        }
        if (p[0].revents & POLLIN) {
            int fd = accept4(listener, NULL, NULL, SOCK_CLOEXEC);
            if (fd < 0) continue;
            if (login > 0) { reply(fd, 1); close(fd); continue; }
            login = launch_login(fd, argv[2], argv[3], listener);
            if (login < 0) { reply(fd, 1); close(fd); }
            else active = fd;
        }
    }
    if (login > 0) kill(login, SIGTERM);
    if (active >= 0) close(active);
    close(listener);
    if (stopping) kill(outer, SIGTERM);
    return stopping ? 128 + stopping : status_code(outer_status);
}
static int login(void) {
    int fd = socket_for(0);
    if (fd < 0) {
        fprintf(stderr, "Comput distro bridge unavailable; restart the built-in Termux session.\n");
        return 1;
    }
    struct ucred peer;
    socklen_t len = sizeof(peer);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) < 0 || peer.uid != getuid()) {
        close(fd);
        return 1;
    }
    // The foreground guest handles Ctrl-C. This waiting client must stay alive.
    signal(SIGINT, SIG_IGN);
    signal(SIGQUIT, SIG_IGN);
    if (send_fds(fd) < 0) { close(fd); return 1; }
    unsigned char code = 1;
    ssize_t n;
    do { n = read(fd, &code, 1); } while (n < 0 && errno == EINTR);
    close(fd);
    if (n != 1 || code != 0) {
        if (n != 1) fprintf(stderr, "Comput distro session disconnected.\n");
        return n == 1 ? code : 1;
    }
    return 0;
}
int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "login")) return login();
    if (argc >= 5 && !strcmp(argv[1], "supervise")) return supervise(argc, argv);
    return 2;
}
