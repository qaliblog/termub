/*
 * seat-caps - print the wl_seat capabilities a compositor advertises, and
 * whether they change once a virtual pointer/keyboard has been created.
 *
 * Build: cc -O2 -o seat-caps seat-caps.c wlr-virtual-pointer.c virtual-keyboard.c \
 *          $(pkg-config --cflags --libs wayland-client xkbcommon)
 * Usage: WAYLAND_DISPLAY=wayland-0 seat-caps
 */
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include <wayland-client.h>

#include "virtual-keyboard.h"
#include "wlr-virtual-pointer.h"

static struct wl_seat *seat;
static struct zwlr_virtual_pointer_manager_v1 *vp_manager;
static struct zwp_virtual_keyboard_manager_v1 *vk_manager;

static void caps(void *data, struct wl_seat *s, uint32_t capabilities) {
    (void)data; (void)s;
    printf("capabilities=0x%x pointer=%d keyboard=%d touch=%d\n", capabilities,
           !!(capabilities & WL_SEAT_CAPABILITY_POINTER),
           !!(capabilities & WL_SEAT_CAPABILITY_KEYBOARD),
           !!(capabilities & WL_SEAT_CAPABILITY_TOUCH));
    fflush(stdout);
}

static void name_changed(void *data, struct wl_seat *s, const char *name) {
    (void)data; (void)s;
    printf("seat name=%s\n", name);
}

static const struct wl_seat_listener seat_listener = {caps, name_changed};

static void global(void *data, struct wl_registry *registry, uint32_t name,
                   const char *interface, uint32_t version) {
    (void)data;
    if (strcmp(interface, wl_seat_interface.name) == 0 && !seat) {
        seat = wl_registry_bind(registry, name, &wl_seat_interface, 5 < version ? 5 : version);
        wl_seat_add_listener(seat, &seat_listener, NULL);
    } else if (strcmp(interface, zwlr_virtual_pointer_manager_v1_interface.name) == 0 && !vp_manager) {
        vp_manager = wl_registry_bind(registry, name, &zwlr_virtual_pointer_manager_v1_interface,
                                      version < 2 ? version : 2);
    } else if (strcmp(interface, zwp_virtual_keyboard_manager_v1_interface.name) == 0 && !vk_manager) {
        vk_manager = wl_registry_bind(registry, name, &zwp_virtual_keyboard_manager_v1_interface, 1);
    }
}

static void global_remove(void *data, struct wl_registry *registry, uint32_t name) {
    (void)data; (void)registry; (void)name;
}

static const struct wl_registry_listener registry_listener = {global, global_remove};

int main(void) {
    struct wl_display *display = wl_display_connect(NULL);
    if (!display) { fprintf(stderr, "seat-caps: cannot connect\n"); return 1; }
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);
    wl_display_roundtrip(display);

    printf("before: vp_manager=%d vk_manager=%d\n", vp_manager != NULL, vk_manager != NULL);
    if (vp_manager && seat) {
        zwlr_virtual_pointer_manager_v1_create_virtual_pointer(vp_manager, seat);
    }
    if (vk_manager && seat) {
        zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(vk_manager, seat);
    }
    for (int i = 0; i < 20; i++) {
        wl_display_flush(display);
        wl_display_dispatch_pending(display);
        usleep(50000);
    }
    printf("done\n");
    wl_display_disconnect(display);
    return 0;
}
