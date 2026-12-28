/*
 * termub-cursor-shim.c - LD_PRELOAD shim for Lomiri's Cursor plugin.
 *
 * Lomiri's InputDispatcherFilter (libCursor-qml.so) receives QtMir's posted
 * QMouseEvent/QWheelEvent, discards the absolute screenPos, and recomputes it
 * from the QML MousePointer item's position plus the event's relative delta.
 * Under bursty remote input the item position lags, so the recomputed position
 * desyncs and clicks land in the wrong place.
 *
 * This shim records the true absolute screen position of every QtMir event at
 * QCoreApplication::postEvent() time, and when the Cursor filter builds its
 * replacement event (detected via the return address in libCursor-qml.so), it
 * substitutes the true absolute position back into the copy's screenPos /
 * globalPos argument.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef struct { double x, y; } QPointF;

typedef struct {
    int type;
    double lx, ly;  /* relative/local coordinate */
    double sx, sy;  /* absolute/screen coordinate */
} PendingEvent;

#define QMAX 512
static PendingEvent q[QMAX];
static int qlen = 0;
static pthread_mutex_t qlock = PTHREAD_MUTEX_INITIALIZER;

static int logfd = -1;
static void slog(const char *fmt, ...)
{
    if (logfd < 0) return;
    char buf[384];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    if (n > 0) {
        if (n > (int)sizeof(buf)) n = (int)sizeof(buf);
        ssize_t r = write(logfd, buf, n);
        (void)r;
    }
}

__attribute__((constructor)) static void cshim_init(void)
{
    const char *p = getenv("TERMUB_CURSOR_SHIM_LOG");
    if (p && p[0]) logfd = open(p, O_WRONLY | O_CREAT | O_APPEND, 0644);
}

static void enqueue(int type, double lx, double ly, double sx, double sy)
{
    pthread_mutex_lock(&qlock);
    if (qlen >= QMAX) {
        memmove(&q[0], &q[1], (QMAX - 1) * sizeof(q[0]));
        qlen = QMAX - 1;
    }
    q[qlen].type = type;
    q[qlen].lx = lx; q[qlen].ly = ly;
    q[qlen].sx = sx; q[qlen].sy = sy;
    qlen++;
    pthread_mutex_unlock(&qlock);
}

/* Find and remove the oldest queued event matching type and relative/local pos. */
static int take_pending(int type, double lx, double ly, double *sx, double *sy)
{
    int found = 0;
    pthread_mutex_lock(&qlock);
    for (int i = 0; i < qlen; i++) {
        if (q[i].type == type &&
            fabs(q[i].lx - lx) < 0.01 && fabs(q[i].ly - ly) < 0.01) {
            *sx = q[i].sx;
            *sy = q[i].sy;
            found = 1;
            memmove(&q[i], &q[i + 1], (qlen - i - 1) * sizeof(q[0]));
            qlen--;
            break;
        }
    }
    pthread_mutex_unlock(&qlock);
    return found;
}

static int from_cursor_filter(void *ra)
{
    Dl_info info;
    if (dladdr(ra, &info) && info.dli_fname) {
        return strstr(info.dli_fname, "libCursor-qml.so") != NULL;
    }
    return 0;
}

/* int QCoreApplication::postEvent(QObject*, QEvent*, int) */
static int (*real_postEvent)(void *, void *, int);
int cursor_postEvent(void *receiver, void *event, int priority)
    __asm__("_ZN16QCoreApplication9postEventEP7QObjectP6QEventi");
int cursor_postEvent(void *receiver, void *event, int priority)
{
    if (!real_postEvent)
        real_postEvent = (int (*)(void *, void *, int))dlsym(RTLD_NEXT,
            "_ZN16QCoreApplication9postEventEP7QObjectP6QEventi");
    if (event) {
        unsigned short type = *(unsigned short *)((char *)event + 16);
        if (type == 2 || type == 3 || type == 4 || type == 5) {
            /* QMouseEvent: localPos @+32, screenPos @+64 */
            const double *l = (const double *)((char *)event + 32);
            const double *s = (const double *)((char *)event + 64);
            enqueue(type, l[0], l[1], s[0], s[1]);
        } else if (type == 31) {
            /* QWheelEvent: position @+32, globalPosition @+48 */
            const double *p = (const double *)((char *)event + 32);
            const double *g = (const double *)((char *)event + 48);
            enqueue(type, p[0], p[1], g[0], g[1]);
        }
    }
    return real_postEvent ? real_postEvent(receiver, event, priority) : 0;
}

/* QMouseEvent(QEvent::Type, const QPointF &localPos, const QPointF &screenPos,
 *             Qt::MouseButton, Qt::MouseButtons, Qt::KeyboardModifiers) */
static void (*real_mec6)(void *, int, const QPointF *, const QPointF *, int, int, int);
void cursor_mec6(void *self, int type, const QPointF *local, const QPointF *screen,
                 int button, int buttons, int mods)
    __asm__("_ZN11QMouseEventC1EN6QEvent4TypeERK7QPointFS4_N2Qt11MouseButtonE6QFlagsIS6_ES7_INS5_16KeyboardModifierEE");
void cursor_mec6(void *self, int type, const QPointF *local, const QPointF *screen,
                 int button, int buttons, int mods)
{
    if (!real_mec6)
        real_mec6 = (void (*)(void *, int, const QPointF *, const QPointF *, int, int, int))
            dlsym(RTLD_NEXT,
                "_ZN11QMouseEventC1EN6QEvent4TypeERK7QPointFS4_N2Qt11MouseButtonE6QFlagsIS6_ES7_INS5_16KeyboardModifierEE");
    void *ra = __builtin_return_address(0);
    if (local && from_cursor_filter(ra)) {
        double sx, sy;
        if (take_pending(type, local->x, local->y, &sx, &sy)) {
            QPointF fixed = { sx, sy };
            if (logfd >= 0)
                slog("MOUSE type=%d local=(%.1f,%.1f) oldScreen=(%.1f,%.1f) -> (%.1f,%.1f)\n",
                     type, local->x, local->y,
                     screen ? screen->x : 0, screen ? screen->y : 0, sx, sy);
            real_mec6(self, type, local, &fixed, button, buttons, mods);
            return;
        }
        if (logfd >= 0)
            slog("MOUSE type=%d local=(%.1f,%.1f) no pending (filter)\n",
                 type, local->x, local->y);
    }
    real_mec6(self, type, local, screen, button, buttons, mods);
}

/* QWheelEvent(QPointF pos, QPointF globalPos, QPoint pixelDelta, QPoint angleDelta,
 *            Qt::MouseButtons, Qt::KeyboardModifiers, Qt::ScrollPhase, bool inverted,
 *            Qt::MouseEventSource) */
static void (*real_wec)(void *, QPointF, QPointF, uint64_t, uint64_t, int, int, int, int, int);
void cursor_wec(void *self, QPointF pos, QPointF global, uint64_t pixelDelta,
                uint64_t angleDelta, int buttons, int mods, int phase, int inverted, int source)
    __asm__("_ZN11QWheelEventC1E7QPointFS0_6QPointS1_6QFlagsIN2Qt11MouseButtonEES2_INS3_16KeyboardModifierEENS3_11ScrollPhaseEbNS3_16MouseEventSourceE");
void cursor_wec(void *self, QPointF pos, QPointF global, uint64_t pixelDelta,
                uint64_t angleDelta, int buttons, int mods, int phase, int inverted, int source)
{
    if (!real_wec)
        real_wec = (void (*)(void *, QPointF, QPointF, uint64_t, uint64_t, int, int, int, int, int))
            dlsym(RTLD_NEXT,
                "_ZN11QWheelEventC1E7QPointFS0_6QPointS1_6QFlagsIN2Qt11MouseButtonEES2_INS3_16KeyboardModifierEENS3_11ScrollPhaseEbNS3_16MouseEventSourceE");
    void *ra = __builtin_return_address(0);
    if (from_cursor_filter(ra)) {
        double sx, sy;
        if (take_pending(31, pos.x, pos.y, &sx, &sy)) {
            if (logfd >= 0)
                slog("WHEEL pos=(%.1f,%.1f) oldGlobal=(%.1f,%.1f) -> (%.1f,%.1f)\n",
                     pos.x, pos.y, global.x, global.y, sx, sy);
            QPointF fixed = { sx, sy };
            real_wec(self, pos, fixed, pixelDelta, angleDelta, buttons, mods, phase, inverted, source);
            return;
        }
        if (logfd >= 0)
            slog("WHEEL pos=(%.1f,%.1f) no pending (filter)\n", pos.x, pos.y);
    }
    real_wec(self, pos, global, pixelDelta, angleDelta, buttons, mods, phase, inverted, source);
}
