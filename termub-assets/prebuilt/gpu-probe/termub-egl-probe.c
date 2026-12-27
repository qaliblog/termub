/*
 * termub-egl-probe - Report the EGL/GLES renderer available to the guest.
 *
 * Built by provision-desktop.sh and installed at /usr/local/bin/termub-egl-probe.
 * The desktop session runs this probe before starting Mir. When it reports a
 * real hardware renderer, the session leaves Mesa's hardware EGL path enabled.
 * Otherwise the session uses the documented llvmpipe fallback.
 *
 * It tries EGL_PLATFORM_SURFACELESS_MESA first, then the default display, so it
 * also works under proot where there is no window system connection.
 *
 * Output: one "KEY=VALUE" line per field (KEY=RENDERER, VENDOR, VERSION, EGL).
 * Exit status is 0 when an EGL context was created.
 *
 * Copyright (c) TermUB Contributors
 * SPDX-License-Identifier: MIT
 */
#define EGL_EGLEXT_PROTOTYPES
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <stdio.h>
#include <string.h>

#ifndef EGL_PLATFORM_SURFACELESS_MESA
#define EGL_PLATFORM_SURFACELESS_MESA 0x31DD
#endif

static void print_clean(const char *key, const char *value) {
    printf("%s=", key);
    if (!value) {
        printf("unavailable\n");
        return;
    }
    for (const char *p = value; *p; ++p) {
        if (*p == '\n' || *p == '\r') {
            putchar(' ');
        } else {
            putchar(*p);
        }
    }
    putchar('\n');
}

int main(void) {
    EGLDisplay dpy = EGL_NO_DISPLAY;
    PFNEGLGETPLATFORMDISPLAYEXTPROC get_platform_display =
        (PFNEGLGETPLATFORMDISPLAYEXTPROC)eglGetProcAddress("eglGetPlatformDisplayEXT");
    if (get_platform_display) {
        dpy = get_platform_display(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, NULL);
    }
    if (dpy == EGL_NO_DISPLAY) {
        dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    }
    if (dpy == EGL_NO_DISPLAY) {
        print_clean("EGL", "no display");
        print_clean("RENDERER", NULL);
        return 1;
    }

    EGLint major = 0, minor = 0;
    if (!eglInitialize(dpy, &major, &minor)) {
        printf("EGL=initialize failed (0x%x)\n", (unsigned)eglGetError());
        print_clean("RENDERER", NULL);
        return 1;
    }
    char egl_version[64];
    snprintf(egl_version, sizeof(egl_version), "%d.%d", major, minor);
    print_clean("EGL", egl_version);

    if (!eglBindAPI(EGL_OPENGL_ES_API)) {
        print_clean("EGL_API", "eglBindAPI failed");
        eglTerminate(dpy);
        return 1;
    }

    const EGLint config_attrs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8,
        EGL_GREEN_SIZE, 8,
        EGL_BLUE_SIZE, 8,
        EGL_NONE
    };
    EGLConfig config = NULL;
    EGLint num_configs = 0;
    if (!eglChooseConfig(dpy, config_attrs, &config, 1, &num_configs) || num_configs < 1) {
        print_clean("EGL_CONFIG", "no ES2 pbuffer config");
        print_clean("RENDERER", NULL);
        eglTerminate(dpy);
        return 1;
    }

    const EGLint pbuffer_attrs[] = { EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE };
    EGLSurface surface = eglCreatePbufferSurface(dpy, config, pbuffer_attrs);
    if (surface == EGL_NO_SURFACE) {
        print_clean("EGL_SURFACE", "pbuffer creation failed");
        print_clean("RENDERER", NULL);
        eglTerminate(dpy);
        return 1;
    }

    const EGLint ctx_attrs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ctx = eglCreateContext(dpy, config, EGL_NO_CONTEXT, ctx_attrs);
    if (ctx == EGL_NO_CONTEXT || !eglMakeCurrent(dpy, surface, surface, ctx)) {
        print_clean("EGL_CONTEXT", "context creation failed");
        print_clean("RENDERER", NULL);
        eglTerminate(dpy);
        return 1;
    }

    print_clean("VENDOR", (const char *)glGetString(GL_VENDOR));
    print_clean("RENDERER", (const char *)glGetString(GL_RENDERER));
    print_clean("VERSION", (const char *)glGetString(GL_VERSION));

    const char *exts = (const char *)glGetString(GL_EXTENSIONS);
    print_clean("DMA_BUF_IMPORT",
        (exts && (strstr(exts, "GL_OES_EGL_image") || strstr(exts, "EGL_EXT_image_dma_buf_import")))
            ? "yes" : "no");

    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(dpy, ctx);
    eglDestroySurface(dpy, surface);
    eglTerminate(dpy);
    return 0;
}
