/*
 * termub-clipboard-shim - Capture desktop app selections for the TermUB clipboard bridge.
 *
 * Lomiri's nested QtMir compositor only delivers wl_data_device.selection to the
 * focused Wayland client, so a background clipboard helper never learns when an
 * application copies text. This shim is preloaded into launcher applications
 * (not the compositor or the clipboard helper). When an application sets a
 * selection, the shim invokes that application's own wl_data_source "send"
 * callback into a memfd at copy time and forwards the resulting UTF-8 text to
 * the clipboard helper's abstract socket. The helper then updates Android's
 * clipboard without stealing the application's Wayland selection.
 *
 * It only intercepts libwayland-client marshal/dispatch entry points; processes
 * that never use Wayland hit none of this code.
 *
 * Copyright (c) TermUB Contributors
 * SPDX-License-Identifier: MIT
 */

#define _GNU_SOURCE

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <wayland-client.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

#define CAPTURE_SOCKET_NAME "termub-clipboard-capture"
#define CLIP_FRAME_HEADER 8u
#define CLIP_TYPE_TEXT 1u
#define CLIP_MAX_TEXT (4u * 1024u * 1024u)

typedef void (*source_send_fn)(void *data, struct wl_data_source *source,
                               const char *mime_type, int32_t fd);

struct source_rec {
    struct wl_proxy *proxy;
    void *data;
    source_send_fn send;
    char best_mime[64];
    int best_rank;
};

static struct source_rec g_sources[64];
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

struct pending_capture {
    bool valid;
    struct wl_proxy *proxy;
    void *data;
    source_send_fn send;
    char mime[64];
};
static struct pending_capture g_pending;
static __thread bool t_in_capture;

static struct wl_proxy *(*real_proxy_marshal_array_flags)(struct wl_proxy *, uint32_t,
    const struct wl_interface *, uint32_t, uint32_t, union wl_argument *);
static int (*real_proxy_add_listener)(struct wl_proxy *,
    void (**)(void), void *);
static const struct wl_interface *(*real_proxy_get_interface)(struct wl_proxy *);

static int (*real_display_dispatch)(struct wl_display *);
static int (*real_display_dispatch_pending)(struct wl_display *);
static int (*real_display_dispatch_queue_pending)(struct wl_display *, struct wl_event_queue *);
static int (*real_display_roundtrip)(struct wl_display *);
static int (*real_display_roundtrip_queue)(struct wl_display *, struct wl_event_queue *);
static int (*real_display_flush)(struct wl_display *);

static bool debug_enabled(void)
{
    static int cached = -1;
    if (cached < 0) {
        const char *v = getenv("TERMUB_CLIPBOARD_SHIM_DEBUG");
        cached = (v && *v && strcmp(v, "0") != 0) ? 1 : 0;
    }
    return cached != 0;
}

static void shim_log(const char *fmt, ...)
{
    if (!debug_enabled()) return;
    va_list ap;
    va_start(ap, fmt);
    fputs("termub-clipboard-shim: ", stderr);
    vfprintf(stderr, fmt, ap);
    fputc('\n', stderr);
    va_end(ap);
}

/* Resolve the real libwayland-client entry point. RTLD_NEXT is not reliable
 * when libwayland-client is loaded into a plugin's local scope (as QtWayland
 * does), so prefer the already-loaded library handle and fall back to the
 * global lookup order. */
static void *resolve_real(const char *name)
{
    static void *wl_handle;
    if (!wl_handle) {
        void *h = dlopen("libwayland-client.so.0", RTLD_LAZY | RTLD_NOLOAD);
        if (!h) h = dlopen("libwayland-client.so.0", RTLD_LAZY | RTLD_LOCAL);
        if (h) wl_handle = h;
    }
    void *sym = wl_handle ? dlsym(wl_handle, name) : NULL;
    if (!sym) sym = dlsym(RTLD_NEXT, name);
    if (!sym) sym = dlsym(RTLD_DEFAULT, name);
    return sym;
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

static const struct wl_interface *proxy_interface(struct wl_proxy *proxy)
{
    if (!proxy) return NULL;
    if (!real_proxy_get_interface)
        real_proxy_get_interface = resolve_real("wl_proxy_get_interface");
    if (!real_proxy_get_interface) return NULL;
    return real_proxy_get_interface(proxy);
}

static void table_remove(struct wl_proxy *proxy)
{
    if (!proxy) return;
    pthread_mutex_lock(&g_lock);
    for (size_t i = 0; i < sizeof(g_sources) / sizeof(g_sources[0]); i++) {
        if (g_sources[i].proxy == proxy) {
            memset(&g_sources[i], 0, sizeof(g_sources[i]));
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
}

static struct source_rec *table_find_slot(struct wl_proxy *proxy)
{
    struct source_rec *empty = NULL;
    for (size_t i = 0; i < sizeof(g_sources) / sizeof(g_sources[0]); i++) {
        if (g_sources[i].proxy == proxy) return &g_sources[i];
        if (!g_sources[i].proxy && !empty) empty = &g_sources[i];
    }
    if (empty) {
        memset(empty, 0, sizeof(*empty));
        empty->proxy = proxy;
    }
    return empty;
}

static void record_listener(struct wl_proxy *proxy, void (**impl)(void), void *data)
{
    if (!proxy || !impl || !impl[1]) return;
    source_send_fn send = NULL;
    memcpy(&send, &impl[1], sizeof(send));
    if (!send) return;
    pthread_mutex_lock(&g_lock);
    struct source_rec *rec = table_find_slot(proxy);
    if (rec) {
        rec->data = data;
        rec->send = send;
    }
    pthread_mutex_unlock(&g_lock);
}

static void record_offer(struct wl_proxy *proxy, const char *mime)
{
    int rank = mime_rank(mime);
    if (rank <= 0 || !proxy) return;
    pthread_mutex_lock(&g_lock);
    struct source_rec *rec = table_find_slot(proxy);
    if (rec && rank > rec->best_rank) {
        snprintf(rec->best_mime, sizeof(rec->best_mime), "%s", mime);
        rec->best_rank = rank;
    }
    pthread_mutex_unlock(&g_lock);
}

static void queue_capture(struct wl_proxy *proxy)
{
    if (!proxy) return;
    struct pending_capture p;
    memset(&p, 0, sizeof(p));
    pthread_mutex_lock(&g_lock);
    for (size_t i = 0; i < sizeof(g_sources) / sizeof(g_sources[0]); i++) {
        struct source_rec *rec = &g_sources[i];
        if (rec->proxy == proxy && rec->send && rec->best_rank > 0) {
            p.proxy = rec->proxy;
            p.data = rec->data;
            p.send = rec->send;
            snprintf(p.mime, sizeof(p.mime), "%s", rec->best_mime);
            p.valid = true;
            break;
        }
    }
    pthread_mutex_unlock(&g_lock);
    if (!p.valid) return;
    /* Only the newest selection matters; an older unsent capture is obsolete. */
    g_pending = p;
}

static bool send_all(int fd, const unsigned char *buf, size_t len)
{
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, buf + sent, len - sent, MSG_NOSIGNAL);
        if (n > 0) {
            sent += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            struct pollfd pfd = { .fd = fd, .events = POLLOUT };
            if (poll(&pfd, 1, 2000) <= 0) return false;
        } else {
            return false;
        }
    }
    return true;
}

static bool send_frame_to_helper(const unsigned char *data, size_t len)
{
    if (len > CLIP_MAX_TEXT) return false;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return false;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    const char *name = CAPTURE_SOCKET_NAME;
    size_t name_len = strlen(name);
    addr.sun_path[0] = '\0';
    memcpy(addr.sun_path + 1, name, name_len);
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len);

    int rc = connect(fd, (struct sockaddr *)&addr, addr_len);
    if (rc != 0 && errno != EINPROGRESS) {
        close(fd);
        return false;
    }
    if (rc != 0) {
        struct pollfd pfd = { .fd = fd, .events = POLLOUT };
        if (poll(&pfd, 1, 250) <= 0) {
            close(fd);
            return false;
        }
        int err = 0;
        socklen_t elen = sizeof(err);
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &err, &elen) != 0 || err != 0) {
            close(fd);
            return false;
        }
    }

    unsigned char header[CLIP_FRAME_HEADER];
    memset(header, 0, sizeof(header));
    header[0] = CLIP_TYPE_TEXT;
    uint32_t n32 = (uint32_t)len;
    header[4] = (unsigned char)(n32 & 0xff);
    header[5] = (unsigned char)((n32 >> 8) & 0xff);
    header[6] = (unsigned char)((n32 >> 16) & 0xff);
    header[7] = (unsigned char)((n32 >> 24) & 0xff);
    bool ok = send_all(fd, header, sizeof(header));
    if (ok && len) ok = send_all(fd, data, len);
    close(fd);
    return ok;
}

static void run_pending_capture(void)
{
    if (t_in_capture || !g_pending.valid) return;
    struct pending_capture p = g_pending;
    memset(&g_pending, 0, sizeof(g_pending));
    if (!p.send || !p.mime[0]) return;

    t_in_capture = true;
    int fd = memfd_create("termub-clipboard-capture", MFD_CLOEXEC);
    if (fd < 0) {
        t_in_capture = false;
        return;
    }
    int wfd = fcntl(fd, F_DUPFD_CLOEXEC, 3);
    if (wfd < 0) {
        close(fd);
        t_in_capture = false;
        return;
    }
    p.send(p.data, (struct wl_data_source *)p.proxy, p.mime, wfd);
    /* The callback owns wfd and closes it. */
    off_t size = lseek(fd, 0, SEEK_END);
    if (size >= 0 && (uint64_t)size <= CLIP_MAX_TEXT) {
        if (lseek(fd, 0, SEEK_SET) == 0) {
            size_t len = (size_t)size;
            unsigned char *buf = len ? malloc(len) : NULL;
            if (!len || buf) {
                size_t got = 0;
                while (got < len) {
                    ssize_t n = read(fd, buf + got, len - got);
                    if (n > 0) got += (size_t)n;
                    else if (n < 0 && errno == EINTR) continue;
                    else break;
                }
                if (got == len) {
                    if (!send_frame_to_helper(buf, len) && debug_enabled())
                        shim_log("capture helper unavailable (%zu bytes)", len);
                    else if (debug_enabled())
                        shim_log("captured %zu bytes", len);
                }
                free(buf);
            }
        }
    }
    close(fd);
    t_in_capture = false;
}

static void post_request(struct wl_proxy *proxy, const char *iface, uint32_t opcode,
                         const union wl_argument *args, bool destroying)
{
    if (!iface || !proxy) return;
    if (strcmp(iface, "wl_data_source") == 0) {
        if (opcode == 0 && args) record_offer(proxy, args[0].s);
        else if (opcode == 1 || destroying) table_remove(proxy);
    } else if (strcmp(iface, "wl_data_device") == 0 && opcode == 1 && args) {
        queue_capture((struct wl_proxy *)args[0].o);
    }
}

struct wl_proxy *wl_proxy_marshal_flags(struct wl_proxy *proxy, uint32_t opcode,
                                        const struct wl_interface *interface,
                                        uint32_t version, uint32_t flags, ...)
{
    if (!real_proxy_marshal_array_flags)
        real_proxy_marshal_array_flags = resolve_real("wl_proxy_marshal_array_flags");
    if (!real_proxy_marshal_array_flags) return NULL;

    const struct wl_interface *piface = proxy_interface(proxy);
    const char *sig = "";
    if (piface && piface->methods && opcode < (uint32_t)piface->method_count)
        sig = piface->methods[opcode].signature ? piface->methods[opcode].signature : "";

    union wl_argument args[16];
    memset(args, 0, sizeof(args));
    va_list ap;
    va_start(ap, flags);
    int ai = 0;
    for (const char *s = sig; *s; s++) {
        if (*s == '?' || (*s >= '0' && *s <= '9')) continue;
        if (ai >= 16) break;
        switch (*s) {
        case 'i': args[ai].i = va_arg(ap, int32_t); break;
        case 'u': args[ai].u = va_arg(ap, uint32_t); break;
        case 'f': args[ai].f = va_arg(ap, wl_fixed_t); break;
        case 's': args[ai].s = va_arg(ap, const char *); break;
        case 'o': args[ai].o = va_arg(ap, void *); break;
        /* Generated constructors pass NULL for the new_id slot; libwayland
           replaces it with the proxy it creates from the interface argument. */
        case 'n': args[ai].o = va_arg(ap, void *); break;
        case 'a': args[ai].a = va_arg(ap, struct wl_array *); break;
        case 'h': args[ai].h = va_arg(ap, int32_t); break;
        default: break;
        }
        ai++;
    }
    va_end(ap);

    const char *iname = piface ? piface->name : NULL;
    bool destroying = (flags & WL_MARSHAL_FLAG_DESTROY) != 0;
    struct wl_proxy *created = real_proxy_marshal_array_flags(
        proxy, opcode, interface, version, flags, args);
    post_request(proxy, iname, opcode, args, destroying);
    return created;
}

struct wl_proxy *wl_proxy_marshal_array_flags(struct wl_proxy *proxy, uint32_t opcode,
                                              const struct wl_interface *interface,
                                              uint32_t version, uint32_t flags,
                                              union wl_argument *args)
{
    if (!real_proxy_marshal_array_flags)
        real_proxy_marshal_array_flags = resolve_real("wl_proxy_marshal_array_flags");
    if (!real_proxy_marshal_array_flags) return NULL;
    const struct wl_interface *piface = proxy_interface(proxy);
    const char *iname = piface ? piface->name : NULL;
    bool destroying = (flags & WL_MARSHAL_FLAG_DESTROY) != 0;
    struct wl_proxy *created = real_proxy_marshal_array_flags(
        proxy, opcode, interface, version, flags, args);
    post_request(proxy, iname, opcode, args, destroying);
    return created;
}

int wl_proxy_add_listener(struct wl_proxy *proxy, void (**implementation)(void), void *data)
{
    if (!real_proxy_add_listener)
        real_proxy_add_listener = resolve_real("wl_proxy_add_listener");
    if (!real_proxy_add_listener) return -1;
    int rc = real_proxy_add_listener(proxy, implementation, data);
    if (rc == 0 && proxy) {
        const struct wl_interface *iface = proxy_interface(proxy);
        if (iface && strcmp(iface->name, "wl_data_source") == 0)
            record_listener(proxy, implementation, data);
    }
    return rc;
}

int wl_display_dispatch(struct wl_display *display)
{
    run_pending_capture();
    if (!real_display_dispatch) real_display_dispatch = resolve_real("wl_display_dispatch");
    return real_display_dispatch ? real_display_dispatch(display) : -1;
}

int wl_display_dispatch_pending(struct wl_display *display)
{
    run_pending_capture();
    if (!real_display_dispatch_pending)
        real_display_dispatch_pending = resolve_real("wl_display_dispatch_pending");
    return real_display_dispatch_pending ? real_display_dispatch_pending(display) : -1;
}

int wl_display_dispatch_queue_pending(struct wl_display *display, struct wl_event_queue *queue)
{
    run_pending_capture();
    if (!real_display_dispatch_queue_pending)
        real_display_dispatch_queue_pending = resolve_real("wl_display_dispatch_queue_pending");
    return real_display_dispatch_queue_pending ? real_display_dispatch_queue_pending(display, queue) : -1;
}

int wl_display_roundtrip(struct wl_display *display)
{
    run_pending_capture();
    if (!real_display_roundtrip) real_display_roundtrip = resolve_real("wl_display_roundtrip");
    return real_display_roundtrip ? real_display_roundtrip(display) : -1;
}

int wl_display_roundtrip_queue(struct wl_display *display, struct wl_event_queue *queue)
{
    run_pending_capture();
    if (!real_display_roundtrip_queue)
        real_display_roundtrip_queue = resolve_real("wl_display_roundtrip_queue");
    return real_display_roundtrip_queue ? real_display_roundtrip_queue(display, queue) : -1;
}

int wl_display_flush(struct wl_display *display)
{
    run_pending_capture();
    if (!real_display_flush) real_display_flush = resolve_real("wl_display_flush");
    return real_display_flush ? real_display_flush(display) : -1;
}
