/*
 * termub-input-state - Publish whether the Lomiri desktop has an active text
 * input, so the Android host knows when to open its soft keyboard.
 *
 * The desktop's applications talk the Wayland text-input protocol to the
 * nested Lomiri compositor. QtMir enables Mir's input-method-v2 extension for
 * a trusted input method, and Mir activates it whenever the focused client
 * enables a text field. This small helper binds that extension on Lomiri's
 * Wayland socket and mirrors the activate/deactivate state into a one-byte
 * file in the shared runtime directory (/run/termub/text-input):
 *
 *   1 - a text field in the focused desktop application is active
 *   0 - no text field is active (wallpaper, launcher, icon grid, buttons...)
 *
 * It draws no UI and sends no input: Android's IME injects keys through the
 * existing termub-mir-bridge virtual keyboard path. Installed as
 * /usr/bin/maliit6-server because QtMir's trusted-input-method check accepts
 * that path and the real Ubuntu Touch keyboard is disabled in desktop mode.
 *
 * Copyright (c) TermUB Contributors
 * SPDX-License-Identifier: MIT
 */

#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include <wayland-client.h>

#include "input-method-client-protocol.h"

#define DEFAULT_STATE_PATH "/run/termub/text-input"

static const char *g_state_path = DEFAULT_STATE_PATH;
static struct wl_seat *g_seat;
static struct zwp_input_method_manager_v2 *g_manager;
static struct zwp_input_method_v2 *g_input_method;
static bool g_pending_active;
static bool g_active;
static bool g_unavailable;
static volatile sig_atomic_t g_running = 1;

static void on_signal(int signo)
{
    (void) signo;
    g_running = 0;
}

static void write_state(bool active)
{
    char tmp_path[512];
    const char *text = active ? "1\n" : "0\n";
    int fd;

    if (snprintf(tmp_path, sizeof(tmp_path), "%s.tmp", g_state_path) >= (int) sizeof(tmp_path))
        return;

    fd = open(tmp_path, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0)
        return;
    if (write(fd, text, 2) != 2) {
        /* Best effort: a failed state write only means the host sees no change. */
    }
    close(fd);
    if (rename(tmp_path, g_state_path) != 0) {
        unlink(tmp_path);
    }
}

static void input_method_activate(void *data, struct zwp_input_method_v2 *input_method)
{
    (void) data;
    (void) input_method;
    g_pending_active = true;
}

static void input_method_deactivate(void *data, struct zwp_input_method_v2 *input_method)
{
    (void) data;
    (void) input_method;
    g_pending_active = false;
}

static void input_method_surrounding_text(void *data,
                                          struct zwp_input_method_v2 *input_method,
                                          const char *text,
                                          uint32_t cursor,
                                          uint32_t anchor)
{
    (void) data;
    (void) input_method;
    (void) text;
    (void) cursor;
    (void) anchor;
}

static void input_method_text_change_cause(void *data,
                                           struct zwp_input_method_v2 *input_method,
                                           uint32_t cause)
{
    (void) data;
    (void) input_method;
    (void) cause;
}

static void input_method_content_type(void *data,
                                      struct zwp_input_method_v2 *input_method,
                                      uint32_t hint,
                                      uint32_t purpose)
{
    (void) data;
    (void) input_method;
    (void) hint;
    (void) purpose;
}

static void input_method_done(void *data, struct zwp_input_method_v2 *input_method)
{
    (void) data;
    (void) input_method;
    /* Activation state is double-buffered; apply it when the compositor commits. */
    if (g_pending_active != g_active) {
        g_active = g_pending_active;
        write_state(g_active);
    }
}

static void input_method_unavailable(void *data, struct zwp_input_method_v2 *input_method)
{
    (void) data;
    (void) input_method;
    g_unavailable = true;
    g_running = 0;
}

static const struct zwp_input_method_v2_listener input_method_listener = {
    .activate = input_method_activate,
    .deactivate = input_method_deactivate,
    .surrounding_text = input_method_surrounding_text,
    .text_change_cause = input_method_text_change_cause,
    .content_type = input_method_content_type,
    .done = input_method_done,
    .unavailable = input_method_unavailable,
};

static void registry_global(void *data,
                            struct wl_registry *registry,
                            uint32_t name,
                            const char *interface,
                            uint32_t version)
{
    (void) data;
    (void) version;

    if (g_seat == NULL && strcmp(interface, wl_seat_interface.name) == 0) {
        g_seat = wl_registry_bind(registry, name, &wl_seat_interface, 1);
    } else if (g_manager == NULL &&
               strcmp(interface, zwp_input_method_manager_v2_interface.name) == 0) {
        g_manager = wl_registry_bind(registry, name,
                                     &zwp_input_method_manager_v2_interface, 1);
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

int main(void)
{
    const char *env_path = getenv("TERMUB_TEXT_INPUT_STATE");
    struct sigaction sa;
    struct wl_display *display;
    struct wl_registry *registry;
    int rc = 0;

    if (env_path != NULL && env_path[0] != '\0')
        g_state_path = env_path;

    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    signal(SIGPIPE, SIG_IGN);

    write_state(false);

    display = wl_display_connect(NULL);
    if (display == NULL) {
        fprintf(stderr, "termub-input-state: could not connect to Wayland display %s\n",
                getenv("WAYLAND_DISPLAY") ? getenv("WAYLAND_DISPLAY") : "(default)");
        return 1;
    }

    registry = wl_display_get_registry(display);
    if (registry == NULL) {
        wl_display_disconnect(display);
        return 1;
    }
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);
    wl_display_roundtrip(display);

    if (g_manager == NULL || g_seat == NULL) {
        fprintf(stderr, "termub-input-state: zwp_input_method_manager_v2 is not offered on this display\n");
        rc = 1;
    } else {
        g_input_method = zwp_input_method_manager_v2_get_input_method(g_manager, g_seat);
        if (g_input_method == NULL) {
            fprintf(stderr, "termub-input-state: could not create input method\n");
            rc = 1;
        } else {
            zwp_input_method_v2_add_listener(g_input_method, &input_method_listener, NULL);
            wl_display_roundtrip(display);
            if (!g_unavailable) {
                fprintf(stderr, "termub-input-state: watching text-input focus on %s\n",
                        getenv("WAYLAND_DISPLAY") ? getenv("WAYLAND_DISPLAY") : "(default)");
                fflush(stderr);
                while (g_running && wl_display_dispatch(display) != -1) {
                    /* Events drive the state file. */
                }
            }
        }
    }

    write_state(false);
    if (g_input_method != NULL)
        zwp_input_method_v2_destroy(g_input_method);
    if (g_manager != NULL)
        zwp_input_method_manager_v2_destroy(g_manager);
    if (g_seat != NULL)
        wl_seat_destroy(g_seat);
    wl_registry_destroy(registry);
    wl_display_disconnect(display);
    return rc;
}
