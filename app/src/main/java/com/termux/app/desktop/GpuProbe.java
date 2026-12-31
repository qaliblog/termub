package com.termux.app.desktop;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reports the real GPU stack available to the Android app.
 *
 * Stock Android exposes the Mali GPU to the Android app through EGL/GLES, Vulkan
 * and AHardwareBuffer, but not as Linux device nodes inside a proot guest. This
 * probe runs in the Android process, creates an EGL/GLES context on a 1x1
 * pbuffer, and records the actual renderer, driver version, useful extensions
 * and the Vulkan feature level declared by the device. The desktop view is
 * already presented by Android's hardware-accelerated Canvas.
 *
 * The probe is deliberately separate from the display transport, so a future
 * native Android GPU/hardware-buffer bridge can use this information without
 * changing the guest session or the APK layout.
 */
public final class GpuProbe {
    private static final String TAG = "TermUB-GpuProbe";
    private static final String REPORT_FILE = "android-gpu.txt";
    private static final AtomicBoolean sProbeRunning = new AtomicBoolean(false);

    private GpuProbe() {}

    /**
     * Probe the Android GPU off the main thread, reusing the saved report when it was
     * already produced for this SDK/device. EGL context creation is not needed on every
     * activity start and must not delay the desktop session starting.
     */
    public static void probeAsync(Context context) {
        Context app = context.getApplicationContext();
        if (!sProbeRunning.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                File out = new File(app.getFilesDir(), REPORT_FILE);
                String prefix = reportPrefix();
                String cached = readReport(out);
                if (cached != null && cached.startsWith(prefix)) {
                    return;
                }
                String report = buildReport(app);
                Log.i(TAG, "Android GPU report:\n" + report);
                writeReport(out, report);
            } catch (Throwable t) {
                Log.w(TAG, "Could not probe the Android GPU", t);
            } finally {
                sProbeRunning.set(false);
            }
        }, "termub-gpu-probe");
        thread.setDaemon(true);
        thread.start();
    }

    /** Probe the Android GPU and write the report to the app files dir. */
    public static String probe(Context context) {
        String report = buildReport(context);
        Log.i(TAG, "Android GPU report:\n" + report);
        try {
            writeReport(new File(context.getFilesDir(), REPORT_FILE), report);
        } catch (Throwable t) {
            Log.w(TAG, "Could not write " + REPORT_FILE, t);
        }
        return report;
    }

    private static String reportPrefix() {
        return "ANDROID_SDK=" + android.os.Build.VERSION.SDK_INT + "\n"
            + "DEVICE=" + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + "\n";
    }

    @SuppressLint("NewApi")
    private static String readReport(File file) {
        try {
            if (!file.isFile()) return null;
            return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void writeReport(File out, String report) throws Exception {
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(report.getBytes(StandardCharsets.UTF_8));
        }
    }

    public static String buildReport(Context context) {
        StringBuilder sb = new StringBuilder();
        sb.append("ANDROID_SDK=").append(android.os.Build.VERSION.SDK_INT).append('\n');
        sb.append("DEVICE=").append(android.os.Build.MANUFACTURER).append(' ')
          .append(android.os.Build.MODEL).append('\n');
        try {
            PackageManager pm = context.getPackageManager();
            int level = featureLevel(pm, PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL);
            sb.append("VULKAN_LEVEL=")
              .append(level >= 0 ? String.valueOf(level) : "unavailable")
              .append('\n');
            int version = featureLevel(pm, PackageManager.FEATURE_VULKAN_HARDWARE_VERSION);
            sb.append("VULKAN_VERSION=")
              .append(version >= 0 ? decodeVulkanVersion(version) : "unavailable")
              .append('\n');
        } catch (Throwable t) {
            sb.append("VULKAN=query failed: ").append(t).append('\n');
        }
        appendEglReport(sb);
        return sb.toString().trim();
    }

    /** PackageManager.getSystemFeatureLevel(String) via reflection (API-dependent). */
    private static int featureLevel(PackageManager pm, String feature) {
        try {
            Object value = PackageManager.class
                .getMethod("getSystemFeatureLevel", String.class)
                .invoke(pm, feature);
            return value instanceof Integer ? (Integer) value : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String decodeVulkanVersion(int version) {
        int major = (version >> 22) & 0x7f;
        int minor = (version >> 12) & 0x3ff;
        int patch = version & 0xfff;
        return major + "." + minor + "." + patch;
    }

    @SuppressLint("NewApi")
    private static void appendEglReport(StringBuilder sb) {
        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) {
                sb.append("ANDROID_EGL=no display\n");
                return;
            }
            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                sb.append("ANDROID_EGL=initialize failed\n");
                return;
            }
            sb.append("ANDROID_EGL=").append(version[0]).append('.').append(version[1]).append('\n');
            sb.append("ANDROID_EGL_VENDOR=").append(EGL14.eglQueryString(display, EGL14.EGL_VENDOR)).append('\n');
            sb.append("ANDROID_EGL_VERSION=").append(EGL14.eglQueryString(display, EGL14.EGL_VERSION)).append('\n');

            int[] configAttrs = new int[] {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, numConfigs, 0)
                    || numConfigs[0] < 1) {
                sb.append("ANDROID_GLES=no ES2 config\n");
                return;
            }
            int[] pbufferAttrs = new int[] { EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE };
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], pbufferAttrs, 0);
            if (surface == EGL14.EGL_NO_SURFACE) {
                sb.append("ANDROID_GLES=pbuffer creation failed\n");
                return;
            }
            int[] ctxAttrs = new int[] { EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE };
            ctx = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttrs, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT
                    || !EGL14.eglMakeCurrent(display, surface, surface, ctx)) {
                sb.append("ANDROID_GLES=context creation failed\n");
                return;
            }
            sb.append("ANDROID_GL_VENDOR=").append(GLES20.glGetString(GLES20.GL_VENDOR)).append('\n');
            sb.append("ANDROID_GL_RENDERER=").append(GLES20.glGetString(GLES20.GL_RENDERER)).append('\n');
            sb.append("ANDROID_GL_VERSION=").append(GLES20.glGetString(GLES20.GL_VERSION)).append('\n');
            String ext = GLES20.glGetString(GLES20.GL_EXTENSIONS);
            sb.append("ANDROID_EXT_EGL_IMAGE=")
              .append(ext != null && ext.contains("GL_OES_EGL_image") ? "yes" : "no").append('\n');
            sb.append("ANDROID_EXT_DMA_BUF=")
              .append(ext != null && (ext.contains("GL_EXT_EGL_image_storage")
                  || ext.contains("GL_OES_EGL_image_external")) ? "yes" : "no").append('\n');
        } catch (Throwable t) {
            sb.append("ANDROID_EGL=probe failed: ").append(t).append('\n');
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                    if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, ctx);
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
                    EGL14.eglTerminate(display);
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
