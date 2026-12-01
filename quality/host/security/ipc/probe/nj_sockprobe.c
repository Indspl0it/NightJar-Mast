// nj_sockprobe: connect to an abstract Unix socket as the calling user and report what the
// server sends before it closes the connection. The probe never writes to the socket.
//
// Usage: nj_sockprobe <abstract-name> [timeout-ms]
// Output: one JSON line on standard output. Exit 0 when the probe ran (whatever it saw),
// 2 on bad arguments. The host script judges the result.
//
// Built by build_probe.py with the Android NDK as a static executable. Test helper only.

#include <errno.h>
#include <poll.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define DEFAULT_TIMEOUT_MS 3000
#define MAX_TIMEOUT_MS 60000
#define READ_CHUNK 4096

static long long now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000L;
}

static void report(int connected, int connect_errno, long long bytes, int closed_by_peer,
                   int timed_out, int read_errno, long long elapsed_ms) {
    printf("{\"uid\":%u,\"connected\":%s,\"connect_errno\":%d,\"bytes_before_close\":%lld,"
           "\"closed_by_peer\":%s,\"timed_out\":%s,\"read_errno\":%d,\"elapsed_ms\":%lld}\n",
           (unsigned)getuid(), connected ? "true" : "false", connect_errno, bytes,
           closed_by_peer ? "true" : "false", timed_out ? "true" : "false", read_errno, elapsed_ms);
    fflush(stdout);
}

int main(int argc, char **argv) {
    if (argc < 2 || argc > 3) {
        fprintf(stderr, "usage: %s <abstract-name> [timeout-ms]\n", argv[0]);
        return 2;
    }
    const char *name = argv[1];
    size_t name_len = strlen(name);
    struct sockaddr_un addr;
    // One leading zero byte marks the abstract namespace.
    if (name_len == 0 || name_len > sizeof(addr.sun_path) - 1) {
        fprintf(stderr, "abstract name must be 1 to %zu bytes\n", sizeof(addr.sun_path) - 1);
        return 2;
    }
    long timeout_ms = DEFAULT_TIMEOUT_MS;
    if (argc == 3) {
        char *end = NULL;
        errno = 0;
        timeout_ms = strtol(argv[2], &end, 10);
        if (errno != 0 || end == argv[2] || *end != '\0' || timeout_ms <= 0 || timeout_ms > MAX_TIMEOUT_MS) {
            fprintf(stderr, "timeout-ms must be 1 to %d\n", MAX_TIMEOUT_MS);
            return 2;
        }
    }

    long long start = now_ms();
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        report(0, errno, 0, 0, 0, 0, now_ms() - start);
        return 0;
    }
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path + 1, name, name_len);
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len);
    if (connect(fd, (struct sockaddr *)&addr, addr_len) != 0) {
        int err = errno;
        close(fd);
        report(0, err, 0, 0, 0, 0, now_ms() - start);
        return 0;
    }

    char buffer[READ_CHUNK];
    long long bytes = 0;
    int closed_by_peer = 0;
    int timed_out = 0;
    int read_errno = 0;
    long long deadline = start + timeout_ms;
    for (;;) {
        long long left = deadline - now_ms();
        if (left <= 0) {
            timed_out = 1;
            break;
        }
        struct pollfd pfd = {.fd = fd, .events = POLLIN, .revents = 0};
        int ready = poll(&pfd, 1, (int)left);
        if (ready < 0) {
            if (errno == EINTR) {
                continue;
            }
            read_errno = errno;
            break;
        }
        if (ready == 0) {
            timed_out = 1;
            break;
        }
        ssize_t got = read(fd, buffer, sizeof(buffer));
        if (got > 0) {
            // Count only. The content is never printed, so the probe leaks nothing it reads.
            bytes += got;
            continue;
        }
        if (got == 0) {
            closed_by_peer = 1;
            break;
        }
        if (errno == EINTR || errno == EAGAIN) {
            continue;
        }
        read_errno = errno;
        // A reset is the server closing the connection too.
        closed_by_peer = (errno == ECONNRESET || errno == EPIPE);
        break;
    }
    close(fd);
    report(1, 0, bytes, closed_by_peer, timed_out, read_errno, now_ms() - start);
    return 0;
}
