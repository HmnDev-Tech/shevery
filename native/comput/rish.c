/* Minimal Termux-side transport for Shevery's existing Binder rish service.
 * No Android runtime or app_process is launched inside PRoot. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <termios.h>
#include <unistd.h>
#include <fcntl.h>

static volatile sig_atomic_t interrupted;
static struct termios saved;
static bool raw;
static void restore(void) {
    if (raw) tcsetattr(STDIN_FILENO, TCSANOW, &saved);
}
static void interrupt(int sig) { interrupted = sig; }
static bool write_all(int fd, const void *p, size_t n) {
    const char *b = p;
    while (n) {
        ssize_t r = write(fd, b, n);
        if (r < 0 && errno == EINTR && !interrupted) continue;
        if (r <= 0) return false;
        b += r; n -= (size_t)r;
    }
    return true;
}
static bool read_all(int fd, void *p, size_t n) {
    char *b = p;
    while (n) {
        ssize_t r = read(fd, b, n);
        if (r < 0 && errno == EINTR && !interrupted) continue;
        if (r <= 0) return false;
        b += r; n -= (size_t)r;
    }
    return true;
}
static bool put_int(int fd, uint32_t value) {
    uint32_t net = htonl(value);
    return write_all(fd, &net, sizeof(net));
}
static bool get_int(int fd, uint32_t *value) {
    uint32_t net;
    if (!read_all(fd, &net, sizeof(net))) return false;
    *value = ntohl(net);
    return true;
}
static int connect_bridge(void) {
    const char *name = getenv("SHEVERY_RISH_SOCKET");
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    if (!name || !*name || strlen(name) >= sizeof(addr.sun_path) - 1) {
        fprintf(stderr, "rish: no active Shevery Termux session. Restart the terminal.\n");
        return -1;
    }
    memcpy(addr.sun_path + 1, name, strlen(name));
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;
    if (connect(fd, (struct sockaddr *)&addr,
                (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name))) < 0) {
        perror("rish: cannot connect to Shevery");
        close(fd); return -1;
    }
    struct ucred peer;
    socklen_t peer_len = sizeof(peer);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &peer_len) < 0 ||
        peer.uid != getuid()) {
        fprintf(stderr, "rish: unexpected Shevery endpoint owner\n");
        close(fd); return -1;
    }
    struct timeval timeout = {.tv_sec = 15};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout));
    return fd;
}
static bool send_request(int fd, unsigned char tty, const int fds[3], int argc, char **argv) {
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int) * 3)]; } ancillary = {0};
    struct iovec iov = {.iov_base = &tty, .iov_len = 1};
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1,
                         .msg_control = ancillary.bytes, .msg_controllen = sizeof(ancillary.bytes)};
    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET; cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int) * 3);
    memcpy(CMSG_DATA(cmsg), fds, sizeof(int) * 3);
    if (sendmsg(fd, &msg, MSG_NOSIGNAL) != 1 || !put_int(fd, (uint32_t)argc)) return false;
    for (int i = 0; i < argc; ++i) {
        size_t n = strlen(argv[i]);
        if (n > 65536 || !put_int(fd, (uint32_t)n) || !write_all(fd, argv[i], n)) return false;
    }
    return true;
}
static bool update_size(int sock, int tty_fd, struct winsize *previous) {
    if (tty_fd < 0) return true;
    struct winsize size = {0};
    if (ioctl(tty_fd, TIOCGWINSZ, &size) < 0 || !size.ws_row || !size.ws_col) return true;
    if (!memcmp(&size, previous, sizeof(size))) return true;
    *previous = size;
    unsigned char command = 1;
    return write_all(sock, &command, 1) && put_int(sock, size.ws_row) &&
           put_int(sock, size.ws_col) && put_int(sock, size.ws_xpixel) && put_int(sock, size.ws_ypixel);
}
static bool report_status(int sock, uint32_t *status) {
    uint32_t length;
    if (!get_int(sock, status) || !get_int(sock, &length) || length > 4096) return false;
    char message[4097];
    if (!read_all(sock, message, length)) return false;
    if (length) {
        message[length] = 0;
        fprintf(stderr, "rish: %s\n", message);
    }
    return true;
}
int main(int argc, char **argv) {
    if (argc > 129) { fprintf(stderr, "rish: too many arguments\n"); return 2; }
    size_t total = 0;
    for (int i = 1; i < argc; ++i) {
        size_t length = strlen(argv[i]);
        if (length > 65536 || total + length > 131072) {
            fprintf(stderr, "rish: argument list too large\n"); return 2;
        }
        total += length;
    }
    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa = {.sa_handler = interrupt};
    sigemptyset(&sa.sa_mask);
    sigaction(SIGINT, &sa, NULL); sigaction(SIGTERM, &sa, NULL); sigaction(SIGHUP, &sa, NULL);
    atexit(restore);
    int sock = connect_bridge();
    if (sock < 0) return 1;
    int in[2], out[2], err[2];
    if (pipe2(in, O_CLOEXEC) || pipe2(out, O_CLOEXEC) || pipe2(err, O_CLOEXEC)) {
        perror("rish: pipe"); return 1;
    }
    unsigned char tty = (isatty(0) ? 1 : 0) | (isatty(1) ? 2 : 0) | (isatty(2) ? 4 : 0);
    if (!(tty & 2)) tty &= (unsigned char)~4;
    int tty_fd = (tty & 1) ? 0 : (tty & 2) ? 1 : (tty & 4) ? 2 : -1;
    int passed[] = {in[0], out[1], err[1]};
    if (!send_request(sock, tty, passed, argc - 1, argv + 1)) {
        fprintf(stderr, "rish: failed to send request\n"); return 1;
    }
    close(in[0]); close(out[1]); close(err[1]);
    uint32_t status = 1;
    if (!report_status(sock, &status)) { fprintf(stderr, "rish: no response from Shevery\n"); return 1; }
    if (status) return 1;
    if (argc == 1 && tty == 7) {
        fprintf(stderr, "rish: connected to Shevery. Type exit to return to Termux.\n");
    }
    if (tty == 7 && tcgetattr(0, &saved) == 0) {
        struct termios mode = saved;
        cfmakeraw(&mode);
        raw = tcsetattr(0, TCSANOW, &mode) == 0;
    }
    struct winsize previous = {0};
    unsigned char buffer[4096], queued[4096];
    size_t pending = 0, offset = 0;
    if (fcntl(in[1], F_SETFL, O_NONBLOCK) == -1) {
        perror("rish: nonblocking stdin"); return 1;
    }
    bool input = true, stdout_open = true, stderr_open = !(tty & 4);
    if (!stderr_open) close(err[0]);
    while ((stdout_open || stderr_open) && !interrupted) {
        if (!update_size(sock, tty_fd, &previous)) break;
        struct pollfd fds[] = {
            {.fd = input && !pending ? 0 : -1, .events = POLLIN},
            {.fd = stdout_open ? out[0] : -1, .events = POLLIN},
            {.fd = stderr_open ? err[0] : -1, .events = POLLIN},
            {.fd = sock, .events = POLLIN},
            {.fd = input && pending ? in[1] : -1, .events = POLLOUT}
        };
        int ready = poll(fds, 5, 100);
        if (ready < 0 && errno == EINTR) continue;
        if (ready < 0 || fds[3].revents) break;
        // Drain remote output before accepting more local input.
        for (int i = 1; i <= 2; ++i) {
            if (!fds[i].revents) continue;
            ssize_t n = read(fds[i].fd, buffer, sizeof(buffer));
            if (n > 0 && !write_all(i, buffer, (size_t)n)) goto disconnected;
            if (n <= 0) {
                close(fds[i].fd);
                if (i == 1) stdout_open = false; else stderr_open = false;
            }
        }
        if (input && pending && fds[4].revents) {
            ssize_t n = write(in[1], queued + offset, pending);
            if (n > 0) { pending -= (size_t)n; offset += (size_t)n; }
            else if (n < 0 && errno != EAGAIN && errno != EINTR) {
                close(in[1]); input = false;
            }
        }
        if (input && !pending && fds[0].revents && (stdout_open || stderr_open)) {
            ssize_t n = read(0, queued, sizeof(queued));
            if (n <= 0) {
                close(in[1]); input = false;
            } else {
                offset = 0; pending = (size_t)n;
            }
        }
    }
    if (input) close(in[1]);
    if (stdout_open || stderr_open || interrupted) goto disconnected;
    {
        unsigned char finish = 0;
        if (!write_all(sock, &finish, 1) || !report_status(sock, &status)) {
            fprintf(stderr, "rish: failed to obtain remote exit status\n"); return 1;
        }
        return status <= 255 ? (int)status : 1;
    }
disconnected:
    fprintf(stderr, "rish: disconnected from Shevery\n");
    return interrupted ? 128 + interrupted : 1;
}
