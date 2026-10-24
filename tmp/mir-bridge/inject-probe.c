/*
 * inject-probe - list the globals a compositor exposes and, when it has the
 * zwlr virtual pointer protocol, inject one click to check that input reaches
 * the server's scene.
 *
 * Build: cc -O2 -o inject-probe inject-probe.c wlr-virtual-pointer.c \
 *          $(pkg-config --cflags --libs wayland-client)
 * Usage: WAYLAND_DISPLAY=wayland-1 inject-probe [x y]
 */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <wayland-client.h>

#include "wlr-virtual-pointer.h"

static struct wl_seat *seat;
static struct zwlr_virtual_pointer_manager_v1 *vp_manager;

static void global(void *data, struct wl_registry *registry, uint32_t name,
                   const char *interface, uint32_t version) {
    (void)data;
    printf("global %-45s v%u\n", interface, version);
    if (strcmp(interface, wl_seat_interface.name) == 0 && !seat)
        seat = wl_registry_bind(registry, name, &wl_seat_interface, 5 < version ? 5 : version);
    else if (strcmp(interface, zwlr_virtual_pointer_manager_v1_interface.name) == 0 && !vp_manager)
        vp_manager = wl_registry_bind(registry, name, &zwlr_virtual_pointer_manager_v1_interface,
                                      version < 2 ? version : 2);
}

static void global_remove(void *data, struct wl_registry *registry, uint32_t name) {
    (void)data; (void)registry; (void)name;
}

static const struct wl_registry_listener registry_listener = {global, global_remove};

int main(int argc, char **argv) {
    int x = argc > 2 ? atoi(argv[1]) : 30;
    int y = argc > 2 ? atoi(argv[2]) : 78;

    struct wl_display *display = wl_display_connect(NULL);
    if (!display) {
        fprintf(stderr, "inject-probe: cannot connect\n");
        return 1;
    }
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);
    wl_display_roundtrip(display);

    printf("seat=%s virtual-pointer-manager=%s\n", seat ? "yes" : "no", vp_manager ? "yes" : "no");

    if (vp_manager && seat) {
        struct zwlr_virtual_pointer_v1 *pointer =
            zwlr_virtual_pointer_manager_v1_create_virtual_pointer(vp_manager, seat);
        wl_display_roundtrip(display);
        printf("injecting click at %d,%d\n", x, y);
        zwlr_virtual_pointer_v1_motion_absolute(pointer, 0, (uint32_t)x, (uint32_t)y,
                                                (uint32_t)1, (uint32_t)1);
        zwlr_virtual_pointer_v1_frame(pointer);
        wl_display_flush(display);
        usleep(300000);
        zwlr_virtual_pointer_v1_button(pointer, 0, 0x110, WL_POINTER_BUTTON_STATE_PRESSED);
        zwlr_virtual_pointer_v1_frame(pointer);
        wl_display_flush(display);
        usleep(120000);
        zwlr_virtual_pointer_v1_button(pointer, 0, 0x110, WL_POINTER_BUTTON_STATE_RELEASED);
        zwlr_virtual_pointer_v1_frame(pointer);
        wl_display_flush(display);
        usleep(300000);
    }
    wl_display_disconnect(display);
    return 0;
}
