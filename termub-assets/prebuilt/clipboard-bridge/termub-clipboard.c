/*
 * termub-clipboard - Bidirectional text clipboard bridge for the TermUB desktop.
 *
 * Runs INSIDE the packaged Ubuntu guest as a Wayland client of the nested
 * Lomiri compositor (the same socket the desktop applications use). It
 * connects to the Android host's abstract local socket and keeps the Wayland
 * selection and the Android clipboard in sync:
 *
 *   - A text frame from Android becomes the Wayland selection (the bridge
 *     creates a wl_data_source and serves the text to desktop applications).
 *   - A selection owned by a desktop application is read through
 *     wl_data_offer.receive and sent to Android as a text frame.
 *
 * The socket framing is deliberately simple and extensible:
 *
 *   u8 type (1 = UTF-8 text; 2 reserved for file lists later)
 *   u8 reserved[3]
 *   u32 length (little-endian payload byte count)
 *   payload
 *
 * Content comparison suppresses echo loops: a clipboard value that is already
 * the bridge's last synchronized value is never sent back to its origin.
 *
 * Copyright (c) TermUB Contributors
 * SPDX-License-Identifier: MIT
 */

#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <sys/socket.h>
#include <sys/un.h>

#include <wayland-client.h>

#define CLIP_FRAME_HEADER 8u
#define CLIP_TYPE_TEXT 1u
#define CLIP_MAX_TEXT (4u * 1024u * 1024u)
#define DEFAULT_SOCKET "termub-desktop-clipboard"
#define DEFAULT_CAPTURE_SOCKET "termub-clipboard-capture"
#define READ_TIMEOUT_MS 3000u
#define READ_MAX_BYTES (CLIP_MAX_TEXT + 1u)

struct offer_info {
    struct wl_data_offer *offer;
    char **mimes;
    size_t mime_count;
    struct offer_info *next;
    bool selection;
};

struct read_job {
    bool active;
    int fd;
    struct wl_data_offer *offer;
    unsigned char *data;
    size_t length;
    size_t capacity;
    uint64_t deadline_ms;
};

struct clipboard {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_seat *seat;
    struct wl_data_device_manager *manager;
    struct wl_data_device *device;
    struct wl_data_source *own_source;

    struct offer_info *offers;
    struct read_job read_job;

    /* Last value synchronized in either direction. */
    char *last_text;
    size_t last_length;
    bool have_last;
    bool saw_nonempty_selection;

    /* Abstract Android socket. */
    int sock;
    char socket_name[108];
    unsigned char *inbuf;
    size_t inlen;
    size_t incap;

    /* Local capture intake from the preloaded application shim. */
    int cap_listen;
    int cap_client;
    char cap_socket_name[108];
    unsigned char *cap_inbuf;
    size_t cap_inlen;
    size_t cap_incap;

    /* Latest text waiting to go to Android (only the newest clipboard value matters). */
    unsigned char *outbuf;
    size_t outlen;
    size_t outoff;

    bool debug;
};

static volatile sig_atomic_t g_running = 1;

static void on_signal(int signo)
{
    (void) signo;
    g_running = 0;
}

static uint64_t now_ms(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t) ts.tv_sec * 1000u + (uint64_t) ts.tv_nsec / 1000000u;
}

static void log_msg(struct clipboard *c, const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    fputs("termub-clipboard: ", stderr);
    vfprintf(stderr, fmt, ap);
    fputc('\n', stderr);
    va_end(ap);
    fflush(stderr);
    (void) c;
}

/* ------------------------------------------------------------------ Wayland offers */

static struct offer_info *offer_find(struct clipboard *c, struct wl_data_offer *offer)
{
    struct offer_info *info;
    for (info = c->offers; info; info = info->next) {
        if (info->offer == offer) return info;
    }
    return NULL;
}

static void offer_free(struct clipboard *c, struct offer_info *info, bool destroy_offer)
{
    struct offer_info **link = &c->offers;
    while (*link) {
        if (*link == info) {
            *link = info->next;
            break;
        }
        link = &(*link)->next;
    }
    for (size_t i = 0; i < info->mime_count; i++) free(info->mimes[i]);
    free(info->mimes);
    if (destroy_offer && info->offer) wl_data_offer_destroy(info->offer);
    free(info);
}

static void read_job_cancel(struct clipboard *c)
{
    if (!c->read_job.active) return;
    if (c->read_job.fd >= 0) close(c->read_job.fd);
    if (c->read_job.offer) wl_data_offer_destroy(c->read_job.offer);
    free(c->read_job.data);
    memset(&c->read_job, 0, sizeof(c->read_job));
    c->read_job.fd = -1;
}

static int mime_rank(const char *mime)
{
    if (!mime) return 0;
    if (strcasecmp(mime, "text/plain;charset=utf-8") == 0) return 5;
    if (strcasecmp(mime, "text/plain;charset=UTF-8") == 0) return 4;
    if (strcasecmp(mime, "UTF8_STRING") == 0) return 3;
    if (strcasecmp(mime, "text/plain") == 0) return 2;
    if (strcasecmp(mime, "STRING") == 0) return 1;
    return 0;
}

static const char *offer_best_text_mime(struct offer_info *info)
{
    const char *best = NULL;
    int best_rank = 0;
    for (size_t i = 0; i < info->mime_count; i++) {
        int rank = mime_rank(info->mimes[i]);
        if (rank > best_rank) {
            best_rank = rank;
            best = info->mimes[i];
        }
    }
    return best;
}

/* ------------------------------------------------------------------ Android socket */

static int connect_android_socket(struct clipboard *c)
{
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    size_t name_len = strlen(c->socket_name);
    if (name_len > sizeof(addr.sun_path) - 2)
        name_len = sizeof(addr.sun_path) - 2;
    memcpy(addr.sun_path + 1, c->socket_name, name_len);
    socklen_t len = (socklen_t) (offsetof(struct sockaddr_un, sun_path) + 1 + name_len);

    if (connect(fd, (struct sockaddr *) &addr, len) != 0) {
        close(fd);
        return -1;
    }
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags >= 0) fcntl(fd, F_SETFL, flags | O_NONBLOCK);
    c->sock = fd;
    log_msg(c, "connected to Android clipboard socket");
    return 0;
}

static void queue_to_android(struct clipboard *c, const unsigned char *text, size_t len)
{
    if (len > CLIP_MAX_TEXT) return;
    if (c->outbuf) {
        /* Replace an unsent older clipboard value; only the newest matters. */
        free(c->outbuf);
        c->outbuf = NULL;
    }
    size_t total = CLIP_FRAME_HEADER + len;
    unsigned char *frame = malloc(total);
    if (!frame) return;
    frame[0] = CLIP_TYPE_TEXT;
    frame[1] = frame[2] = frame[3] = 0;
    frame[4] = (unsigned char) (len & 0xFFu);
    frame[5] = (unsigned char) ((len >> 8) & 0xFFu);
    frame[6] = (unsigned char) ((len >> 16) & 0xFFu);
    frame[7] = (unsigned char) ((len >> 24) & 0xFFu);
    if (len) memcpy(frame + CLIP_FRAME_HEADER, text, len);
    c->outbuf = frame;
    c->outlen = total;
    c->outoff = 0;
}

static void flush_to_android(struct clipboard *c)
{
    if (c->sock < 0 || !c->outbuf) return;
    while (c->outoff < c->outlen) {
        ssize_t n = write(c->sock, c->outbuf + c->outoff, c->outlen - c->outoff);
        if (n > 0) {
            c->outoff += (size_t) n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            return;
        } else {
            log_msg(c, "clipboard socket write failed: %s", strerror(errno));
            close(c->sock);
            c->sock = -1;
            return;
        }
    }
    free(c->outbuf);
    c->outbuf = NULL;
    c->outlen = c->outoff = 0;
}

/* ------------------------------------------------------------------ selection source */

static void source_send(void *data, struct wl_data_source *source, const char *mime,
                        int32_t fd)
{
    (void) mime;
    (void) source;
    struct clipboard *c = data;
    if (c->last_text && c->last_length > 0) {
        size_t off = 0;
        while (off < c->last_length) {
            ssize_t n = write(fd, c->last_text + off, c->last_length - off);
            if (n > 0) {
                off += (size_t) n;
            } else if (n < 0 && errno == EINTR) {
                continue;
            } else {
                break;
            }
        }
    }
    close(fd);
}

static void source_target(void *data, struct wl_data_source *source, const char *mime)
{
    (void) data;
    (void) source;
    (void) mime;
}

static void source_cancelled(void *data, struct wl_data_source *source)
{
    struct clipboard *c = data;
    if (c->own_source == source) c->own_source = NULL;
    wl_data_source_destroy(source);
}

static const struct wl_data_source_listener source_listener = {
    .target = source_target,
    .send = source_send,
    .cancelled = source_cancelled,
};

static bool set_synchronized_text(struct clipboard *c, const char *text, size_t len)
{
    if (c->have_last && c->last_length == len &&
        (len == 0 || memcmp(c->last_text, text, len) == 0)) {
        if (c->debug) log_msg(c, "clipboard value unchanged (%zu bytes); not syncing", len);
        return false;
    }
    char *copy = malloc(len + 1);
    if (!copy) return false;
    if (len) memcpy(copy, text, len);
    copy[len] = '\0';
    free(c->last_text);
    c->last_text = copy;
    c->last_length = len;
    c->have_last = true;
    return true;
}

static void apply_android_text(struct clipboard *c, const char *text, size_t len)
{
    if (!c->manager || !c->device || !c->seat) {
        log_msg(c, "wayland clipboard unavailable; dropping Android clipboard (%zu bytes)", len);
        return;
    }
    if (c->have_last && c->last_length == len &&
        (len == 0 || memcmp(c->last_text, text, len) == 0)) {
        if (c->debug) log_msg(c, "Android clipboard value unchanged (%zu bytes); not syncing", len);
        return;
    }
    char *copy = malloc(len + 1);
    if (!copy) return;
    if (len) memcpy(copy, text, len);
    copy[len] = '\0';
    free(c->last_text);
    c->last_text = copy;
    c->last_length = len;
    c->have_last = true;

    struct wl_data_source *source = wl_data_device_manager_create_data_source(c->manager);
    if (!source) {
        free(copy);
        c->last_text = NULL;
        c->last_length = 0;
        c->have_last = false;
        return;
    }
    wl_data_source_add_listener(source, &source_listener, c);
    wl_data_source_offer(source, "text/plain;charset=utf-8");
    wl_data_source_offer(source, "text/plain;charset=UTF-8");
    wl_data_source_offer(source, "text/plain");
    wl_data_source_offer(source, "UTF8_STRING");
    wl_data_source_offer(source, "STRING");
    c->own_source = source;
    /* Mir/QtMir accepts serial 0 for a non-pointer clipboard owner. */
    wl_data_device_set_selection(c->device, source, 0);
    wl_display_flush(c->display);
    log_msg(c, "Android clipboard -> desktop selection (%zu bytes)", len);
}

static void apply_desktop_text(struct clipboard *c, const char *text, size_t len)
{
    if (len > CLIP_MAX_TEXT) {
        log_msg(c, "desktop clipboard too large (%zu bytes); ignored", len);
        return;
    }
    if (!set_synchronized_text(c, text, len)) return;
    queue_to_android(c, (const unsigned char *) text, len);
    flush_to_android(c);
    log_msg(c, "desktop selection -> Android clipboard (%zu bytes)", len);
    if (c->debug && len) {
        size_t show = len < 80 ? len : 80;
        fprintf(stderr, "termub-clipboard: preview: %.*s\n", (int) show, text);
        fflush(stderr);
    }
}

/* ------------------------------------------------------------------ reading offers */

static void read_job_finish(struct clipboard *c)
{
    if (!c->read_job.active) return;
    /* Null-terminate for convenient handling without changing the byte count. */
    if (c->read_job.data) {
        if (c->read_job.length + 1 > c->read_job.capacity) {
            unsigned char *grown = realloc(c->read_job.data, c->read_job.length + 1);
            if (grown) {
                c->read_job.data = grown;
                c->read_job.capacity = c->read_job.length + 1;
            }
        }
        if (c->read_job.data && c->read_job.length < c->read_job.capacity)
            c->read_job.data[c->read_job.length] = '\0';
    }
    const char *text = c->read_job.data ? (const char *) c->read_job.data : "";
    size_t len = c->read_job.length;
    if (c->read_job.fd >= 0) close(c->read_job.fd);
    if (c->read_job.offer) wl_data_offer_destroy(c->read_job.offer);
    unsigned char *data = c->read_job.data;
    memset(&c->read_job, 0, sizeof(c->read_job));
    c->read_job.fd = -1;
    apply_desktop_text(c, text, len);
    free(data);
}

static void read_job_start(struct clipboard *c, struct wl_data_offer *offer, const char *mime)
{
    read_job_cancel(c);
    int fds[2];
    if (pipe2(fds, O_CLOEXEC | O_NONBLOCK) != 0) {
        log_msg(c, "pipe failed: %s", strerror(errno));
        return;
    }
    wl_data_offer_receive(offer, mime, fds[1]);
    close(fds[1]);
    wl_display_flush(c->display);
    c->read_job.active = true;
    c->read_job.fd = fds[0];
    c->read_job.offer = offer;
    c->read_job.data = NULL;
    c->read_job.length = 0;
    c->read_job.capacity = 0;
    c->read_job.deadline_ms = now_ms() + READ_TIMEOUT_MS;
}

static void read_job_pump(struct clipboard *c)
{
    if (!c->read_job.active) return;
    unsigned char buf[8192];
    for (;;) {
        ssize_t n = read(c->read_job.fd, buf, sizeof(buf));
        if (n > 0) {
            if (c->read_job.length + (size_t) n > READ_MAX_BYTES) {
                log_msg(c, "desktop clipboard exceeds %u bytes; ignored", CLIP_MAX_TEXT);
                read_job_cancel(c);
                return;
            }
            size_t need = c->read_job.length + (size_t) n;
            if (need > c->read_job.capacity) {
                size_t cap = c->read_job.capacity ? c->read_job.capacity : 4096;
                while (cap < need) cap *= 2;
                unsigned char *grown = realloc(c->read_job.data, cap);
                if (!grown) {
                    read_job_cancel(c);
                    return;
                }
                c->read_job.data = grown;
                c->read_job.capacity = cap;
            }
            memcpy(c->read_job.data + c->read_job.length, buf, (size_t) n);
            c->read_job.length += (size_t) n;
        } else if (n == 0) {
            read_job_finish(c);
            return;
        } else if (errno == EINTR) {
            continue;
        } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
            return;
        } else {
            log_msg(c, "clipboard pipe read failed: %s", strerror(errno));
            read_job_cancel(c);
            return;
        }
    }
}

/* ------------------------------------------------------------------ offer listeners */

static void data_offer_offer(void *data, struct wl_data_offer *offer, const char *mime)
{
    struct clipboard *c = data;
    (void) c;
    struct offer_info *info = offer_find(c, offer);
    if (!info) return;
    char *copy = strdup(mime ? mime : "");
    if (!copy) return;
    char **grown = realloc(info->mimes, (info->mime_count + 1) * sizeof(char *));
    if (!grown) {
        free(copy);
        return;
    }
    info->mimes = grown;
    info->mimes[info->mime_count++] = copy;
}

static const struct wl_data_offer_listener data_offer_listener = {
    .offer = data_offer_offer,
};

/* ------------------------------------------------------------------ data device */

static void data_device_data_offer(void *data, struct wl_data_device *device,
                                   struct wl_data_offer *offer)
{
    struct clipboard *c = data;
    (void) device;
    struct offer_info *info = calloc(1, sizeof(*info));
    if (!info) return;
    info->offer = offer;
    info->next = c->offers;
    c->offers = info;
    wl_data_offer_add_listener(offer, &data_offer_listener, c);
}

static void data_device_enter(void *data, struct wl_data_device *device, uint32_t serial,
                              struct wl_surface *surface, wl_fixed_t x, wl_fixed_t y,
                              struct wl_data_offer *offer)
{
    (void) data;
    (void) device;
    (void) serial;
    (void) surface;
    (void) x;
    (void) y;
    (void) offer;
}

static void data_device_leave(void *data, struct wl_data_device *device)
{
    (void) data;
    (void) device;
}

static void data_device_motion(void *data, struct wl_data_device *device, uint32_t time,
                               wl_fixed_t x, wl_fixed_t y)
{
    (void) data;
    (void) device;
    (void) time;
    (void) x;
    (void) y;
}

static void data_device_drop(void *data, struct wl_data_device *device)
{
    (void) data;
    (void) device;
}

static void data_device_selection(void *data, struct wl_data_device *device,
                                  struct wl_data_offer *offer)
{
    struct clipboard *c = data;
    (void) device;
    if (!offer) {
        read_job_cancel(c);
        if (c->saw_nonempty_selection) {
            c->saw_nonempty_selection = false;
            apply_desktop_text(c, "", 0);
        }
        return;
    }
    struct offer_info *info = offer_find(c, offer);
    if (!info) {
        /* No mime list arrived: destroy it so it cannot leak. */
        wl_data_offer_destroy(offer);
        return;
    }
    info->selection = true;
    const char *mime = offer_best_text_mime(info);
    if (!mime) {
        offer_free(c, info, true);
        return;
    }
    c->saw_nonempty_selection = true;
    /* Keep the offer alive inside the read job; remove its metadata only. */
    read_job_start(c, offer, mime);
    offer_free(c, info, false);
}

static const struct wl_data_device_listener data_device_listener = {
    .data_offer = data_device_data_offer,
    .enter = data_device_enter,
    .leave = data_device_leave,
    .motion = data_device_motion,
    .drop = data_device_drop,
    .selection = data_device_selection,
};

/* ------------------------------------------------------------------ frames from Android */

static void consume_android_frames(struct clipboard *c)
{
    if (c->sock < 0) return;
    unsigned char buf[8192];
    for (;;) {
        ssize_t n = read(c->sock, buf, sizeof(buf));
        if (n > 0) {
            if (c->inlen + (size_t) n > c->incap) {
                size_t cap = c->incap ? c->incap : 4096;
                while (cap < c->inlen + (size_t) n) cap *= 2;
                unsigned char *grown = realloc(c->inbuf, cap);
                if (!grown) {
                    close(c->sock);
                    c->sock = -1;
                    return;
                }
                c->inbuf = grown;
                c->incap = cap;
            }
            memcpy(c->inbuf + c->inlen, buf, (size_t) n);
            c->inlen += (size_t) n;
        } else if (n == 0) {
            log_msg(c, "Android clipboard socket closed");
            close(c->sock);
            c->sock = -1;
            return;
        } else if (errno == EINTR) {
            continue;
        } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
            break;
        } else {
            log_msg(c, "Android clipboard socket read failed: %s", strerror(errno));
            close(c->sock);
            c->sock = -1;
            return;
        }
    }
    while (c->inlen >= CLIP_FRAME_HEADER) {
        unsigned type = c->inbuf[0];
        uint32_t len = (uint32_t) c->inbuf[4] | ((uint32_t) c->inbuf[5] << 8) |
                       ((uint32_t) c->inbuf[6] << 16) | ((uint32_t) c->inbuf[7] << 24);
        if (len > CLIP_MAX_TEXT) {
            log_msg(c, "invalid clipboard frame length %u; dropping connection", len);
            close(c->sock);
            c->sock = -1;
            c->inlen = 0;
            return;
        }
        if (c->inlen < CLIP_FRAME_HEADER + (size_t) len) break;
        if (type == CLIP_TYPE_TEXT) {
            char *text = malloc(len + 1);
            if (text) {
                if (len) memcpy(text, c->inbuf + CLIP_FRAME_HEADER, len);
                text[len] = '\0';
                apply_android_text(c, text, len);
                free(text);
            }
        } else if (c->debug) {
            log_msg(c, "ignoring clipboard frame type %u (%u bytes)", type, len);
        }
        size_t used = CLIP_FRAME_HEADER + (size_t) len;
        memmove(c->inbuf, c->inbuf + used, c->inlen - used);
        c->inlen -= used;
    }
}

/* ------------------------------------------------------------------ capture intake */

static int open_capture_listener(struct clipboard *c)
{
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) {
        log_msg(c, "capture socket create failed: %s", strerror(errno));
        return -1;
    }
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t name_len = strlen(c->cap_socket_name);
    if (name_len + 1 > sizeof(addr.sun_path)) {
        log_msg(c, "capture socket name too long");
        close(fd);
        return -1;
    }
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, c->cap_socket_name, name_len);
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len);
    if (bind(fd, (struct sockaddr *)&addr, addr_len) != 0) {
        log_msg(c, "capture socket bind failed: %s", strerror(errno));
        close(fd);
        return -1;
    }
    if (listen(fd, 16) != 0) {
        log_msg(c, "capture socket listen failed: %s", strerror(errno));
        close(fd);
        return -1;
    }
    return fd;
}

static void close_capture_client(struct clipboard *c)
{
    if (c->cap_client >= 0) close(c->cap_client);
    c->cap_client = -1;
    c->cap_inlen = 0;
}

static void accept_capture_client(struct clipboard *c)
{
    if (c->cap_client >= 0) return;
    int fd = accept4(c->cap_listen, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (fd < 0) return;
    c->cap_client = fd;
    c->cap_inlen = 0;
}

static void consume_capture_frames(struct clipboard *c)
{
    unsigned char buf[8192];
    bool eof = false;
    for (;;) {
        ssize_t n = read(c->cap_client, buf, sizeof(buf));
        if (n > 0) {
            if (c->cap_inlen + (size_t)n > c->cap_incap) {
                size_t cap = c->cap_incap ? c->cap_incap : 4096;
                size_t need = c->cap_inlen + (size_t)n;
                while (cap < need) cap *= 2;
                unsigned char *grown = realloc(c->cap_inbuf, cap);
                if (!grown) {
                    close_capture_client(c);
                    return;
                }
                c->cap_inbuf = grown;
                c->cap_incap = cap;
            }
            memcpy(c->cap_inbuf + c->cap_inlen, buf, (size_t)n);
            c->cap_inlen += (size_t)n;
        } else if (n == 0) {
            eof = true;
            break;
        } else if (errno == EINTR) {
            continue;
        } else if (errno == EAGAIN || errno == EWOULDBLOCK) {
            break;
        } else {
            close_capture_client(c);
            return;
        }
    }
    while (c->cap_inlen >= CLIP_FRAME_HEADER) {
        unsigned type = c->cap_inbuf[0];
        uint32_t len = (uint32_t)c->cap_inbuf[4] | ((uint32_t)c->cap_inbuf[5] << 8) |
                       ((uint32_t)c->cap_inbuf[6] << 16) | ((uint32_t)c->cap_inbuf[7] << 24);
        if (len > CLIP_MAX_TEXT) {
            log_msg(c, "invalid capture frame length %u; dropping connection", len);
            close_capture_client(c);
            return;
        }
        if (c->cap_inlen < CLIP_FRAME_HEADER + (size_t)len) break;
        if (type == CLIP_TYPE_TEXT) {
            char *text = malloc(len + 1);
            if (text) {
                if (len) memcpy(text, c->cap_inbuf + CLIP_FRAME_HEADER, len);
                text[len] = '\0';
                apply_desktop_text(c, text, len);
                free(text);
            }
        }
        size_t used = CLIP_FRAME_HEADER + (size_t)len;
        memmove(c->cap_inbuf, c->cap_inbuf + used, c->cap_inlen - used);
        c->cap_inlen -= used;
    }
    if (eof) close_capture_client(c);
}

/* ------------------------------------------------------------------ registry */

static void registry_global(void *data, struct wl_registry *registry, uint32_t name,
                            const char *interface, uint32_t version)
{
    struct clipboard *c = data;
    if (c->debug) log_msg(c, "global %s v%u", interface, version);
    if (strcmp(interface, wl_seat_interface.name) == 0) {
        if (!c->seat)
            c->seat = wl_registry_bind(registry, name, &wl_seat_interface,
                                       version < 3 ? version : 3);
    } else if (strcmp(interface, wl_data_device_manager_interface.name) == 0) {
        if (!c->manager)
            c->manager = wl_registry_bind(registry, name, &wl_data_device_manager_interface,
                                          version < 3 ? version : 3);
    }
}

static void registry_global_remove(void *data, struct wl_registry *registry, uint32_t name)
{
    (void) data;
    (void) registry;
    (void) name;
}

static const struct wl_registry_listener registry_listener = {
    .global = registry_global,
    .global_remove = registry_global_remove,
};

static int connect_wayland(struct clipboard *c)
{
    c->display = wl_display_connect(NULL);
    if (!c->display) {
        log_msg(c, "cannot connect to Lomiri Wayland socket (WAYLAND_DISPLAY)");
        return -1;
    }
    c->registry = wl_display_get_registry(c->display);
    wl_registry_add_listener(c->registry, &registry_listener, c);
    wl_display_roundtrip(c->display);
    wl_display_roundtrip(c->display);
    if (!c->seat || !c->manager) {
        log_msg(c, "compositor lacks %s%s; clipboard unavailable",
                c->seat ? "" : "wl_seat ", c->manager ? "" : "wl_data_device_manager");
        return -1;
    }
    c->device = wl_data_device_manager_get_data_device(c->manager, c->seat);
    if (!c->device) {
        log_msg(c, "could not create wl_data_device");
        return -1;
    }
    wl_data_device_add_listener(c->device, &data_device_listener, c);
    wl_display_roundtrip(c->display);
    log_msg(c, "Wayland clipboard client ready (wl_data_device_manager v3)");
    return 0;
}

int main(void)
{
    struct clipboard c;
    memset(&c, 0, sizeof(c));
    c.sock = -1;
    c.read_job.fd = -1;
    c.cap_listen = -1;
    c.cap_client = -1;
    const char *sock = getenv("TERMUB_CLIPBOARD_SOCKET");
    strncpy(c.socket_name, sock && *sock ? sock : DEFAULT_SOCKET, sizeof(c.socket_name) - 1);
    const char *capsock = getenv("TERMUB_CLIPBOARD_CAPTURE_SOCKET");
    strncpy(c.cap_socket_name, capsock && *capsock ? capsock : DEFAULT_CAPTURE_SOCKET,
            sizeof(c.cap_socket_name) - 1);
    c.debug = getenv("TERMUB_CLIPBOARD_DEBUG") != NULL;
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGPIPE, SIG_IGN);

    if (connect_wayland(&c) != 0) return 1;
    c.cap_listen = open_capture_listener(&c);
    if (c.cap_listen >= 0)
        log_msg(&c, "capture intake listening (%s)", c.cap_socket_name);

    uint64_t next_socket_try = 0;
    while (g_running) {
        if (c.sock < 0 && now_ms() >= next_socket_try) {
            if (connect_android_socket(&c) != 0) next_socket_try = now_ms() + 1000u;
            else flush_to_android(&c);
        }
        read_job_pump(&c);

        while (wl_display_prepare_read(c.display) != 0) {
            wl_display_dispatch_pending(c.display);
        }
        struct pollfd pfds[5];
        int nfds = 1;
        pfds[0].fd = wl_display_get_fd(c.display);
        pfds[0].events = POLLIN;
        int sock_idx = -1, read_idx = -1, cap_listen_idx = -1, cap_client_idx = -1;
        if (c.sock >= 0) {
            sock_idx = nfds;
            pfds[nfds].fd = c.sock;
            pfds[nfds].events = POLLIN | (c.outbuf ? POLLOUT : 0);
            nfds++;
        }
        if (c.read_job.active) {
            read_idx = nfds;
            pfds[nfds].fd = c.read_job.fd;
            pfds[nfds].events = POLLIN;
            nfds++;
        }
        if (c.cap_listen >= 0) {
            cap_listen_idx = nfds;
            pfds[nfds].fd = c.cap_listen;
            pfds[nfds].events = POLLIN;
            nfds++;
        }
        if (c.cap_client >= 0) {
            cap_client_idx = nfds;
            pfds[nfds].fd = c.cap_client;
            pfds[nfds].events = POLLIN;
            nfds++;
        }
        if (wl_display_flush(c.display) < 0 && errno != EAGAIN) {
            log_msg(&c, "Wayland display connection lost");
            break;
        }

        int timeout = -1;
        if (c.sock < 0) {
            uint64_t now = now_ms();
            timeout = now >= next_socket_try ? 0 : (int) (next_socket_try - now);
            if (timeout > 1000) timeout = 1000;
        } else if (c.outbuf) {
            timeout = 100;
        }
        if (c.read_job.active) {
            uint64_t now = now_ms();
            int remain = c.read_job.deadline_ms > now
                ? (int) (c.read_job.deadline_ms - now) : 0;
            if (timeout < 0 || remain < timeout) timeout = remain;
        }

        int ret = poll(pfds, (nfds_t) nfds, timeout);
        if (ret > 0 && (pfds[0].revents & POLLIN)) {
            wl_display_read_events(c.display);
            wl_display_dispatch_pending(c.display);
        } else {
            wl_display_cancel_read(c.display);
        }

        if (ret > 0) {
            if (sock_idx >= 0) {
                if (pfds[sock_idx].revents & (POLLIN | POLLHUP | POLLERR))
                    consume_android_frames(&c);
                if (c.sock >= 0 && (pfds[sock_idx].revents & POLLOUT))
                    flush_to_android(&c);
            }
            if (read_idx >= 0 && (pfds[read_idx].revents & (POLLIN | POLLHUP | POLLERR)))
                read_job_pump(&c);
            if (cap_listen_idx >= 0 &&
                (pfds[cap_listen_idx].revents & (POLLIN | POLLERR)))
                accept_capture_client(&c);
            if (cap_client_idx >= 0 &&
                (pfds[cap_client_idx].revents & (POLLIN | POLLHUP | POLLERR)))
                consume_capture_frames(&c);
        }

        if (c.read_job.active && now_ms() >= c.read_job.deadline_ms) {
            log_msg(&c, "timed out reading desktop clipboard");
            read_job_cancel(&c);
        }
        flush_to_android(&c);
    }

    read_job_cancel(&c);
    while (c.offers) offer_free(&c, c.offers, true);
    if (c.own_source) {
        wl_data_source_destroy(c.own_source);
        c.own_source = NULL;
    }
    if (c.device) wl_data_device_destroy(c.device);
    if (c.manager) wl_data_device_manager_destroy(c.manager);
    if (c.seat) wl_seat_destroy(c.seat);
    if (c.registry) wl_registry_destroy(c.registry);
    if (c.display) wl_display_disconnect(c.display);
    if (c.sock >= 0) close(c.sock);
    if (c.cap_client >= 0) close(c.cap_client);
    if (c.cap_listen >= 0) close(c.cap_listen);
    if (c.inbuf) free(c.inbuf);
    if (c.cap_inbuf) free(c.cap_inbuf);
    if (c.outbuf) free(c.outbuf);
    if (c.last_text) free(c.last_text);
    return 0;
}
