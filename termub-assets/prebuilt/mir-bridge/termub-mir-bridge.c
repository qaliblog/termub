/*
 * termub-mir-bridge - TermUB Mir -> Android surface display bridge
 *
 * Runs INSIDE the packaged Ubuntu 26.04 LTS guest (under proot) as a Wayland client
 * of the Mir compositor. It:
 *
 *   1. captures the compositor output with the wlr-screencopy protocol and writes
 *      the pixels into a shared, memory-mapped framebuffer file that the TermUB
 *      Android app also maps (via the file the host binds to /run/termub);
 *   2. reads input records from a local abstract AF_UNIX socket owned by the app
 *      and injects them into Mir with the Wayland virtual keyboard/pointer
 *      protocols.
 *
 * This is deliberately NOT VNC / a remote desktop: there is no network transport
 * and no frame encoding. Frames travel through local shared memory and input
 * through a local socket. See docs/lomiri-desktop-architecture.md.
 *
 * Shared framebuffer header (little-endian, 48 bytes), matching
 * LomiriDesktopDisplay.java:
 *   uint32 magic (0x42464454), version, width, height, stride, format,
 *          seq, flags, dirty_x, dirty_y, dirty_w, dirty_h
 *
 * Input record (little-endian, 24 bytes), matching LomiriDesktopDisplay.java:
 *   u8 type, u8 action, u16 reserved, i32 x, i32 y, u32 code, u32 modifiers
 *
 * Copyright (c) TermUB Contributors
 * SPDX-License-Identifier: MIT
 */

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>

#include <wayland-client.h>
#include <xkbcommon/xkbcommon.h>

#include "wlr-screencopy.h"
#include "wlr-virtual-pointer.h"
#include "virtual-keyboard.h"

#define FB_MAGIC 0x42464454u
#define FB_VERSION 2u
#define FB_FORMAT_ARGB8888 1u
#define FB_HEADER_SIZE 48u

/* Header flags (offset 28). The Android side only presents a frame once the
   producer is ready and has written at least one, so an untouched (all zero)
   framebuffer is never mistaken for a rendered desktop. */
#define FB_FLAG_READY 0x1u    /* producer mapped the framebuffer and is running */
#define FB_FLAG_STALLED 0x2u  /* the compositor is not answering capture requests */
#define FB_FLAG_ERROR 0x4u    /* the producer gave up; see its log for the reason */

/* A screencopy request is only answered once the compositor has composed a
   frame. A request that is never answered would leave the bridge idle forever
   (and the app on a black screen), so the wait is bounded and the connection is
   re-established when it expires. */
#define CAPTURE_TIMEOUT_MS_DEFAULT 10000u
/* Consecutive unanswered requests before the shared header is marked stalled. */
#define CAPTURE_STALL_LIMIT 3u
/* Consecutive entirely-black captures tolerated before a black frame is published
   (a desktop that really is blank), once content has been shown before. */
#define BLACK_FRAMES_BEFORE_PUBLISH 10u
/* Frames between progress log lines (the log is a diagnostic aid, not a trace). */
#define FRAME_LOG_INTERVAL 150u

#define INPUT_RECORD_SIZE 24u
#define INPUT_TYPE_TOUCH 1
#define INPUT_TYPE_KEY 2
#define INPUT_TYPE_TEXT 3
#define INPUT_TYPE_SCROLL 4
#define INPUT_TYPE_WAKE 5

#define TOUCH_DOWN 0
#define TOUCH_MOVE 1
#define TOUCH_UP 2

#define MOD_CTRL 1
#define MOD_ALT 2
#define MOD_SHIFT 4

/* Number of spare XKB keycodes added to the virtual keyboard keymap for on-demand
   Unicode symbols (Persian, emoji, ...). ASCII uses the base layout's own keys. */
#define UNICODE_SLOT_COUNT 32

/* Linux input (evdev) codes used for modifier key injection. */
#define KEY_LEFTCTRL 29
#define KEY_LEFTALT 56
#define KEY_LEFTSHIFT 42
#define BTN_LEFT 0x110
#define BTN_RIGHT 0x111
#define BTN_MIDDLE 0x112

struct bridge {
    struct wl_display *display;
    struct wl_registry *registry;
    struct wl_shm *shm;
    struct wl_output *output;
    struct wl_seat *seat;
    struct zwlr_screencopy_manager_v1 *screencopy;
    struct zwlr_screencopy_manager_v1 *screencopy_v1;
    struct zwp_virtual_keyboard_manager_v1 *vk_manager;
    struct zwlr_virtual_pointer_manager_v1 *vp_manager;
    struct zwp_virtual_keyboard_v1 *keyboard;
    struct zwlr_virtual_pointer_v1 *pointer;

    /* Nested-pointer homing state.

       Lomiri is itself a Mir compositor nested inside the outer Mir server, and
       its inner pointer does not take outer absolute coordinates at face value:
       after the pointer enters the inner surface, each outer motion at O updates
       the inner position as I = clamp(I + (O - L)) with L starting at (0,0) and
       I starting at the centre of the output. (The enter event itself changes
       neither.) That makes the first tap land in the middle and later taps
       accumulate relative deltas, so launcher icons could never be clicked.

       Once the inner pointer is moved to the bottom-right corner with a motion
       that clamps there, I and L are both (W-1,H-1), i.e. I == L. From then on
       I = clamp(L + (O - L)) = O, so outer absolute motion coordinates map 1:1
       to the inner pointer and stay that way as long as no out-of-range
       coordinate clamps the pointer. A two-step motion (0,0) then (W-1,H-1)
       establishes that state from any prior state, including the very first
       motion that only delivers the enter event. */
    bool pointer_homed;

    /* Output extents Mir's zwlr_virtual_pointer_v1 captured when the pointer was
       created. Mir's VirtualPointerV1 caches absolute_motion_area from the output
       size only in its constructor and never updates it when the output is later
       resized live. motion_absolute(x, y, x_extent, y_extent) scales the position
       as x * cached_width / x_extent (same for y), so passing the *current* output
       size after a portrait <-> landscape resize shrank/misplaced every pointer
       coordinate. Passing the extents from pointer-creation time makes the scale
       factor 1, so absolute coordinates map 1:1 regardless of later resizes. */
    uint32_t vp_x_extent;
    uint32_t vp_y_extent;

    struct wl_shm_pool *pool;
    struct wl_buffer *buffer;
    void *shm_data;
    size_t shm_size;
    uint32_t shm_format;
    uint32_t buf_width;
    uint32_t buf_height;
    uint32_t buf_stride;
    bool have_buffer;

    bool capture_pending;
    bool frame_ready;

    /* Watchdog state for unanswered capture requests. */
    uint64_t capture_started_ms;
    unsigned capture_timeout_ms;
    unsigned stalls;
    uint64_t frames_written;

    /* Whether a frame with real content has ever been published, and how many
       consecutive captures came back entirely black. */
    bool content_published;
    unsigned consecutive_black;

    /* Progress diagnostics: fingerprint of the last reported frame and how many
       consecutive reports showed no change. */
    uint64_t last_fingerprint;
    unsigned frozen_reports;

    /* Current screencopy frame (an object per capture request). The manager is
       bound at version 3 when the compositor offers it, and then the copy
       request has to wait for the buffer_done event; on versions 1/2 it goes
       out as soon as the buffer event arrives. */
    struct zwlr_screencopy_frame_v1 *frame;
    bool copy_sent;
    bool y_invert;
    uint32_t sc_version;

    uint32_t serial;

    /* Mapping capacity of the framebuffer file (header included). The app allocates it for
       the largest area the window can take, so an output that swaps its width and height
       (the compositor's screen rotation) still fits; the bridge only has to stay inside
       this. */
    size_t fb_capacity;

    /* XKB modifier masks so zwp_virtual_keyboard_v1_modifiers() updates the
       compositor's modifier state (Ctrl/Alt/Shift). Without this, key() alone
       for modifier keys is ignored by Mir's shortcut handler (e.g. Ctrl-Alt-Arrow
       screen rotation) and by Wayland clients. */
    uint32_t mod_mask_ctrl;
    uint32_t mod_mask_alt;
    uint32_t mod_mask_shift;
    uint32_t mods_depressed;

    /* Reverse map of the installed xkb keymap for text injection (INPUT_TYPE_TEXT): ASCII
       code point -> evdev scan code (Mir adds the +8 XKB offset itself) and whether the
       character sits on the shifted level. Built once when the keymap is installed. */
    uint32_t text_keycode[128];
    bool text_shift[128];

    /* Unicode text injection. The installed keymap is extended with a pool of spare
       keycodes; a slot is assigned a code point on demand and the keymap is re-uploaded
       over the same virtual keyboard before the key is pressed. This keeps the base
       layout intact while allowing any Unicode character to be injected. */
    char *base_keymap;
    size_t base_keymap_len;
    uint32_t unicode_xkb_keycode[UNICODE_SLOT_COUNT];
    uint32_t unicode_codepoint[UNICODE_SLOT_COUNT];
    unsigned unicode_slot_count;
    unsigned unicode_next_slot;
    unsigned unicode_logged;
    char unicode_prefix[3];

    /* How many input records were logged (the first few only), plus optional verbose flag. */
    unsigned logged_events;
    bool input_debug;

    /* Consecutive captures whose pixels were identical to the published frame. A static
       desktop re-captures the same picture many times a second; republishing it makes the
       app copy, upload and redraw pixels that are already on screen, and that work competes
       with the compositor for the CPU it needs to answer the *next* input. */
    unsigned unchanged_captures;

    /* Throttle the unchanged-frame message: a blinking cursor alternates changed and
       unchanged captures every few hundred milliseconds, which used to fill the log. */
    uint64_t last_unchanged_log_ms;

    /* Set when input was injected: capture immediately instead of waiting for the pacing
       interval. Without it a pointer move waits up to a full interval (33 ms) before the
       compositor is even asked for the frame that shows it. */
    bool force_capture;

    /* Input-triggered captures can arrive before the nested shell has painted the
       reaction. Keep the capture cadence fast for a short window after input so an
       unchanged answer does not fall straight back to the 5 s idle capture interval. */
    uint64_t input_settle_until_ms;

    /* When the last *changed* frame was published, for the adaptive capture pacing. */
    uint64_t last_change_ms;

    /* Timestamp of the last injected pointer/key event. Injected events must carry strictly
       increasing timestamps: Mir's input pipeline stamps events with them, and two events
       delivered in the same millisecond (a press and its release, which is exactly what a tap
       produces) can be collapsed into one, so the click never reaches the client. */
    uint32_t last_event_time;

    /* Target framebuffer */
    int fb_fd;
    uint8_t *fb_map;
    size_t fb_size;
    uint32_t width;
    uint32_t height;
    uint32_t seq;
    /* Created once when the first frame is published, so the session script can wait
       for it with a builtin test instead of spawning od on every poll under proot. */
    char first_frame_marker[512];

    /* Input */
    int input_fd;
    char input_socket[108];
};

static void log_msg(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    fputs("termub-mir-bridge: ", stderr);
    vfprintf(stderr, fmt, ap);
    fputc('\n', stderr);
    va_end(ap);
    fflush(stderr);
}

/* Set by setup_framebuffer; the header helpers write through it. */
static uint8_t *g_fb = NULL;

static uint64_t now_ms(void);

/* ------------------------------------------------------------------ framebuffer */

static void fb_write_u32(uint32_t off, uint32_t value) {
    /* Host is little-endian (ARM64); match the Android ByteOrder.LITTLE_ENDIAN reader. */
    if (g_fb) memcpy(g_fb + off, &value, sizeof(value));
}

static void fb_set_flag(uint32_t bit, bool on) {
    uint32_t flags;
    if (!g_fb) return;
    memcpy(&flags, g_fb + 28, sizeof(flags));
    fb_write_u32(28, on ? (flags | bit) : (flags & ~bit));
}

static int setup_framebuffer(struct bridge *b, const char *path, uint32_t width, uint32_t height) {
    size_t wanted = FB_HEADER_SIZE + (size_t)width * height * 4;
    b->fb_fd = open(path, O_RDWR);
    if (b->fb_fd < 0) {
        log_msg("cannot open framebuffer %s: %s", path, strerror(errno));
        return -1;
    }
    struct stat st;
    if (fstat(b->fb_fd, &st) != 0) {
        log_msg("fstat(%s) failed: %s", path, strerror(errno));
        return -1;
    }
    if ((size_t)st.st_size < wanted) {
        if (ftruncate(b->fb_fd, (off_t)wanted) != 0) {
            log_msg("ftruncate(%s) failed: %s", path, strerror(errno));
            return -1;
        }
        /* Re-stat: the file is now exactly `wanted`, and that is the most that can be mapped. */
        if (fstat(b->fb_fd, &st) == 0) st.st_size = (off_t)wanted;
    }
    b->fb_capacity = (size_t)st.st_size;
    if (b->fb_capacity < wanted) b->fb_capacity = wanted;
    /* Map the WHOLE framebuffer file, not only the first session's frame. The app
       preallocates the file for both orientations and for live output resizes; mapping
       just `wanted` meant that after a live resize the pixel copy wrote past the end of
       the mapping and killed the bridge with SIGSEGV (reproduced on the device: resize
       340x600 -> 680x1200 followed by "Segmentation fault"). */
    b->fb_size = b->fb_capacity;
    b->fb_map = mmap(NULL, b->fb_size, PROT_READ | PROT_WRITE, MAP_SHARED, b->fb_fd, 0);
    if (b->fb_map == MAP_FAILED) {
        log_msg("mmap(%s) failed: %s", path, strerror(errno));
        return -1;
    }
    g_fb = b->fb_map;
    b->first_frame_marker[0] = '\0';
    if (snprintf(b->first_frame_marker, sizeof(b->first_frame_marker), "%s.first-frame", path)
            >= (int)sizeof(b->first_frame_marker)) {
        b->first_frame_marker[0] = '\0';
    }

    b->width = width;
    b->height = height;
    b->seq = 0;
    b->frame_ready = false;

    fb_write_u32(0, FB_MAGIC);
    fb_write_u32(4, FB_VERSION);
    fb_write_u32(8, width);
    fb_write_u32(12, height);
    fb_write_u32(16, width * 4);
    fb_write_u32(20, FB_FORMAT_ARGB8888);
    fb_write_u32(24, 0);
    fb_write_u32(28, FB_FLAG_READY);
    /* v2: bounding box of pixels changed by the latest frame. Full frame until one is
       copied, so a consumer can always initialize its surface. */
    fb_write_u32(32, 0);
    fb_write_u32(36, 0);
    fb_write_u32(40, width);
    fb_write_u32(44, height);
    return 0;
}

/* ------------------------------------------------------------------ input socket */

static int connect_input_socket(struct bridge *b, const char *name) {
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    /* Abstract namespace: the Android app owns a LocalServerSocket with this name. */
    addr.sun_path[0] = '\0';
    strncpy(addr.sun_path + 1, name, sizeof(addr.sun_path) - 2);
    socklen_t len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name));

    if (connect(fd, (struct sockaddr *)&addr, len) != 0) {
        close(fd);
        return -1;
    }

    /* Non-blocking from here on. The main loop drains this socket after poll() says
       it is readable, and a blocking fd would put an end to the whole bridge the
       moment the drain loop reads once too often: the final read() of the drain
       finds no data and blocks forever, so no frame is ever captured again and no
       input is injected again - the desktop freezes mid-screen while every process
       involved stays happily alive. That is exactly what made the desktop go black
       and unresponsive after the first touch. */
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags >= 0) fcntl(fd, F_SETFL, flags | O_NONBLOCK);

    b->input_fd = fd;
    return 0;
}

/* ------------------------------------------------------------------ virtual input */

/* A strictly increasing event timestamp (milliseconds).
   See struct bridge::last_event_time for why it must not repeat. */
static uint32_t next_event_time(struct bridge *b) {
    uint32_t t = (uint32_t)now_ms();
    if (b->last_event_time && t <= b->last_event_time) t = b->last_event_time + 1;
    b->last_event_time = t;
    return t;
}

/* The protocol calls below only queue requests; the caller flushes once per batch of input
   records. A flush per injected event is a syscall per touch sample, and under proot every
   syscall is trapped, which is what made pointer movement lag behind the finger. */
static void sync_modifiers(struct bridge *b) {
    if (!b->keyboard) return;
    zwp_virtual_keyboard_v1_modifiers(b->keyboard, b->mods_depressed, 0, 0, 0);
}

static void inject_key(struct bridge *b, uint32_t code, uint32_t state) {
    if (!b->keyboard) return;
    zwp_virtual_keyboard_v1_key(b->keyboard, next_event_time(b), code, state);
    b->force_capture = true;
    b->input_settle_until_ms = now_ms() + 500;
}

static void inject_modifiers(struct bridge *b, uint32_t mods, bool down) {
    if (!b->keyboard || !mods) return;
    if (down) {
        if (mods & MOD_CTRL) {
            inject_key(b, KEY_LEFTCTRL, 1);
            b->mods_depressed |= b->mod_mask_ctrl;
        }
        if (mods & MOD_ALT) {
            inject_key(b, KEY_LEFTALT, 1);
            b->mods_depressed |= b->mod_mask_alt;
        }
        if (mods & MOD_SHIFT) {
            inject_key(b, KEY_LEFTSHIFT, 1);
            b->mods_depressed |= b->mod_mask_shift;
        }
    } else {
        if (mods & MOD_SHIFT) {
            inject_key(b, KEY_LEFTSHIFT, 0);
            b->mods_depressed &= ~b->mod_mask_shift;
        }
        if (mods & MOD_ALT) {
            inject_key(b, KEY_LEFTALT, 0);
            b->mods_depressed &= ~b->mod_mask_alt;
        }
        if (mods & MOD_CTRL) {
            inject_key(b, KEY_LEFTCTRL, 0);
            b->mods_depressed &= ~b->mod_mask_ctrl;
        }
    }
    sync_modifiers(b);
}

/* Move the inner Lomiri pointer to the absolute output position (x,y).

   See struct bridge::pointer_homed for why a homing step is needed before the
   first motion. Coordinates are clamped to the output so an out-of-range value
   can never disturb the I == L invariant. */
static void pointer_move_to(struct bridge *b, int32_t x, int32_t y) {
    if (!b->pointer || !b->width || !b->height) return;
    if (x < 0) x = 0;
    if (y < 0) y = 0;
    if ((uint32_t)x >= b->width) x = (int32_t)b->width - 1;
    if ((uint32_t)y >= b->height) y = (int32_t)b->height - 1;
    /* Use the extents Mir cached when it created the virtual pointer (see
       struct bridge::vp_x_extent): with x_extent == cached width the compositor's
       scaled position is the target coordinate itself, even if the output has
       since been resized for landscape/portrait. */
    uint32_t x_extent = b->vp_x_extent ? b->vp_x_extent : b->width;
    uint32_t y_extent = b->vp_y_extent ? b->vp_y_extent : b->height;
    if (!b->pointer_homed) {
        zwlr_virtual_pointer_v1_motion_absolute(b->pointer, next_event_time(b), 0, 0,
                                                x_extent, y_extent);
        zwlr_virtual_pointer_v1_frame(b->pointer);
        zwlr_virtual_pointer_v1_motion_absolute(b->pointer, next_event_time(b),
                                                b->width - 1, b->height - 1,
                                                x_extent, y_extent);
        zwlr_virtual_pointer_v1_frame(b->pointer);
        b->pointer_homed = true;
    }
    zwlr_virtual_pointer_v1_motion_absolute(b->pointer, next_event_time(b), (uint32_t)x,
                                            (uint32_t)y, x_extent, y_extent);
    zwlr_virtual_pointer_v1_frame(b->pointer);
}

static void inject_touch(struct bridge *b, int action, int32_t x, int32_t y, uint32_t button) {
    /* Say so once instead of dropping input silently: "clicks do not work at all" and
       "the compositor has no virtual pointer" are the same symptom from the app side. */
    if (!b->pointer) {
        static bool warned = false;
        if (!warned) {
            warned = true;
            log_msg("WARNING: touch input received but this compositor offers no virtual pointer "
                    "(zwlr_virtual_pointer_manager_v1); input is dropped");
        }
        return;
    }
    if (!b->width || !b->height) return;
    /* The first few events, so a session that receives input but shows no reaction can be
       told apart from one that never received any. */
    if (b->input_debug || b->logged_events < 12) {
        b->logged_events++;
        log_msg("input: action %d at %d,%d (button 0x%x, output %ux%u)", action, x, y, button,
                b->width, b->height);
    }
    /* Ask for the resulting frame right away (see struct bridge::force_capture), and
       keep asking at a fast cadence briefly: the first capture often races ahead of
       the shell's repaint and comes back unchanged. */
    b->force_capture = true;
    b->input_settle_until_ms = now_ms() + 500;
    /* The Android side sends the evdev button to press in the record's code field, so a
       long press can be a real right-click and a middle mouse button works natively. */
    if (button != BTN_LEFT && button != BTN_RIGHT && button != BTN_MIDDLE) button = BTN_LEFT;
    switch (action) {
        case TOUCH_DOWN:
            /* A separate motion event before the press: a press at a position the compositor
               has not been told about yet is delivered to whatever was under the old position
               (a click on the previous window), which reads as "clicks do not work". */
            pointer_move_to(b, x, y);
            zwlr_virtual_pointer_v1_button(b->pointer, next_event_time(b), button, 1);
            break;
        case TOUCH_MOVE:
            pointer_move_to(b, x, y);
            break;
        case TOUCH_UP:
            zwlr_virtual_pointer_v1_button(b->pointer, next_event_time(b), button, 0);
            break;
        default:
            return;
    }
    zwlr_virtual_pointer_v1_frame(b->pointer);
    /* Flush here as well as at the end of the batch: an event that never leaves this
       process is indistinguishable from a compositor that ignores it, and the return
       value is the only place that difference is visible. */
    if (wl_display_flush(b->display) < 0 && errno != EAGAIN)
        log_msg("input: flushing the injected event failed: %s", strerror(errno));
}

/* Assign a spare XKB keycode to a Unicode code point, re-upload the keymap if the
   codepoint is not cached yet, and return the evdev scan code (0 on failure).
   Implemented with the keymap installation code below. */
static uint32_t unicode_keycode_for(struct bridge *b, uint32_t codepoint);

static void inject_text(struct bridge *b, uint32_t codepoint) {
    /* Text injection uses the virtual keyboard: look the code point up in the keymap's
     * reverse table and press/release the corresponding evdev scan code, holding Shift for
     * shifted symbols. Non-ASCII code points are assigned a spare keycode on demand. */
    if (!b->keyboard || codepoint == 0) return;
    uint32_t code;
    bool shift = false;
    if (codepoint < 128 && b->text_keycode[codepoint] != 0) {
        code = b->text_keycode[codepoint];
        shift = b->text_shift[codepoint];
    } else {
        code = unicode_keycode_for(b, codepoint);
        if (code == 0) {
            log_msg("text: no keymap entry for U+%04X", codepoint);
            return;
        }
    }
    if (shift) {
        inject_key(b, KEY_LEFTSHIFT, 1);
        b->mods_depressed |= b->mod_mask_shift;
        sync_modifiers(b);
    }
    inject_key(b, code, 1);
    inject_key(b, code, 0);
    if (shift) {
        inject_key(b, KEY_LEFTSHIFT, 0);
        b->mods_depressed &= ~b->mod_mask_shift;
        sync_modifiers(b);
    }
}

static void inject_scroll(struct bridge *b, int32_t dx, int32_t dy) {
    if (!b->pointer) return;
    if (dx == 0 && dy == 0) return;
    uint32_t t = next_event_time(b);
    b->force_capture = true;
    b->input_settle_until_ms = now_ms() + 500;
    if (b->input_debug || b->logged_events < 16) {
        b->logged_events++;
        log_msg("input: scroll dx=%d dy=%d", dx, dy);
    }
    zwlr_virtual_pointer_v1_axis_source(b->pointer, WL_POINTER_AXIS_SOURCE_WHEEL);
    if (dy != 0) {
        zwlr_virtual_pointer_v1_axis(b->pointer, t, WL_POINTER_AXIS_VERTICAL_SCROLL,
                                     wl_fixed_from_int(dy));
    }
    if (dx != 0) {
        zwlr_virtual_pointer_v1_axis(b->pointer, t, WL_POINTER_AXIS_HORIZONTAL_SCROLL,
                                     wl_fixed_from_int(dx));
    }
    zwlr_virtual_pointer_v1_frame(b->pointer);
    if (wl_display_flush(b->display) < 0 && errno != EAGAIN)
        log_msg("input: flushing scroll event failed: %s", strerror(errno));
}

static void handle_input_record(struct bridge *b, const uint8_t *rec) {
    uint8_t type = rec[0];
    uint8_t action = rec[1];
    int32_t x, y;
    uint32_t code, mods;
    memcpy(&x, rec + 4, 4);
    memcpy(&y, rec + 8, 4);
    memcpy(&code, rec + 12, 4);
    memcpy(&mods, rec + 16, 4);

    switch (type) {
        case INPUT_TYPE_TOUCH:
            inject_touch(b, action, x, y, code);
            break;
        case INPUT_TYPE_KEY:
            if (b->input_debug || mods != 0) {
                log_msg("input: key code=%u action=%u mods=0x%x", code, action, mods);
            }
            if (action == 0) {
                inject_modifiers(b, mods, true);
                inject_key(b, code, 1);
            } else {
                inject_key(b, code, 0);
                inject_modifiers(b, mods, false);
            }
            break;
        case INPUT_TYPE_TEXT:
            inject_text(b, code);
            break;
        case INPUT_TYPE_SCROLL:
            inject_scroll(b, x, y);
            break;
        case INPUT_TYPE_WAKE:
            /* The host changed something the guest renders without sending pointer or key
               input (for example the sidebar control file). Capture now and keep the fast
               settle cadence so the first capture may precede the shell's repaint. */
            b->force_capture = true;
            b->input_settle_until_ms = now_ms() + 500;
            if (b->input_debug) log_msg("input: wake");
            break;
        default:
            break;
    }
}

/* ------------------------------------------------------------------ shm buffers */

static void create_shm_buffer(struct bridge *b, uint32_t width, uint32_t height, uint32_t stride,
                              uint32_t format) {
    size_t size = (size_t)stride * height;
    int fd = memfd_create("termub-bridge-shm", MFD_CLOEXEC);
    if (fd < 0) {
        /* memfd_create is not universally available (some proot/seccomp
           combinations refuse it). /dev/shm always is: the host script binds the
           app's tmp/shm directory onto it. Without this fallback a refused
           memfd turns into a silently black desktop: no buffer, no copy
           request, and the app never sees a frame. */
        char name[64];
        snprintf(name, sizeof(name), "/termub-bridge-%d", (int)getpid());
        fd = shm_open(name, O_RDWR | O_CREAT | O_EXCL, 0600);
        if (fd >= 0) {
            shm_unlink(name);
            log_msg("memfd_create unavailable (%s); using /dev/shm instead", strerror(errno));
        }
    }
    if (fd < 0) {
        log_msg("ERROR: cannot create a shared memory buffer for the capture: %s",
                strerror(errno));
        fb_set_flag(FB_FLAG_ERROR, true);
        return;
    }
    if (ftruncate(fd, (off_t)size) != 0) {
        log_msg("ERROR: cannot size the capture buffer (%zu bytes): %s", size, strerror(errno));
        fb_set_flag(FB_FLAG_ERROR, true);
        close(fd);
        return;
    }
    void *data = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (data == MAP_FAILED) {
        log_msg("ERROR: cannot map the capture buffer (%zu bytes): %s", size, strerror(errno));
        fb_set_flag(FB_FLAG_ERROR, true);
        close(fd);
        return;
    }

    if (b->buffer) {
        wl_buffer_destroy(b->buffer);
        b->buffer = NULL;
    }
    if (b->shm_data) {
        munmap(b->shm_data, b->shm_size);
    }

    b->shm_data = data;
    b->shm_size = size;
    b->shm_format = format;
    b->buf_width = width;
    b->buf_height = height;
    b->buf_stride = stride;

    struct wl_shm_pool *pool = wl_shm_create_pool(b->shm, fd, (int32_t)size);
    b->buffer = wl_shm_pool_create_buffer(pool, 0, (int32_t)width, (int32_t)height,
                                          (int32_t)stride, (int)format);
    wl_shm_pool_destroy(pool);
    close(fd);
    b->have_buffer = true;
}

/* Copy the captured frame into the shared framebuffer.

   @return true when the pixels differ from what is already published.

   The channel swizzle and the change detection are done one 32-bit pixel at a time: the
   byte-at-a-time version did four loads and four stores per pixel, and the desktop is
   re-captured at up to 60 fps, so the conversion alone was a measurable share of the CPU
   the software compositor needs. A pixel that is unchanged is also not written again (the
   write would dirty the shared page for no reason), and the comparison it needs anyway is
   what lets the caller skip publishing a frame nobody can see a difference in. */
static bool copy_frame_to_fb(struct bridge *b) {
    if (!b->have_buffer || !b->fb_map) return false;

    uint8_t *src = (uint8_t *)b->shm_data;
    uint8_t *dst = b->fb_map + FB_HEADER_SIZE;
    uint32_t copy_w = b->buf_width < b->width ? b->buf_width : b->width;
    uint32_t copy_h = b->buf_height < b->height ? b->buf_height : b->height;
    uint32_t dst_stride = b->width * 4;
    bool changed = false;
    uint32_t min_x = copy_w, max_x = 0, min_y = copy_h, max_y = 0;

    for (uint32_t row = 0; row < copy_h; row++) {
        /* Mir always reports ZWLR_SCREENCOPY_FRAME_V1_FLAGS_Y_INVERT and writes
           the capture bottom-up, so the rows have to be flipped back. */
        uint32_t src_row = b->y_invert ? (b->buf_height - 1u - row) : row;
        const uint8_t *s8 = src + (size_t)src_row * b->buf_stride;
        uint8_t *d8 = dst + (size_t)row * dst_stride;
        /* Both strides are multiples of four (width * 4), and the framebuffer's pixel area
           starts after a 48-byte header, so these rows are 4-byte aligned. */
        const uint32_t *s = (const uint32_t *)(const void *)s8;
        uint32_t *d = (uint32_t *)(void *)d8;

        for (uint32_t col = 0; col < copy_w; col++) {
            /* wl_shm ARGB8888 is B,G,R,A in memory; Bitmap.Config.ARGB_8888 (and
               copyPixelsFromBuffer) wants R,G,B,A. Alpha is forced opaque because
               this is composited display content presented on an opaque surface. */
            uint32_t p = s[col];
            uint32_t v = 0xFF000000u
                | (p & 0x0000FF00u)
                | ((p & 0x00FF0000u) >> 16)
                | ((p & 0x000000FFu) << 16);
            if (d[col] != v) {
                d[col] = v;
                changed = true;
                if (col < min_x) min_x = col;
                if (col > max_x) max_x = col;
                if (row < min_y) min_y = row;
                if (row > max_y) max_y = row;
            }
        }
    }
    if (!changed) return false;

    b->seq++;
    /* Publish the dirty bounding box and pixels before the sequence number: the
       Android side treats a changed seq as "the pixels are complete" and must never
       read a frame that was only half written. */
    __sync_synchronize();
    fb_write_u32(32, min_x);
    fb_write_u32(36, min_y);
    fb_write_u32(40, max_x - min_x + 1u);
    fb_write_u32(44, max_y - min_y + 1u);
    __sync_synchronize();
    fb_write_u32(24, b->seq);
    fb_set_flag(FB_FLAG_STALLED, false);
    if (b->stalls) b->stalls = 0;
    return true;
}

/* Sampled "is there anything on screen" check, used only for the progress log
   lines so a black desktop can be told apart from a desktop that never
   captured (and from one that shows a wall of a single colour).

   Samples whole pixels: the copy forces alpha to 0xFF for every pixel, so any
   check that walks bytes would call an all-black frame "mostly non-black" and
   make this diagnostic useless. */
static uint32_t sampled_nonblack_pixels(struct bridge *b, uint32_t *sampled) {
    const uint8_t *p;
    size_t pixels, step, i, off;
    uint32_t nonblack = 0, count = 0;

    if (sampled) *sampled = 0;
    if (!b->fb_map) return 0;
    p = b->fb_map + FB_HEADER_SIZE;
    pixels = (size_t)b->width * b->height;
    step = pixels / 4096u;
    if (step < 1) step = 1;
    for (i = 0; i < pixels; i += step) {
        off = i * 4;
        count++;
        if (p[off] || p[off + 1] || p[off + 2]) nonblack++;
    }
    if (sampled) *sampled = count;
    return nonblack;
}

/* Cheap fingerprint of the sampled pixels, so the log can say whether the
   compositor is still drawing something new or has been serving the same frame
   for a while (an idle desktop looks exactly as blank as a stuck one). */
static uint64_t sampled_frame_fingerprint(struct bridge *b) {
    const uint8_t *p;
    size_t pixels, step, i, off;
    uint64_t hash = 1469598103934665603ull; /* FNV-1a offset basis */

    if (!b->fb_map) return 0;
    p = b->fb_map + FB_HEADER_SIZE;
    pixels = (size_t)b->width * b->height;
    step = pixels / 4096u;
    if (step < 1) step = 1;
    for (i = 0; i < pixels; i += step) {
        off = i * 4;
        for (unsigned c = 0; c < 3; c++) {
            hash ^= p[off + c];
            hash *= 1099511628211ull;
        }
    }
    return hash;
}

/* The same "is there anything on screen" check, but on the capture buffer itself,
   so it can be done *before* a frame is published into the framebuffer. */
static uint32_t sample_shm_nonblack(struct bridge *b, uint32_t *sampled) {
    const uint8_t *p;
    size_t pixels, step, i, off;
    uint32_t nonblack = 0, count = 0;

    if (sampled) *sampled = 0;
    if (!b->have_buffer || !b->shm_data || !b->buf_width || !b->buf_stride) return 0;
    p = b->shm_data;
    pixels = (size_t)b->buf_width * b->buf_height;
    step = pixels / 4096u;
    if (step < 1) step = 1;
    for (i = 0; i < pixels; i += step) {
        off = (i / b->buf_width) * b->buf_stride + (i % b->buf_width) * 4;
        count++;
        if (p[off] || p[off + 1] || p[off + 2]) nonblack++;
    }
    if (sampled) *sampled = count;
    return nonblack;
}

/* ------------------------------------------------------------------ screencopy */

/* Ask the compositor to render the captured output into our wl_shm buffer. This
   is what actually makes the compositor produce a frame: without it the
   protocol never advances past the "buffer" event and no "ready" ever arrives,
   so the Android side would only ever see the empty framebuffer (a black
   screen). Version 3 clients have to wait for "buffer_done"; version 1/2 clients
   must send the request as soon as they have created the buffer. */
static void sc_send_copy(struct bridge *b) {
    if (!b->frame || b->copy_sent || !b->buffer) return;
    zwlr_screencopy_frame_v1_copy(b->frame, b->buffer);
    b->copy_sent = true;
}

static void sc_finish(struct bridge *b) {
    if (b->frame) {
        zwlr_screencopy_frame_v1_destroy(b->frame);
        b->frame = NULL;
    }
    b->copy_sent = false;
    b->capture_pending = false;
}

static void sc_buffer(void *data, struct zwlr_screencopy_frame_v1 *frame, uint32_t format,
                      uint32_t width, uint32_t height, uint32_t stride) {
    struct bridge *b = data;
    b->frame = frame;
    b->copy_sent = false;

    /* The compositor can change the size of its output while the bridge stays attached:
       Mir's screen-rotation shortcut (Ctrl-Alt-arrow, enabled with --screen-rotation) swaps
       the logical width and height of the display. The app sizes its view from the geometry
       in the shared header, so following the new size here is what makes a rotation a repaint
       of the same session instead of a restart of the whole guest. Without it the app keeps
       reading the new, wider rows with the old row length - a sheared desktop.

       Only sizes that fit the mapping the app allocated are adopted; anything else is a
       compositor bug (or a surface bigger than the window) and keeps the previous geometry. */
    if (width > 0 && height > 0 && (width != b->width || height != b->height)) {
        size_t needed = FB_HEADER_SIZE + (size_t)width * height * 4;
        if (needed <= b->fb_capacity) {
            log_msg("output resized %ux%u -> %ux%u; following it", b->width, b->height, width,
                    height);
            b->width = width;
            b->height = height;
            b->seq = 0;
            b->pointer_homed = false;
            fb_write_u32(8, width);
            fb_write_u32(12, height);
            fb_write_u32(16, width * 4);
            /* Publish no frame for the new geometry until one has been copied into it. */
            fb_write_u32(24, 0);
            fb_write_u32(32, 0);
            fb_write_u32(36, 0);
            fb_write_u32(40, width);
            fb_write_u32(44, height);
        } else {
            log_msg("ignoring an output size of %ux%u: it needs %zu bytes but only %zu are "
                    "mapped", width, height, needed, b->fb_capacity);
        }
    }

    /* Reuse the capture buffer as long as the format and geometry match. The
       compositor sends a buffer event for every frame; creating a fresh memfd,
       mmapping and faulting it in, plus a new wl_shm pool/buffer, for every
       capture cost several trapped syscalls per frame under proot and forced
       the compositor to remap a multi-megabyte buffer each time. */
    if (!b->have_buffer || !b->buffer || b->shm_format != format ||
        b->buf_width != width || b->buf_height != height || b->buf_stride != stride) {
        create_shm_buffer(b, width, height, stride, format);
    }
    if (b->sc_version < 3) sc_send_copy(b);
}

static void sc_buffer_done(void *data, struct zwlr_screencopy_frame_v1 *frame) {
    (void)frame;
    struct bridge *b = data;
    sc_send_copy(b);
}

static void sc_flags(void *data, struct zwlr_screencopy_frame_v1 *frame, uint32_t flags) {
    (void)frame;
    struct bridge *b = data;
    b->y_invert = (flags & ZWLR_SCREENCOPY_FRAME_V1_FLAGS_Y_INVERT) != 0;
}

static void sc_ready(void *data, struct zwlr_screencopy_frame_v1 *frame, uint32_t tv_sec_hi,
                     uint32_t tv_sec_lo, uint32_t tv_nsec) {
    (void)frame;
    (void)tv_sec_hi;
    (void)tv_sec_lo;
    (void)tv_nsec;
    struct bridge *b = data;

    uint32_t sampled = 0;
    uint32_t nonblack = sample_shm_nonblack(b, &sampled);
    bool black = (nonblack == 0);
    if (black) b->consecutive_black++;
    else b->consecutive_black = 0;

    /* Never paint a black frame over real content. The compositor's first captures
       are black because the shell has not drawn anything yet, and the first capture
       after a re-attach is black as well. Publishing those would hide the app's own
       "starting" state behind a black screen; and once content *has* been shown, a
       single black capture (the desktop going idle, or a re-attach) would replace a
       perfectly good desktop with a black one that never comes back - an idle
       desktop produces no further frame to correct it with. A desktop that really is
       blank is published after a few consecutive black captures. */
    if (black && (!b->content_published || b->consecutive_black < BLACK_FRAMES_BEFORE_PUBLISH)) {
        if (b->consecutive_black == 1)
            log_msg("captured frame is entirely black; not publishing it - the desktop "
                    "has nothing on screen yet");
        sc_finish(b);
        return;
    }
    if (black)
        log_msg("WARNING: the compositor has served %u black frames in a row; the desktop "
                "is blank", b->consecutive_black);

    if (!copy_frame_to_fb(b)) {
        /* The compositor answered, but the picture is exactly the one already published:
           a static desktop, or a capture requested between two changes. Publishing it
           again would only make the app copy and upload the same pixels, so the app would
           burn CPU presenting a frame, and the guest CPU is what draws the next one. */
        if (b->unchanged_captures++ == 0) {
            uint64_t now = now_ms();
            if (!b->last_unchanged_log_ms || now - b->last_unchanged_log_ms >= 10000) {
                log_msg("the compositor served an unchanged frame; not publishing it again");
                b->last_unchanged_log_ms = now;
            }
        }
        sc_finish(b);
        return;
    }
    b->unchanged_captures = 0;
    b->last_change_ms = now_ms();
    if (!black) b->content_published = true;
    b->frame_ready = true;
    b->frames_written++;
    if (b->frames_written == 1 && b->first_frame_marker[0]) {
        int mfd = open(b->first_frame_marker, O_WRONLY | O_CREAT | O_TRUNC, 0644);
        if (mfd >= 0) close(mfd);
    }
    if (b->frames_written == 1 || (b->frames_written % FRAME_LOG_INTERVAL) == 0) {
        /* Once the compositor has been serving the same picture for a while, re-running
           the full-frame fingerprint every FRAME_LOG_INTERVAL frames adds a full pixel
           scan for no new information. Stop fingerprinting a frozen screen; the "unchanged
           for N reports" line has already told the user what they need to know. */
        if (b->frozen_reports > 0) {
            log_msg("frame %u captured (%ux%u, %u sampled pixels, %u non-black; unchanged)",
                    (unsigned)b->frames_written, b->buf_width, b->buf_height,
                    sampled, nonblack);
        } else {
            uint64_t fingerprint = sampled_frame_fingerprint(b);
            log_msg("frame %u captured (%ux%u, %u sampled pixels, %u non-black)",
                    (unsigned)b->frames_written, b->buf_width, b->buf_height,
                    sampled, nonblack);
            if (nonblack == 0) {
                log_msg("WARNING: the published frame is entirely black");
            } else if (fingerprint == b->last_fingerprint) {
                /* Same picture as the last report: either a genuinely static screen
                   (idle desktop, a solid wallpaper) or a compositor that stopped
                   drawing while still answering capture requests. */
                b->frozen_reports++;
                if (b->frozen_reports % 6 == 0)
                    log_msg("WARNING: the compositor has served an unchanged frame for %u "
                            "consecutive reports (~%us): the desktop is idle, or the shell "
                            "is not drawing anything",
                            (unsigned)b->frozen_reports,
                            (unsigned)(b->frozen_reports * (FRAME_LOG_INTERVAL / 30u)));
            } else {
                b->frozen_reports = 0;
            }
            b->last_fingerprint = fingerprint;
        }
    }
    sc_finish(b);
}

static void sc_failed(void *data, struct zwlr_screencopy_frame_v1 *frame) {
    (void)frame;
    struct bridge *b = data;
    log_msg("screencopy: the compositor could not capture the output");
    sc_finish(b);
}

static void sc_damage(void *data, struct zwlr_screencopy_frame_v1 *frame, uint32_t x, uint32_t y,
                      uint32_t width, uint32_t height) {
    (void)data;
    (void)frame;
    (void)x;
    (void)y;
    (void)width;
    (void)height;
}

static void sc_linux_dmabuf(void *data, struct zwlr_screencopy_frame_v1 *frame, uint32_t format,
                            uint32_t width, uint32_t height) {
    (void)data;
    (void)frame;
    (void)format;
    (void)width;
    (void)height;
}


static const struct zwlr_screencopy_frame_v1_listener sc_frame_listener = {
    .buffer = sc_buffer,
    .flags = sc_flags,
    .ready = sc_ready,
    .failed = sc_failed,
    .damage = sc_damage,
    .linux_dmabuf = sc_linux_dmabuf,
    .buffer_done = sc_buffer_done,
};


static void request_capture(struct bridge *b) {
    if (b->capture_pending || b->frame || !b->screencopy || !b->output) return;
    struct zwlr_screencopy_frame_v1 *frame =
        zwlr_screencopy_manager_v1_capture_output(b->screencopy, 0, b->output);
    if (!frame) return;
    zwlr_screencopy_frame_v1_add_listener(frame, &sc_frame_listener, b);
    b->capture_pending = true;
    b->capture_started_ms = now_ms();
}

/* ------------------------------------------------------------------ registry */

static void registry_global(void *data, struct wl_registry *registry, uint32_t name,
                            const char *interface, uint32_t version) {
    struct bridge *b = data;

    if (strcmp(interface, wl_shm_interface.name) == 0) {
        b->shm = wl_registry_bind(registry, name, &wl_shm_interface, 1);
    } else if (strcmp(interface, wl_output_interface.name) == 0) {
        if (!b->output)
            b->output = wl_registry_bind(registry, name, &wl_output_interface, version < 3 ? version : 3);
    } else if (strcmp(interface, wl_seat_interface.name) == 0) {
        if (!b->seat) b->seat = wl_registry_bind(registry, name, &wl_seat_interface, 5);
    } else if (strcmp(interface, zwlr_screencopy_manager_v1_interface.name) == 0) {
        /* Bind the highest version we understand, but no higher than the
           compositor offers: the copy request is sent after buffer_done from
           version 3 on, and immediately after buffer below that. */
        b->sc_version = version < 3 ? version : 3;
        b->screencopy_v1 = wl_registry_bind(registry, name, &zwlr_screencopy_manager_v1_interface,
                                         b->sc_version);
        b->screencopy = b->screencopy_v1;
    } else if (strcmp(interface, zwp_virtual_keyboard_manager_v1_interface.name) == 0) {
        b->vk_manager = wl_registry_bind(registry, name, &zwp_virtual_keyboard_manager_v1_interface, 1);
    } else if (strcmp(interface, zwlr_virtual_pointer_manager_v1_interface.name) == 0) {
        b->vp_manager = wl_registry_bind(registry, name, &zwlr_virtual_pointer_manager_v1_interface, 2);
    }
}

static void registry_global_remove(void *data, struct wl_registry *registry, uint32_t name) {
    (void)data;
    (void)registry;
    (void)name;
}

static const struct wl_registry_listener registry_listener = {
    .global = registry_global,
    .global_remove = registry_global_remove,
};

/* ------------------------------------------------------------------ virtual keyboard keymap */

/* Find the '}' matching the '{' at open (the keymap text has no nested braces in
   the section headers and key definitions are balanced). */
static const char *find_matching_brace(const char *open) {
    int depth = 0;
    for (const char *p = open; *p; p++) {
        if (*p == '{') depth++;
        else if (*p == '}') {
            depth--;
            if (depth == 0) return p;
        }
    }
    return NULL;
}

/* Upload keymap text to the compositor through a memfd. Reused both for the initial
   keymap and for on-demand Unicode symbol updates on the existing virtual keyboard. */
static bool upload_keymap_text(struct bridge *b, const char *text, size_t len) {
    if (!b->vk_manager || !b->seat || !text || len == 0) return false;
    int fd = memfd_create("termub-keymap", MFD_CLOEXEC);
    if (fd < 0) {
        log_msg("could not create keymap fd: %s", strerror(errno));
        return false;
    }
    bool ok = false;
    if (ftruncate(fd, (off_t)len) == 0) {
        void *m = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
        if (m != MAP_FAILED) {
            memcpy(m, text, len);
            munmap(m, len);
            if (!b->keyboard) {
                b->keyboard = zwp_virtual_keyboard_manager_v1_create_virtual_keyboard(b->vk_manager, b->seat);
            }
            if (b->keyboard) {
                zwp_virtual_keyboard_v1_keymap(b->keyboard, WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1, fd, (uint32_t)len);
                ok = true;
            }
        }
    }
    close(fd);
    return ok;
}

/* Build the base keymap text with spare keycode definitions in xkb_keycodes and
   symbols for the currently assigned Unicode slots in xkb_symbols. */
static bool build_unicode_keymap(struct bridge *b, char **out_text, size_t *out_len) {
    const char *base = b->base_keymap;
    if (!base || b->unicode_slot_count == 0) return false;
    const char *kc_sec = strstr(base, "xkb_keycodes");
    const char *kc_open = kc_sec ? strchr(kc_sec, '{') : NULL;
    const char *kc_close = kc_open ? find_matching_brace(kc_open) : NULL;
    const char *sym_sec = kc_close ? strstr(kc_close, "xkb_symbols") : NULL;
    const char *sym_open = sym_sec ? strchr(sym_sec, '{') : NULL;
    const char *sym_close = sym_open ? find_matching_brace(sym_open) : NULL;
    if (!kc_close || !sym_close) return false;

    size_t kc_size = (size_t)b->unicode_slot_count * 48u + 1u;
    size_t sym_size = (size_t)b->unicode_slot_count * 96u + 1u;
    char *kc_ins = malloc(kc_size);
    char *sym_ins = malloc(sym_size);
    if (!kc_ins || !sym_ins) {
        free(kc_ins);
        free(sym_ins);
        return false;
    }
    size_t kc_len = 0, sym_len = 0;
    for (unsigned i = 0; i < b->unicode_slot_count; i++) {
        kc_len += (size_t)snprintf(kc_ins + kc_len, kc_size - kc_len,
            "\t<%s%02u> = %u;\n", b->unicode_prefix, i, b->unicode_xkb_keycode[i]);
        uint32_t cp = b->unicode_codepoint[i];
        if (cp != 0) {
            sym_len += (size_t)snprintf(sym_ins + sym_len, sym_size - sym_len,
                "\tkey <%s%02u> { type[Group1]=\"ONE_LEVEL\", [ U%04X ] };\n",
                b->unicode_prefix, i, cp);
        }
    }
    size_t kc_off = (size_t)(kc_close - base);
    size_t sym_off = (size_t)(sym_close - base);
    size_t total = b->base_keymap_len + kc_len + sym_len;
    char *text = malloc(total + 1);
    if (!text) {
        free(kc_ins);
        free(sym_ins);
        return false;
    }
    char *p = text;
    memcpy(p, base, kc_off); p += kc_off;
    memcpy(p, kc_ins, kc_len); p += kc_len;
    memcpy(p, base + kc_off, sym_off - kc_off); p += sym_off - kc_off;
    memcpy(p, sym_ins, sym_len); p += sym_len;
    size_t tail = b->base_keymap_len - sym_off;
    memcpy(p, base + sym_off, tail); p += tail;
    *p = '\0';
    free(kc_ins);
    free(sym_ins);
    *out_text = text;
    *out_len = total;
    return true;
}

static bool upload_unicode_keymap(struct bridge *b) {
    char *text = NULL;
    size_t len = 0;
    if (!build_unicode_keymap(b, &text, &len)) return false;
    bool ok = upload_keymap_text(b, text, len + 1);
    free(text);
    return ok;
}

static uint32_t unicode_keycode_for(struct bridge *b, uint32_t codepoint) {
    if (!b->base_keymap || b->unicode_slot_count == 0 || !b->keyboard) return 0;
    for (unsigned i = 0; i < b->unicode_slot_count; i++) {
        if (b->unicode_codepoint[i] == codepoint)
            return b->unicode_xkb_keycode[i] - 8; /* Mir adds +8 back for XKB */
    }
    unsigned slot = b->unicode_slot_count;
    for (unsigned i = 0; i < b->unicode_slot_count; i++) {
        if (b->unicode_codepoint[i] == 0) {
            slot = i;
            break;
        }
    }
    if (slot == b->unicode_slot_count) {
        slot = b->unicode_next_slot % b->unicode_slot_count;
        b->unicode_next_slot = (slot + 1) % b->unicode_slot_count;
    }
    uint32_t old = b->unicode_codepoint[slot];
    b->unicode_codepoint[slot] = codepoint;
    if (!upload_unicode_keymap(b)) {
        b->unicode_codepoint[slot] = old;
        log_msg("text: could not extend keymap for U+%04X", codepoint);
        return 0;
    }
    if (b->input_debug || b->unicode_logged < 12) {
        b->unicode_logged++;
        log_msg("text: assigned U+%04X to keycode %u", codepoint, b->unicode_xkb_keycode[slot]);
    }
    return b->unicode_xkb_keycode[slot] - 8;
}

static void install_keymap(struct bridge *b) {
    if (!b->vk_manager || !b->seat) return;

    struct xkb_context *ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    struct xkb_keymap *keymap =
        ctx ? xkb_keymap_new_from_names(ctx, NULL, XKB_KEYMAP_COMPILE_NO_FLAGS) : NULL;
    if (!keymap) {
        log_msg("could not build xkb keymap; keyboard injection unavailable");
        if (ctx) xkb_context_unref(ctx);
        return;
    }
    xkb_mod_index_t ci = xkb_keymap_mod_get_index(keymap, XKB_MOD_NAME_CTRL);
    xkb_mod_index_t ai = xkb_keymap_mod_get_index(keymap, XKB_MOD_NAME_ALT);
    xkb_mod_index_t si = xkb_keymap_mod_get_index(keymap, XKB_MOD_NAME_SHIFT);
    b->mod_mask_ctrl = (ci != XKB_MOD_INVALID) ? (1u << ci) : (1u << 2);
    b->mod_mask_alt = (ai != XKB_MOD_INVALID) ? (1u << ai) : (1u << 3);
    b->mod_mask_shift = (si != XKB_MOD_INVALID) ? (1u << si) : (1u << 0);
    b->mods_depressed = 0;
    log_msg("keymap modifier masks: ctrl=0x%x alt=0x%x shift=0x%x",
            b->mod_mask_ctrl, b->mod_mask_alt, b->mod_mask_shift);

    /* Build the text-injection table from this keymap instead of assuming an ASCII/keysym
       relation: zwp_virtual_keyboard_v1.key carries a Linux evdev scan code, and the XKB
       keycode for a character is whatever the keymap assigns to it (shifted symbols live on
       level 1). */
    memset(b->text_keycode, 0, sizeof(b->text_keycode));
    memset(b->text_shift, 0, sizeof(b->text_shift));
    xkb_keycode_t min_kc = xkb_keymap_min_keycode(keymap);
    xkb_keycode_t max_kc = xkb_keymap_max_keycode(keymap);
    for (xkb_keycode_t kc = min_kc; kc <= max_kc; kc++) {
        for (xkb_level_index_t level = 0; level < 2; level++) {
            const xkb_keysym_t *syms = NULL;
            int nsyms = xkb_keymap_key_get_syms_by_level(keymap, kc, 0, level, &syms);
            for (int i = 0; i < nsyms; i++) {
                uint32_t cp = xkb_keysym_to_utf32(syms[i]);
                if (cp > 0 && cp < 128 && b->text_keycode[cp] == 0 && kc >= 8) {
                    b->text_keycode[cp] = (uint32_t)kc - 8; /* Mir adds +8 back for XKB */
                    b->text_shift[cp] = (level == 1);
                }
            }
        }
    }
    unsigned text_entries = 0;
    for (unsigned i = 0; i < sizeof(b->text_keycode) / sizeof(b->text_keycode[0]); i++)
        if (b->text_keycode[i]) text_entries++;

    char *str = xkb_keymap_get_as_string(keymap, XKB_KEYMAP_FORMAT_TEXT_V1);
    if (!str) {
        log_msg("could not serialize xkb keymap; keyboard injection unavailable");
        xkb_keymap_unref(keymap);
        xkb_context_unref(ctx);
        return;
    }
    size_t base_len = strlen(str);
    free(b->base_keymap);
    b->base_keymap = str;
    b->base_keymap_len = base_len;
    b->unicode_slot_count = 0;
    b->unicode_next_slot = 0;
    b->unicode_logged = 0;
    memset(b->unicode_xkb_keycode, 0, sizeof(b->unicode_xkb_keycode));
    memset(b->unicode_codepoint, 0, sizeof(b->unicode_codepoint));
    b->unicode_prefix[0] = 'T';
    b->unicode_prefix[1] = 'U';
    b->unicode_prefix[2] = '\0';

    /* Reserve unused keycodes in the base keycode range. The default evdev keymap
       defines 9..256, so a few dozen of its spare high keycodes can host symbols without
       changing any physical key. */
    const char *kc_sec = strstr(str, "xkb_keycodes");
    const char *kc_open = kc_sec ? strchr(kc_sec, '{') : NULL;
    const char *kc_close = kc_open ? find_matching_brace(kc_open) : NULL;
    if (kc_close) {
        static const char *prefixes[] = {"TU", "QU", "XU", "YU", "ZU"};
        for (unsigned p = 0; p < sizeof(prefixes) / sizeof(prefixes[0]); p++) {
            char probe[8];
            snprintf(probe, sizeof(probe), "<%s00>", prefixes[p]);
            if (!strstr(str, probe)) {
                b->unicode_prefix[0] = prefixes[p][0];
                b->unicode_prefix[1] = prefixes[p][1];
                break;
            }
        }
        bool used[2048] = {0};
        for (const char *p = kc_open + 1; p < kc_close; p++) {
            if (*p != '=') continue;
            p++;
            while (p < kc_close && (*p == ' ' || *p == '\t')) p++;
            if (p < kc_close && *p >= '0' && *p <= '9') {
                char *endp = NULL;
                unsigned long v = strtoul(p, &endp, 10);
                if (endp != p) {
                    if (v < sizeof(used) / sizeof(used[0])) used[v] = true;
                    p = endp - 1;
                }
            }
        }
        xkb_keycode_t limit = sizeof(used) / sizeof(used[0]);
        if (max_kc >= limit) max_kc = limit - 1;
        for (xkb_keycode_t kc = min_kc;
             kc <= max_kc && b->unicode_slot_count < UNICODE_SLOT_COUNT; kc++) {
            if (kc < 8 || used[kc]) continue;
            b->unicode_xkb_keycode[b->unicode_slot_count++] = (uint32_t)kc;
        }
    }

    bool uploaded = false;
    if (b->unicode_slot_count > 0) {
        uploaded = upload_unicode_keymap(b);
        if (!uploaded) {
            log_msg("WARNING: Unicode keymap extension failed; falling back to ASCII text");
            b->unicode_slot_count = 0;
        }
    }
    if (!uploaded) uploaded = upload_keymap_text(b, b->base_keymap, base_len + 1);
    if (!uploaded)
        log_msg("could not upload xkb keymap to the virtual keyboard");
    else
        log_msg("text keymap entries: %u printable ASCII code points, %u Unicode slots",
                text_entries, b->unicode_slot_count);

    xkb_keymap_unref(keymap);
    xkb_context_unref(ctx);
}

/* ------------------------------------------------------------------ main */

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000u + (uint64_t)ts.tv_nsec / 1000000u;
}

static void usage(const char *argv0) {
    fprintf(stderr,
        "Usage: %s --fb <path> [--input-socket <name>] [--width N] [--height N]\n", argv0);
}

/* Attach to the compositor named by WAYLAND_DISPLAY and bind everything the
   bridge needs from it. Called once at startup and again by the watchdog below
   when a capture request is never answered. */
static int connect_display(struct bridge *b) {
    b->display = wl_display_connect(NULL);
    if (!b->display) {
        log_msg("cannot connect to the compositor (is WAYLAND_DISPLAY set?)");
        return -1;
    }

    b->registry = wl_display_get_registry(b->display);
    wl_registry_add_listener(b->registry, &registry_listener, b);
    wl_display_roundtrip(b->display);
    wl_display_roundtrip(b->display);

    if (!b->screencopy) {
        log_msg("ERROR: compositor does not expose wlr-screencopy; cannot capture the desktop");
        return -1;
    }
    if (!b->output) {
        log_msg("ERROR: no wl_output found");
        return -1;
    }

    install_keymap(b);
    b->pointer_homed = false;
    if (b->vp_manager && b->seat) {
        /* This is the geometry Mir sees when creating the virtual pointer, which
           Mir caches for all later absolute motions (see vp_x_extent). */
        b->vp_x_extent = b->width;
        b->vp_y_extent = b->height;
        b->pointer = zwlr_virtual_pointer_manager_v1_create_virtual_pointer(b->vp_manager, b->seat);
    }
    if (!b->pointer)
        log_msg("WARNING: no virtual pointer (pointer manager %s, seat %s): the desktop will "
                "not receive any touch input",
                b->vp_manager ? "present" : "missing", b->seat ? "present" : "missing");
    else
        log_msg("virtual pointer created on the seat");
    if (!b->keyboard) log_msg("WARNING: no virtual keyboard: key injection unavailable");
    return 0;
}

/* Drop every proxy that belonged to the connection that was just disconnected. */
static void forget_display(struct bridge *b) {
    /* The capture mapping belonged to the old connection's buffers: release it so
       repeated reconnects cannot leak a full frame each. */
    if (b->shm_data) {
        munmap(b->shm_data, b->shm_size);
        b->shm_data = NULL;
        b->shm_size = 0;
    }

    b->display = NULL;
    b->registry = NULL;
    b->shm = NULL;
    b->output = NULL;
    b->seat = NULL;
    b->screencopy = NULL;
    b->vk_manager = NULL;
    b->vp_manager = NULL;
    b->keyboard = NULL;
    b->pointer = NULL;
    b->pointer_homed = false;
    b->frame = NULL;
    b->buffer = NULL;
    b->have_buffer = false;
    b->copy_sent = false;
    b->capture_pending = false;
    b->capture_started_ms = 0;
}

int main(int argc, char **argv) {
    struct bridge b;
    memset(&b, 0, sizeof(b));
    b.fb_fd = -1;
    b.input_fd = -1;
    const char *dbg = getenv("TERMUB_INPUT_DEBUG");
    b.input_debug = (dbg && dbg[0] == '1');

    const char *fb_path = NULL;
    const char *input_socket = "termub-desktop-input";
    uint32_t width = 1280, height = 800;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--fb") == 0 && i + 1 < argc) fb_path = argv[++i];
        else if (strcmp(argv[i], "--input-socket") == 0 && i + 1 < argc) input_socket = argv[++i];
        else if (strcmp(argv[i], "--width") == 0 && i + 1 < argc) width = (uint32_t)atoi(argv[++i]);
        else if (strcmp(argv[i], "--height") == 0 && i + 1 < argc) height = (uint32_t)atoi(argv[++i]);
        else { usage(argv[0]); return 2; }
    }
    if (!fb_path) { usage(argv[0]); return 2; }
    strncpy(b.input_socket, input_socket, sizeof(b.input_socket) - 1);

    if (setup_framebuffer(&b, fb_path, width, height) != 0) return 1;

    /* The wait for an answered capture request is bounded; see CAPTURE_TIMEOUT_MS_DEFAULT. */
    b.capture_timeout_ms = CAPTURE_TIMEOUT_MS_DEFAULT;
    const char *timeout_env = getenv("TERMUB_DESKTOP_CAPTURE_TIMEOUT_MS");
    if (timeout_env && *timeout_env) {
        long value = strtol(timeout_env, NULL, 10);
        if (value > 0 && value < 3600000) b.capture_timeout_ms = (unsigned)value;
    }

    if (connect_display(&b) != 0) {
        fb_set_flag(FB_FLAG_ERROR, true);
        return 1;
    }

    if (connect_input_socket(&b, input_socket) != 0) {
        log_msg("WARNING: input socket '%s' not available yet; input disabled until it connects",
                input_socket);
    }

    log_msg("bridge running: %ux%u -> %s", width, height, fb_path);

    /* Frame pacing.

       A capture makes the software compositor render and read back the whole output, so this
       interval is also a CPU budget. While the screen is changing it is 16 ms (60 fps, the
       rate a moving pointer needs to look attached to the finger); once the desktop has been
       static for a moment the capture cost is pure waste and it backs off. Input bypasses the
       interval entirely (struct bridge::force_capture), which is what keeps a pointer move
       from waiting for the next tick. */
    const uint64_t ACTIVE_CAPTURE_MS = 16;
    const uint64_t SETTLING_CAPTURE_MS = 50;
    const uint64_t SLOW_CAPTURE_MS = 500;
    const uint64_t IDLE_CAPTURE_MS = 5000;
    uint64_t last_capture = 0;

    while (true) {
        uint64_t now = now_ms();

        /* Watchdog: the compositor only answers a capture request once it has
           composed a frame. A request that is never answered leaves this loop
           idle forever, which the app cannot tell apart from a crashed desktop:
           it just stays black. Abandon the connection and start over instead. */
        if (b.capture_pending && b.capture_started_ms &&
            now - b.capture_started_ms > b.capture_timeout_ms) {
            b.stalls++;
            if (b.stalls == 1 || (b.stalls % 10) == 0)
                log_msg("WARNING: the compositor did not answer a capture request within %u ms "
                        "(%u in a row); re-establishing the connection",
                        b.capture_timeout_ms, b.stalls);
            if (b.stalls == CAPTURE_STALL_LIMIT) {
                fb_set_flag(FB_FLAG_STALLED, true);
                log_msg("WARNING: still no frame after %u unanswered capture requests; the "
                        "compositor is not producing one", b.stalls);
            }
            wl_display_disconnect(b.display);
            forget_display(&b);
            if (connect_display(&b) != 0) {
                log_msg("ERROR: could not re-attach to the compositor");
                fb_set_flag(FB_FLAG_ERROR, true);
                break;
            }
            log_msg("re-attached to the compositor");
            last_capture = 0;
            continue;
        }

        while (wl_display_prepare_read(b.display) != 0) {
            wl_display_dispatch_pending(b.display);
        }

        struct pollfd pfds[2];
        int nfds = 1;
        pfds[0].fd = wl_display_get_fd(b.display);
        pfds[0].events = POLLIN;
        if (b.input_fd >= 0) {
            pfds[1].fd = b.input_fd;
            pfds[1].events = POLLIN;
            nfds = 2;
        }

        if (wl_display_flush(b.display) < 0 && errno != EAGAIN) {
            log_msg("ERROR: display connection lost");
            fb_set_flag(FB_FLAG_ERROR, true);
            break;
        }

        /* Wake when the next capture is due (or for the watchdog while a capture is in
           flight). The poll timeout used to be a fixed 10 ms: while idle that is 100
           trapped wakeups a second under proot for nothing, whereas input still wakes
           poll() immediately through its socket. */
        uint64_t quiet_ms = b.last_change_ms ? now - b.last_change_ms : UINT64_MAX;
        uint64_t capture_interval = quiet_ms < 300 ? ACTIVE_CAPTURE_MS
            : (quiet_ms < 1500 ? SETTLING_CAPTURE_MS
            : (quiet_ms < 6000 ? SLOW_CAPTURE_MS : IDLE_CAPTURE_MS));
        if (now < b.input_settle_until_ms && capture_interval > SETTLING_CAPTURE_MS)
            capture_interval = SETTLING_CAPTURE_MS;
        uint64_t poll_wait = 1000;
        if (b.capture_pending) {
            uint64_t elapsed = b.capture_started_ms ? now - b.capture_started_ms : 0;
            poll_wait = elapsed < b.capture_timeout_ms ? b.capture_timeout_ms - elapsed : 0;
        } else if (!b.force_capture) {
            uint64_t since = now - last_capture;
            poll_wait = since < capture_interval ? capture_interval - since : 0;
        }
        /* While the input socket is connected, input wakes poll() immediately, so the
           loop can sleep all the way to the next scheduled capture (up to 5 s idle).
           Without the input socket, keep the 1 s cap so reconnect is retried promptly. */
        if (b.input_fd < 0 && poll_wait > 1000) poll_wait = 1000;
        int poll_ms = (int)poll_wait;

        int ret = poll(pfds, nfds, poll_ms);
        if (ret > 0 && (pfds[0].revents & POLLIN)) {
            wl_display_read_events(b.display);
            wl_display_dispatch_pending(b.display);
        } else if (ret > 0) {
            wl_display_cancel_read(b.display);
        } else {
            wl_display_cancel_read(b.display);
        }

        if (b.input_fd < 0) {
            if (connect_input_socket(&b, input_socket) == 0)
                log_msg("input socket connected");
        } else if (ret > 0 && nfds == 2 && (pfds[1].revents & POLLIN)) {
            uint8_t buf[INPUT_RECORD_SIZE * 32];
            /* Drain whatever is available, then process whole records. The socket is
               non-blocking, so running out of data ends the drain instead of blocking. */
            for (int i = 0; i < 64; i++) {
                ssize_t n = read(b.input_fd, buf, sizeof(buf));
                if (n < 0) {
                    if (errno == EAGAIN || errno == EWOULDBLOCK) break; /* drained */
                    if (errno == EINTR) continue;
                    log_msg("input read failed (%s); dropping the client", strerror(errno));
                    close(b.input_fd);
                    b.input_fd = -1;
                    break;
                }
                if (n == 0) {
                    log_msg("input socket closed by the app");
                    close(b.input_fd);
                    b.input_fd = -1;
                    break;
                }
                for (ssize_t off = 0; off + (ssize_t)INPUT_RECORD_SIZE <= n; off += INPUT_RECORD_SIZE) {
                    /* Only the newest of a run of pointer moves matters: the compositor draws
                       one cursor position per dispatch, so replaying every sample costs a
                       trapped syscall each (under proot) and makes the pointer trail the
                       finger instead of following it. Anything that is not a move (a press,
                       a release, a key) ends the run and is always delivered. */
                    if (buf[off] == INPUT_TYPE_TOUCH && buf[off + 1] == TOUCH_MOVE &&
                        off + 2 * (ssize_t)INPUT_RECORD_SIZE <= n &&
                        buf[off + INPUT_RECORD_SIZE] == INPUT_TYPE_TOUCH &&
                        buf[off + INPUT_RECORD_SIZE + 1] == TOUCH_MOVE)
                        continue;
                    handle_input_record(&b, buf + off);
                }
            }
            /* One flush for the whole batch: see inject_key. */
            wl_display_flush(b.display);
        }

        /* Capture pacing: fast while frames are changing, slower once the desktop has
           settled, and immediately after input (see force_capture). A software-rendered
           compositor renders and reads back the whole output on every capture, so an
           idle desktop must not keep asking for frames: after a short settling window
           the interval backs off and then idles at once per 5 s, while input wakes the
           loop immediately. */
        now = now_ms();
        quiet_ms = b.last_change_ms ? now - b.last_change_ms : UINT64_MAX;
        capture_interval = quiet_ms < 300 ? ACTIVE_CAPTURE_MS
            : (quiet_ms < 1500 ? SETTLING_CAPTURE_MS
            : (quiet_ms < 6000 ? SLOW_CAPTURE_MS : IDLE_CAPTURE_MS));
        if (now < b.input_settle_until_ms && capture_interval > SETTLING_CAPTURE_MS)
            capture_interval = SETTLING_CAPTURE_MS;
        if (!b.capture_pending && (b.force_capture || now - last_capture >= capture_interval)) {
            b.force_capture = false;
            if (b.serial < UINT32_MAX) b.serial++;
            request_capture(&b);
            last_capture = now;
        }

        if (b.frame_ready) {
            b.frame_ready = false;
        }
    }

    if (b.shm_data) munmap(b.shm_data, b.shm_size);
    munmap(b.fb_map, b.fb_size);
    if (b.fb_fd >= 0) close(b.fb_fd);
    wl_display_disconnect(b.display);
    return 0;
}
