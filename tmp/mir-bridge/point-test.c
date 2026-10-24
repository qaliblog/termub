/* termdeb-point-test - inject one pointer move + click into a compositor.
 *
 * Diagnostic only: it answers "does this Wayland socket accept injected input, and
 * does the desktop react to it". Usage:
 *
 *   termdeb-point-test <wayland-socket> <x> <y> <width> <height>
 *
 * Copyright (c) TermDeb Contributors
 * SPDX-License-Identifier: MIT
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <wayland-client.h>

#include "wlr-virtual-pointer.h"

struct state {
    struct wl_seat *seat;
    struct zwlr_virtual_pointer_manager_v1 *manager;
};

static void on_capabilities(void *data, struct wl_seat *seat, uint32_t capabilities) {
    (void)data;
    (void)seat;
    (void)capabilities;
}

static void on_name(void *data, struct wl_seat *seat, const char *name) {
    (void)data;
    (void)seat;
    (void)name;
}

static const struct wl_seat_listener seat_listener = { on_capabilities, on_name };

static void on_global(void *data, struct wl_registry *registry, uint32_t name,
                      const char *interface, uint32_t version) {
    struct state *st = data;
    if (strcmp(interface, wl_seat_interface.name) == 0) {
        st->seat = wl_registry_bind(registry, name, &wl_seat_interface,
                                    version < 5 ? version : 5);
        wl_seat_add_listener(st->seat, &seat_listener, st);
    } else if (strcmp(interface, zwlr_virtual_pointer_manager_v1_interface.name) == 0) {
        st->manager = wl_registry_bind(registry, name,
                                       &zwlr_virtual_pointer_manager_v1_interface,
                                       version < 2 ? version : 2);
    }
}

static void on_global_remove(void *data, struct wl_registry *registry, uint32_t name) {
    (void)data;
    (void)registry;
    (void)name;
}

static const struct wl_registry_listener registry_listener = { on_global, on_global_remove };

int main(int argc, char **argv) {
    if (argc < 6) {
        fprintf(stderr, "usage: %s <wayland-socket> <x> <y> <width> <height>\n", argv[0]);
        return 2;
    }
    const char *socket = argv[1];
    uint32_t x = (uint32_t)atoi(argv[2]);
    uint32_t y = (uint32_t)atoi(argv[3]);
    uint32_t width = (uint32_t)atoi(argv[4]);
    uint32_t height = (uint32_t)atoi(argv[5]);

    struct wl_display *display = wl_display_connect(socket);
    if (!display) {
        fprintf(stderr, "point-test: cannot connect to %s\n", socket);
        return 1;
    }
    struct state st;
    memset(&st, 0, sizeof(st));
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, &st);
    if (wl_display_roundtrip(display) < 0) {
        fprintf(stderr, "point-test: %s did not answer the registry roundtrip\n", socket);
        return 1;
    }
    if (!st.manager || !st.seat) {
        fprintf(stderr, "point-test: %s offers no %s (manager %s, seat %s)\n", socket,
                "virtual pointer", st.manager ? "present" : "missing",
                st.seat ? "present" : "missing");
        return 3;
    }
    struct zwlr_virtual_pointer_v1 *pointer =
        zwlr_virtual_pointer_manager_v1_create_virtual_pointer(st.manager, st.seat);
    if (!pointer) {
        fprintf(stderr, "point-test: %s refused to create a virtual pointer\n", socket);
        return 3;
    }

    /* The timestamp is what the compositor stamps the event with. A small counter and the
       real monotonic clock are both plausible, and which one the compositor accepts is
       exactly what this tool is used to find out: pass --real-time to use the clock. */
    uint32_t t0 = 1;
    if (argc > 6 && strcmp(argv[6], "--real-time") == 0) {
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        t0 = (uint32_t)((uint64_t)now.tv_sec * 1000u + (uint64_t)now.tv_nsec / 1000000u);
    }

    zwlr_virtual_pointer_v1_motion_absolute(pointer, t0, x, y, width, height);
    zwlr_virtual_pointer_v1_frame(pointer);
    zwlr_virtual_pointer_v1_button(pointer, t0 + 1, 0x110, 1);
    zwlr_virtual_pointer_v1_frame(pointer);
    zwlr_virtual_pointer_v1_button(pointer, t0 + 2, 0x110, 0);
    zwlr_virtual_pointer_v1_frame(pointer);
    wl_display_flush(display);
    wl_display_roundtrip(display);
    wl_display_flush(display);
    usleep(200000);
    printf("point-test: injected a click at %ux%u into %s\n", x, y, socket);
    wl_display_disconnect(display);
    return 0;
}
