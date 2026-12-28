/*
 * termub-udev-input-shim - expose one virtual pointer to Lomiri's InputInfo
 *
 * Lomiri's shell decides between its phone ("Staged") and desktop ("Windowed")
 * layouts from the number of pointer devices its Lomiri.InputInfo QML plugin
 * reports. That plugin enumerates the udev "input" subsystem, which is empty
 * inside TermUB's proot guest: Android SELinux hides /sys/class/input from the
 * app UID and systemd's sd-device refuses proot's synthetic sysfs binds
 * ("outside of sysfs"). Without a pointer device Lomiri's OrientedShell.qml
 * forces usage-mode back to Staged and hides the left-side launcher.
 *
 * TermUB's input really is a pointer: termub-mir-bridge injects mouse events
 * through the Wayland virtual-pointer protocol. This LD_PRELOAD shim makes
 * libudev report that virtual pointer as one input device, and stands in for
 * libevdev for the nonexistent /dev/input/event99 node the plugin opens for
 * it. Only Lomiri's own lomiri process gets the shim.
 *
 * Interposed symbols:
 *   libudev  - enumerate (input subsystem only), device properties, monitor
 *   libevdev - new_from_fd / free / has_event_code for the synthetic fd
 *   open     - the synthetic /dev/input/event99 node
 *
 * For every real device or enumerate request the shim forwards to the real
 * libudev, so libmirplatform's DRM discovery is untouched.
 *
 * Built with: gcc -O2 -shared -fPIC -o termub-udev-input-shim.so \
 *               termub-udev-input-shim.c -ldl
 * Copyright (c) TermUB Contributors
 * SPDX-License-Identifier: MIT
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/syscall.h>
#include <unistd.h>

#define MAGIC_ENUM    0x454e554d54455255ULL
#define MAGIC_MONITOR 0x4d4f4e5445525554ULL
#define MAGIC_DEVICE  0x4445564943455455ULL
#define MAGIC_EVDEV   0x4556444556544552ULL

#define FAKE_SYSPATH_DEFAULT "/run/termub/udev/input99"
#define FAKE_SYSNAME         "input99"
#define FAKE_EVENT_NAME      "event99"
#define FAKE_EVENT_PATH      "/dev/input/event99"

static const char *fake_syspath(void) {
    const char *p = getenv("TERMUB_VIRTUAL_INPUT_SYSPATH");
    return (p && *p) ? p : FAKE_SYSPATH_DEFAULT;
}

static void *next_sym(const char *name) {
    return dlsym(RTLD_NEXT, name);
}

/* ---- fake list entries -------------------------------------------------- */
struct fake_list_entry {
    uint64_t magic;
    const char *name;
    const char *value;
    struct fake_list_entry *next;
};
#define MAGIC_ENTRY 0x454e545259544552ULL

/* ---- udev enumerate metadata ------------------------------------------- */
/* Keep the real enumerate pointer as the handle: unwrapped libudev calls
 * (e.g. add_match_sysname in libmirplatform) must receive a real pointer. */
#define MAX_ENUMS 64
struct enum_meta {
    void *real;
    int in_use;
    int match_input;
    int match_other;
    int scan_fake;
    struct fake_list_entry entry;
};
static struct enum_meta g_enums[MAX_ENUMS];
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static struct enum_meta *enum_find_locked(void *real) {
    for (int i = 0; i < MAX_ENUMS; i++) {
        if (g_enums[i].in_use && g_enums[i].real == real) return &g_enums[i];
    }
    return NULL;
}
static struct enum_meta *enum_alloc_locked(void *real) {
    struct enum_meta *m = enum_find_locked(real);
    if (m) return m;
    for (int i = 0; i < MAX_ENUMS; i++) {
        if (!g_enums[i].in_use) {
            m = &g_enums[i];
            memset(m, 0, sizeof(*m));
            m->in_use = 1;
            m->real = real;
            m->entry.magic = MAGIC_ENTRY;
            m->entry.name = fake_syspath();
            return m;
        }
    }
    return NULL;
}

void *udev_enumerate_new(void *udev) {
    void *(*real_fn)(void *) = next_sym("udev_enumerate_new");
    void *real = real_fn ? real_fn(udev) : NULL;
    if (!real) return NULL;
    pthread_mutex_lock(&g_lock);
    enum_alloc_locked(real);
    pthread_mutex_unlock(&g_lock);
    return real;
}
int udev_enumerate_add_match_subsystem(void *e, const char *subsys) {
    int (*real_fn)(void *, const char *) = next_sym("udev_enumerate_add_match_subsystem");
    pthread_mutex_lock(&g_lock);
    struct enum_meta *m = enum_alloc_locked(e);
    if (m) {
        if (subsys && strcmp(subsys, "input") == 0) m->match_input = 1;
        else m->match_other = 1;
    }
    pthread_mutex_unlock(&g_lock);
    return real_fn ? real_fn(e, subsys) : 0;
}
int udev_enumerate_add_match_sysname(void *e, const char *sysname) {
    int (*real_fn)(void *, const char *) = next_sym("udev_enumerate_add_match_sysname");
    pthread_mutex_lock(&g_lock);
    struct enum_meta *m = enum_alloc_locked(e);
    if (m) m->match_other = 1;
    pthread_mutex_unlock(&g_lock);
    return real_fn ? real_fn(e, sysname) : 0;
}
int udev_enumerate_add_match_parent(void *e, void *parent) {
    int (*real_fn)(void *, void *) = next_sym("udev_enumerate_add_match_parent");
    pthread_mutex_lock(&g_lock);
    struct enum_meta *m = enum_alloc_locked(e);
    if (m) m->match_other = 1;
    pthread_mutex_unlock(&g_lock);
    return real_fn ? real_fn(e, parent) : 0;
}
int udev_enumerate_add_match_property(void *e, const char *property, const char *value) {
    int (*real_fn)(void *, const char *, const char *) = next_sym("udev_enumerate_add_match_property");
    pthread_mutex_lock(&g_lock);
    struct enum_meta *m = enum_alloc_locked(e);
    if (m) m->match_other = 1;
    pthread_mutex_unlock(&g_lock);
    return real_fn ? real_fn(e, property, value) : 0;
}
int udev_enumerate_scan_devices(void *e) {
    int (*real_fn)(void *) = next_sym("udev_enumerate_scan_devices");
    pthread_mutex_lock(&g_lock);
    struct enum_meta *m = enum_alloc_locked(e);
    if (m && m->match_input && !m->match_other) {
        m->scan_fake = 1;
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    if (m) m->scan_fake = 0;
    pthread_mutex_unlock(&g_lock);
    int rc = real_fn ? real_fn(e) : -EINVAL;
    if (rc == 0) return 0;
    /* The scan failed (EACCES under proot); if this enumerate was for the
     * input subsystem, still answer with our virtual pointer. */
    pthread_mutex_lock(&g_lock);
    m = enum_find_locked(e);
    if (m && m->match_input && !m->match_other) {
        m->scan_fake = 1;
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    pthread_mutex_unlock(&g_lock);
    return rc;
}
void *udev_enumerate_get_list_entry(void *e) {
    void *(*real_fn)(void *) = next_sym("udev_enumerate_get_list_entry");
    pthread_mutex_lock(&g_lock);
    struct enum_meta *m = enum_alloc_locked(e);
    int fake = m && m->scan_fake;
    struct fake_list_entry *ent = fake ? &m->entry : NULL;
    pthread_mutex_unlock(&g_lock);
    if (fake) {
        ent->name = fake_syspath();
        ent->value = NULL;
        ent->next = NULL;
        return ent;
    }
    return real_fn ? real_fn(e) : NULL;
}
void *udev_enumerate_unref(void *e) {
    void *(*real_fn)(void *) = next_sym("udev_enumerate_unref");
    pthread_mutex_lock(&g_lock);
    struct enum_meta *m = enum_find_locked(e);
    if (m) { m->in_use = 0; m->real = NULL; }
    pthread_mutex_unlock(&g_lock);
    return real_fn ? real_fn(e) : NULL;
}

/* ---- list entries (shared by enumerate + device properties) ------------- */
const char *udev_list_entry_get_name(void *le) {
    struct fake_list_entry *f = le;
    if (f && f->magic == MAGIC_ENTRY) return f->name;
    const char *(*real_fn)(void *) = next_sym("udev_list_entry_get_name");
    return real_fn ? real_fn(le) : NULL;
}
const char *udev_list_entry_get_value(void *le) {
    struct fake_list_entry *f = le;
    if (f && f->magic == MAGIC_ENTRY) return f->value;
    const char *(*real_fn)(void *) = next_sym("udev_list_entry_get_value");
    return real_fn ? real_fn(le) : NULL;
}
void *udev_list_entry_get_next(void *le) {
    struct fake_list_entry *f = le;
    if (f && f->magic == MAGIC_ENTRY) return f->next;
    void *(*real_fn)(void *) = next_sym("udev_list_entry_get_next");
    return real_fn ? real_fn(le) : NULL;
}

/* ---- fake udev device --------------------------------------------------- */
struct fake_device {
    uint64_t magic;
    void *udev;
    struct fake_list_entry props[10];
};
static struct fake_device g_fake_device;

static int is_fake_syspath(const char *path) {
    if (!path) return 0;
    const char *base = fake_syspath();
    size_t n = strlen(base);
    if (strcmp(path, base) == 0) return 1;
    /* Allow sysfs canonical spellings ending in /input99 or /event99 under
     * the fixture root, plus the class symlink spelling. */
    if (strncmp(path, "/sys/class/input/input99", 24) == 0) return 1;
    if (strncmp(path, base, n) == 0 && (path[n] == '/' || path[n] == '\0')) return 1;
    return 0;
}

static const char *fake_prop(const char *key) {
    if (!key) return NULL;
    if (strcmp(key, "ID_INPUT") == 0) return "1";
    if (strcmp(key, "ID_INPUT_MOUSE") == 0) return "1";
    if (strcmp(key, "NAME") == 0) return "TermUB Virtual Pointer";
    if (strcmp(key, "ID_MODEL") == 0) return "termub_virtual_pointer";
    if (strcmp(key, "ID_MODEL_FROM_DATABASE") == 0) return "TermUB Virtual Pointer";
    if (strcmp(key, "DEVPATH") == 0) return "/devices/virtual/input/input99";
    if (strcmp(key, "SUBSYSTEM") == 0) return "input";
    if (strcmp(key, "DEVNAME") == 0) return "input/event99";
    if (strcmp(key, "MAJOR") == 0) return "13";
    if (strcmp(key, "MINOR") == 0) return "99";
    return NULL;
}
static const char *fake_prop_name(int i) {
    static const char *names[10] = {
        "NAME", "ID_INPUT", "ID_INPUT_MOUSE", "ID_MODEL",
        "ID_MODEL_FROM_DATABASE", "DEVPATH", "SUBSYSTEM", "DEVNAME",
        "MAJOR", "MINOR"
    };
    return (i >= 0 && i < 10) ? names[i] : NULL;
}
static struct fake_device *init_fake_device(void *udev) {
    struct fake_device *d = &g_fake_device;
    if (d->magic != MAGIC_DEVICE) {
        memset(d, 0, sizeof(*d));
        d->magic = MAGIC_DEVICE;
        for (int i = 0; i < 10; i++) {
            d->props[i].magic = MAGIC_ENTRY;
            d->props[i].name = fake_prop_name(i);
            d->props[i].value = fake_prop_name(i) ? fake_prop(fake_prop_name(i)) : NULL;
            d->props[i].next = (i + 1 < 10) ? &d->props[i + 1] : NULL;
        }
    }
    d->udev = udev;
    return d;
}
static int is_fake_device(void *dev) {
    struct fake_device *d = dev;
    return d && d->magic == MAGIC_DEVICE;
}

void *udev_device_new_from_syspath(void *udev, const char *syspath) {
    if (is_fake_syspath(syspath)) return init_fake_device(udev);
    void *(*real_fn)(void *, const char *) = next_sym("udev_device_new_from_syspath");
    return real_fn ? real_fn(udev, syspath) : NULL;
}
void *udev_device_new_from_devnum(void *udev, char type, unsigned int devnum) {
    void *(*real_fn)(void *, char, unsigned int) = next_sym("udev_device_new_from_devnum");
    return real_fn ? real_fn(udev, type, devnum) : NULL;
}
void *udev_device_ref(void *dev) {
    if (is_fake_device(dev)) return dev;
    void *(*real_fn)(void *) = next_sym("udev_device_ref");
    return real_fn ? real_fn(dev) : dev;
}
void *udev_device_unref(void *dev) {
    if (is_fake_device(dev)) return NULL;
    void *(*real_fn)(void *) = next_sym("udev_device_unref");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_subsystem(void *dev) {
    if (is_fake_device(dev)) return "input";
    const char *(*real_fn)(void *) = next_sym("udev_device_get_subsystem");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_sysname(void *dev) {
    if (is_fake_device(dev)) return FAKE_SYSNAME;
    const char *(*real_fn)(void *) = next_sym("udev_device_get_sysname");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_syspath(void *dev) {
    if (is_fake_device(dev)) return fake_syspath();
    const char *(*real_fn)(void *) = next_sym("udev_device_get_syspath");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_devpath(void *dev) {
    if (is_fake_device(dev)) return "/devices/virtual/input/input99";
    const char *(*real_fn)(void *) = next_sym("udev_device_get_devpath");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_devnode(void *dev) {
    if (is_fake_device(dev)) return FAKE_EVENT_PATH;
    const char *(*real_fn)(void *) = next_sym("udev_device_get_devnode");
    return real_fn ? real_fn(dev) : NULL;
}
unsigned long long udev_device_get_devnum(void *dev) {
    if (is_fake_device(dev)) return (13ULL << 8) | 99ULL; /* makedev(13,99) in old encoding */
    unsigned long long (*real_fn)(void *) = next_sym("udev_device_get_devnum");
    return real_fn ? real_fn(dev) : 0;
}
const char *udev_device_get_devtype(void *dev) {
    if (is_fake_device(dev)) return NULL;
    const char *(*real_fn)(void *) = next_sym("udev_device_get_devtype");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_driver(void *dev) {
    if (is_fake_device(dev)) return NULL;
    const char *(*real_fn)(void *) = next_sym("udev_device_get_driver");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_action(void *dev) {
    if (is_fake_device(dev)) return NULL;
    const char *(*real_fn)(void *) = next_sym("udev_device_get_action");
    return real_fn ? real_fn(dev) : NULL;
}
int udev_device_get_is_initialized(void *dev) {
    if (is_fake_device(dev)) return 1;
    int (*real_fn)(void *) = next_sym("udev_device_get_is_initialized");
    return real_fn ? real_fn(dev) : 0;
}
void *udev_device_get_parent(void *dev) {
    if (is_fake_device(dev)) return NULL;
    void *(*real_fn)(void *) = next_sym("udev_device_get_parent");
    return real_fn ? real_fn(dev) : NULL;
}
void *udev_device_get_udev(void *dev) {
    if (is_fake_device(dev)) return ((struct fake_device *)dev)->udev;
    void *(*real_fn)(void *) = next_sym("udev_device_get_udev");
    return real_fn ? real_fn(dev) : NULL;
}
const char *udev_device_get_property_value(void *dev, const char *key) {
    if (is_fake_device(dev)) return fake_prop(key);
    const char *(*real_fn)(void *, const char *) = next_sym("udev_device_get_property_value");
    return real_fn ? real_fn(dev, key) : NULL;
}
void *udev_device_get_properties_list_entry(void *dev) {
    if (is_fake_device(dev)) {
        struct fake_device *d = dev;
        /* Refresh the name pointer in case the environment changed. */
        for (int i = 0; i < 10; i++) {
            d->props[i].next = (i + 1 < 10) ? &d->props[i + 1] : NULL;
        }
        return &d->props[0];
    }
    void *(*real_fn)(void *) = next_sym("udev_device_get_properties_list_entry");
    return real_fn ? real_fn(dev) : NULL;
}

/* ---- fake udev monitor -------------------------------------------------- */
/* libudev cannot open a netlink monitor inside the Android proot (EPERM), and
 * libInputInfo passes the result straight to QSocketNotifier. Give it an idle
 * eventfd so the notifier has a valid descriptor and never fires. */
struct fake_monitor {
    uint64_t magic;
    uint64_t *udev;
    int fd;
};
#define MAX_MONITORS 16
static struct fake_monitor g_monitors[MAX_MONITORS];

void *udev_monitor_new_from_netlink(void *udev, const char *name) {
    void *(*real_fn)(void *, const char *) = next_sym("udev_monitor_new_from_netlink");
    void *real = real_fn ? real_fn(udev, name) : NULL;
    if (real) return real;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_MONITORS; i++) {
        if (g_monitors[i].magic != 0 && g_monitors[i].magic != MAGIC_ENTRY) continue;
        struct fake_monitor *m = &g_monitors[i];
        memset(m, 0, sizeof(*m));
        m->fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
        if (m->fd < 0) { pthread_mutex_unlock(&g_lock); return NULL; }
        m->magic = MAGIC_MONITOR;
        m->udev = (uint64_t *)udev;
        pthread_mutex_unlock(&g_lock);
        return m;
    }
    pthread_mutex_unlock(&g_lock);
    return NULL;
}
static int is_fake_monitor(void *mon) {
    struct fake_monitor *m = mon;
    return m && m->magic == MAGIC_MONITOR;
}
int udev_monitor_filter_add_match_subsystem_devtype(void *mon, const char *subsys, const char *devtype) {
    if (is_fake_monitor(mon)) return 0;
    int (*real_fn)(void *, const char *, const char *) = next_sym("udev_monitor_filter_add_match_subsystem_devtype");
    return real_fn ? real_fn(mon, subsys, devtype) : 0;
}
int udev_monitor_filter_update(void *mon) {
    if (is_fake_monitor(mon)) return 0;
    int (*real_fn)(void *) = next_sym("udev_monitor_filter_update");
    return real_fn ? real_fn(mon) : 0;
}
int udev_monitor_enable_receiving(void *mon) {
    if (is_fake_monitor(mon)) return 0;
    int (*real_fn)(void *) = next_sym("udev_monitor_enable_receiving");
    return real_fn ? real_fn(mon) : -EINVAL;
}
int udev_monitor_get_fd(void *mon) {
    if (is_fake_monitor(mon)) return ((struct fake_monitor *)mon)->fd;
    int (*real_fn)(void *) = next_sym("udev_monitor_get_fd");
    return real_fn ? real_fn(mon) : -1;
}
void *udev_monitor_get_udev(void *mon) {
    if (is_fake_monitor(mon)) return ((struct fake_monitor *)mon)->udev;
    void *(*real_fn)(void *) = next_sym("udev_monitor_get_udev");
    return real_fn ? real_fn(mon) : NULL;
}
void *udev_monitor_receive_device(void *mon) {
    if (is_fake_monitor(mon)) return NULL;
    void *(*real_fn)(void *) = next_sym("udev_monitor_receive_device");
    return real_fn ? real_fn(mon) : NULL;
}
void *udev_monitor_unref(void *mon) {
    if (is_fake_monitor(mon)) {
        struct fake_monitor *m = mon;
        pthread_mutex_lock(&g_lock);
        int fd = m->fd;
        m->magic = 0;
        m->fd = -1;
        pthread_mutex_unlock(&g_lock);
        if (fd >= 0) syscall(SYS_close, fd);
        return NULL;
    }
    void *(*real_fn)(void *) = next_sym("udev_monitor_unref");
    return real_fn ? real_fn(mon) : NULL;
}

/* ---- fake libevdev + synthetic device node ----------------------------- */
#define MAX_FAKE_FDS 16
static int g_fake_fds[MAX_FAKE_FDS];

static int fake_fd_add(int fd) {
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_FAKE_FDS; i++) {
        if (g_fake_fds[i] <= 0) { g_fake_fds[i] = fd; pthread_mutex_unlock(&g_lock); return 0; }
    }
    pthread_mutex_unlock(&g_lock);
    return -1;
}
static int fake_fd_take(int fd) {
    int found = 0;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_FAKE_FDS; i++) {
        if (g_fake_fds[i] == fd && fd > 0) { g_fake_fds[i] = 0; found = 1; break; }
    }
    pthread_mutex_unlock(&g_lock);
    return found;
}
static int fake_fd_remove(int fd) {
    int found = 0;
    pthread_mutex_lock(&g_lock);
    for (int i = 0; i < MAX_FAKE_FDS; i++) {
        if (g_fake_fds[i] == fd && fd > 0) { g_fake_fds[i] = 0; found = 1; break; }
    }
    pthread_mutex_unlock(&g_lock);
    return found;
}

int open(const char *pathname, int flags, ...) {
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, mode_t);
        va_end(ap);
    }
    if (pathname && strcmp(pathname, FAKE_EVENT_PATH) == 0) {
        int fd = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
        if (fd >= 0 && fake_fd_add(fd) == 0) return fd;
        if (fd >= 0) close(fd);
    }
    return (int)syscall(SYS_openat, AT_FDCWD, pathname, flags, mode);
}
int close(int fd) {
    fake_fd_remove(fd);
    return (int)syscall(SYS_close, fd);
}

struct fake_evdev { uint64_t magic; };

int libevdev_new_from_fd(int fd, void **dev) {
    if (fake_fd_take(fd)) {
        struct fake_evdev *fe = calloc(1, sizeof(*fe));
        if (!fe) return -ENOMEM;
        fe->magic = MAGIC_EVDEV;
        if (dev) *dev = fe;
        return 0;
    }
    int (*real_fn)(int, void **) = next_sym("libevdev_new_from_fd");
    return real_fn ? real_fn(fd, dev) : -ENOSYS;
}
void libevdev_free(void *dev) {
    struct fake_evdev *fe = dev;
    if (fe && fe->magic == MAGIC_EVDEV) { fe->magic = 0; free(fe); return; }
    void (*real_fn)(void *) = next_sym("libevdev_free");
    if (real_fn) real_fn(dev);
}
int libevdev_event_type_get_max(unsigned int type) {
    int (*real_fn)(unsigned int) = next_sym("libevdev_event_type_get_max");
    return real_fn ? real_fn(type) : 0;
}
int libevdev_has_event_code(void *dev, unsigned int type, unsigned int code) {
    struct fake_evdev *fe = dev;
    if (fe && fe->magic == MAGIC_EVDEV) {
        /* Advertise the buttons and axes a relative pointer has, so Lomiri's
         * InputInfo classifies the device as a mouse rather than an empty
         * event node. EV_SYN=0, EV_KEY=1, EV_REL=2. */
        switch (type) {
        case 0: /* EV_SYN */
            return code == 0; /* SYN_REPORT */
        case 1: /* EV_KEY */
            return code == 0x110 || code == 0x111 || code == 0x112; /* BTN_LEFT/RIGHT/MIDDLE */
        case 2: /* EV_REL */
            return code == 0 || code == 1 || code == 6 || code == 8; /* REL_X/Y/HWHEEL/WHEEL */
        default:
            return 0;
        }
    }
    int (*real_fn)(void *, unsigned int, unsigned int) = next_sym("libevdev_has_event_code");
    return real_fn ? real_fn(dev, type, code) : 0;
}