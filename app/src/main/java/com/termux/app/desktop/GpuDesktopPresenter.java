package com.termux.app.desktop;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.TextureView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Presents the guest desktop through an explicit EGL/GLES context on a {@link TextureView}.
 *
 * <p>The guest still composes its desktop with llvmpipe (Mali is not reachable from the proot
 * guest). What changes here is the Android presentation path: frames from the shared
 * framebuffer are uploaded straight from the mapping into a GL texture - only the dirty
 * rectangle reported by the bridge once a frame is already on screen - and drawn by the Mali
 * GPU with letterboxing/filtering and composited by SurfaceFlinger. The older Bitmap/Canvas
 * path remains as a fallback if EGL cannot start.
 */
public final class GpuDesktopPresenter implements TextureView.SurfaceTextureListener {
    private static final String TAG = "TermubDesktopGpu";

    private static final long ACTIVE_POLL_MS = 4;
    // Poll at display cadence even after the active window: a guest frame produced
    // by a timer, an app finishing its startup or an animation after 2 s of quiet
    // is not preceded by an input wake. The old 100 ms idle poll held such frames
    // back by an average of 50 ms (up to 100 ms). Checking one mapped header word
    // every 8 ms is negligible next to the guest's rendering cost.
    private static final long SLOW_POLL_MS = 8;
    private static final long ACTIVE_WINDOW_MS = 2000L;
    private static final int FRAME_LOG_EVERY = 300;

    public interface Listener {
        /** The GLES context is live; the following frames come from the GPU presenter. */
        void onGlReady(@NonNull String renderer);
        /** EGL/GLES could not be started; the caller should fall back to the Canvas path. */
        void onGlUnavailable(@NonNull String reason);
        /** Presentation state changed (first frame shown and/or a session restart is pending). */
        void onGlStateChanged(boolean frameShown, boolean sessionPending);
    }

    private final TextureView mTextureView;
    private final LomiriDesktopDisplay mDisplay;
    private final Listener mListener;
    private final long mStartupT0;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());

    private final Object mLock = new Object();
    private boolean mWake;
    private volatile boolean mRunning;
    @Nullable
    private Thread mGlThread;

    private volatile Runnable mWakeListener;

    public GpuDesktopPresenter(@NonNull Context context, @NonNull TextureView textureView,
                               @NonNull LomiriDesktopDisplay display, @NonNull Listener listener) {
        mTextureView = textureView;
        mDisplay = display;
        mListener = listener;
        mStartupT0 = display.getStartupT0();
        mTextureView.setOpaque(true);
        mTextureView.setSurfaceTextureListener(this);
    }

    /** Wake the GL poll loop immediately (input was sent to the guest). */
    public void wake() {
        synchronized (mLock) {
            mWake = true;
            mLock.notifyAll();
        }
    }

    public void release() {
        mTextureView.setSurfaceTextureListener(null);
        stopGl();
    }

    // ------------------------------------------------------------ SurfaceTextureListener

    @Override
    public void onSurfaceTextureAvailable(@NonNull SurfaceTexture surface, int width, int height) {
        startGl(surface);
    }

    @Override
    public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture surface, int width, int height) {
        wake();
    }

    @Override
    public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surface) {
        // The EGL window surface must be gone before the TextureView releases its SurfaceTexture.
        stopGl();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surface) {
    }

    private void startGl(@NonNull SurfaceTexture surface) {
        stopGl();
        mRunning = true;
        Thread thread = new Thread(() -> glLoop(surface), "termub-desktop-gl");
        mGlThread = thread;
        thread.start();
    }

    private void stopGl() {
        mRunning = false;
        wake();
        Thread thread = mGlThread;
        mGlThread = null;
        if (thread != null && thread != Thread.currentThread()) {
            try {
                thread.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void pollWait(long ms) throws InterruptedException {
        synchronized (mLock) {
            if (!mWake && ms > 0) mLock.wait(ms);
            mWake = false;
        }
    }

    // ------------------------------------------------------------ EGL / GLES

    private void glLoop(@NonNull SurfaceTexture surface) {
        Thread self = Thread.currentThread();
        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
        int program = 0;
        int texture = 0;
        String failure = null;
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) {
                failure = "no EGL display";
                return;
            }
            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                failure = "eglInitialize failed";
                return;
            }
            int[] configAttrs = new int[] {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numConfigs = new int[1];
            if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, numConfigs, 0)
                    || numConfigs[0] < 1) {
                failure = "no ES2 window config";
                return;
            }
            eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], surface,
                new int[] { EGL14.EGL_NONE }, 0);
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                failure = "eglCreateWindowSurface failed (0x"
                    + Integer.toHexString(EGL14.eglGetError()) + ")";
                eglSurface = EGL14.EGL_NO_SURFACE;
                return;
            }
            int[] contextAttrs = new int[] {
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE
            };
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                contextAttrs, 0);
            if (context == EGL14.EGL_NO_CONTEXT
                    || !EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) {
                failure = "EGL context creation failed (0x"
                    + Integer.toHexString(EGL14.eglGetError()) + ")";
                return;
            }
            EGL14.eglSwapInterval(display, 1);

            String renderer = GLES20.glGetString(GLES20.GL_RENDERER);
            String vendor = GLES20.glGetString(GLES20.GL_VENDOR);
            String glVersion = GLES20.glGetString(GLES20.GL_VERSION);
            Log.i(TAG, "GLES presenter ready: renderer=" + renderer + ", vendor=" + vendor
                + ", version=" + glVersion);

            program = buildProgram();
            if (program == 0) {
                failure = "shader program failed";
                return;
            }
            texture = createTexture();

            float[] vertices = new float[16];
            FloatBuffer vertexBuffer = ByteBuffer.allocateDirect(vertices.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
            ByteBuffer staging = null;
            int texWidth = 0;
            int texHeight = 0;
            int frames = 0;
            boolean shown = false;
            boolean lastShown = false;
            boolean lastPending = false;
            long lastFrameAt = 0;
            int[] surfaceWidth = new int[1];
            int[] surfaceHeight = new int[1];
            int lastViewportW = -1;
            int lastViewportH = -1;

            mDisplay.resetPresentationCursor();
            postReady("renderer=" + renderer + " (" + glVersion + ")");

            while (mRunning && mGlThread == self) {
                LomiriDesktopDisplay.GlFrame frame = mDisplay.pollFrameForGl();
                boolean redraw = false;

                if (frame != null) {
                    if (texWidth != frame.width || texHeight != frame.height) {
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
                        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                            frame.width, frame.height, 0, GLES20.GL_RGBA,
                            GLES20.GL_UNSIGNED_BYTE, null);
                        texWidth = frame.width;
                        texHeight = frame.height;
                        frame.fullFrame = true;
                    }
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
                    if (frame.fullFrame) {
                        ByteBuffer pixels = frame.pixels;
                        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0,
                            frame.width, frame.height, GLES20.GL_RGBA,
                            GLES20.GL_UNSIGNED_BYTE, pixels);
                    } else {
                        int needed = frame.w * frame.h * 4;
                        if (staging == null || staging.capacity() < needed) {
                            staging = ByteBuffer.allocateDirect(needed)
                                .order(ByteOrder.nativeOrder());
                        }
                        staging.clear();
                        ByteBuffer src = frame.pixels;
                        int base = src.position();
                        for (int row = 0; row < frame.h; row++) {
                            // Raise the limit before moving the position: the previous row's
                            // limit sits at its right edge, which is before the next row's
                            // start when the dirty rectangle is narrower than the frame.
                            src.limit(src.capacity());
                            src.position(base + row * frame.stride);
                            src.limit(base + row * frame.stride + frame.w * 4);
                            staging.put(src);
                        }
                        staging.position(0);
                        staging.limit(needed);
                        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, frame.x, frame.y,
                            frame.w, frame.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, staging);
                    }
                    frames++;
                    lastFrameAt = SystemClock.elapsedRealtime();
                    shown = true;
                    redraw = true;
                    if (frames <= 3 || frames % FRAME_LOG_EVERY == 0) {
                        Log.i(TAG, "Drew GPU frame " + frames + " (" + frame.width + "x"
                            + frame.height + ", uploaded " + frame.w + "x" + frame.h
                            + " at " + frame.x + "," + frame.y
                            + (frame.fullFrame ? " full" : " dirty") + ") via " + renderer);
                    }
                }

                boolean pending = mDisplay.isNewSessionPending();
                if (shown != lastShown || pending != lastPending) {
                    lastShown = shown;
                    lastPending = pending;
                    postState(shown, pending);
                }

                if ((redraw || texWidth > 0) && texWidth > 0) {
                    if (EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH,
                            surfaceWidth, 0)
                            && EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT,
                            surfaceHeight, 0)
                            && surfaceWidth[0] > 0 && surfaceHeight[0] > 0) {
                        // Redraw when a frame arrived or the surface changed size; otherwise
                        // keep the previous texture on screen without touching the GPU.
                        boolean viewportChanged = surfaceWidth[0] != lastViewportW
                            || surfaceHeight[0] != lastViewportH;
                        if (redraw || viewportChanged) {
                            lastViewportW = surfaceWidth[0];
                            lastViewportH = surfaceHeight[0];
                            computeVertices(surfaceWidth[0], surfaceHeight[0], texWidth, texHeight,
                                vertices);
                            vertexBuffer.position(0);
                            vertexBuffer.put(vertices);
                            vertexBuffer.position(0);
                            drawFrame(program, texture, vertexBuffer, surfaceWidth[0],
                                surfaceHeight[0]);
                            EGL14.eglSwapBuffers(display, eglSurface);
                            if (frames == 1) {
                                Log.i(TAG, "Startup milestone: first Android-presented frame +"
                                    + (SystemClock.elapsedRealtime() - mStartupT0) + "ms (GPU)");
                            }
                        }
                    }
                }

                long interval;
                if (redraw) {
                    interval = 1;
                } else if (SystemClock.elapsedRealtime() - lastFrameAt < ACTIVE_WINDOW_MS) {
                    interval = ACTIVE_POLL_MS;
                } else {
                    interval = SLOW_POLL_MS;
                }
                try {
                    pollWait(interval);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (Throwable t) {
            failure = "GL thread failed: " + t;
            Log.e(TAG, "GL presenter thread failed", t);
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT);
                    if (texture != 0) GLES20.glDeleteTextures(1, new int[] { texture }, 0);
                    if (program != 0) GLES20.glDeleteProgram(program);
                    if (context != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglDestroyContext(display, context);
                    }
                    if (eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglDestroySurface(display, eglSurface);
                    }
                    EGL14.eglTerminate(display);
                }
            } catch (Throwable ignored) {
            }
            if (failure != null) {
                Log.w(TAG, "GPU presenter unavailable: " + failure + "; falling back to Canvas");
                final String reason = failure;
                mMainHandler.post(() -> mListener.onGlUnavailable(reason));
            }
        }
    }

    private static int buildProgram() {
        int vs = compileShader(GLES20.GL_VERTEX_SHADER,
            "attribute vec4 aPos;\n"
            + "attribute vec2 aTex;\n"
            + "varying vec2 vTex;\n"
            + "void main() { gl_Position = aPos; vTex = aTex; }\n");
        int fs = compileShader(GLES20.GL_FRAGMENT_SHADER,
            "precision mediump float;\n"
            + "varying vec2 vTex;\n"
            + "uniform sampler2D uTex;\n"
            + "void main() { gl_FragColor = texture2D(uTex, vTex); }\n");
        if (vs == 0 || fs == 0) return 0;
        int program = GLES20.glCreateProgram();
        if (program == 0) return 0;
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linked[0] == 0) {
            Log.e(TAG, "Program link failed: " + GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    private static int compileShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) return 0;
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            Log.e(TAG, "Shader compile failed: " + GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    private static int createTexture() {
        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        int texture = textures[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE);
        return texture;
    }

    private static void drawFrame(int program, int texture, FloatBuffer vertices,
                                  int viewWidth, int viewHeight) {
        GLES20.glViewport(0, 0, viewWidth, viewHeight);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
        int uTex = GLES20.glGetUniformLocation(program, "uTex");
        GLES20.glUniform1i(uTex, 0);
        int aPos = GLES20.glGetAttribLocation(program, "aPos");
        int aTex = GLES20.glGetAttribLocation(program, "aTex");
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glEnableVertexAttribArray(aTex);
        vertices.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, vertices);
        vertices.position(2);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, vertices);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    /** Same destination rule as LomiriDesktopView: edge to edge unless aspects differ. */
    private static void computeVertices(int viewWidth, int viewHeight, int frameWidth,
                                        int frameHeight, float[] out) {
        int left = 0, top = 0, right = viewWidth, bottom = viewHeight;
        if (frameWidth > 0 && frameHeight > 0 && viewWidth > 0 && viewHeight > 0) {
            float aspectRatio = ((float) frameWidth / frameHeight)
                / ((float) viewWidth / viewHeight);
            if (!(aspectRatio > 0.96f && aspectRatio < 1.04f)) {
                float scale = Math.min((float) viewWidth / frameWidth,
                    (float) viewHeight / frameHeight);
                int drawWidth = Math.round(frameWidth * scale);
                int drawHeight = Math.round(frameHeight * scale);
                left = (viewWidth - drawWidth) / 2;
                top = (viewHeight - drawHeight) / 2;
                right = left + drawWidth;
                bottom = top + drawHeight;
            }
        }
        float x0 = 2f * left / viewWidth - 1f;
        float x1 = 2f * right / viewWidth - 1f;
        // GL viewport origin is bottom-left; screen top has the larger clip-space y.
        float yTop = 1f - 2f * top / viewHeight;
        float yBottom = 1f - 2f * bottom / viewHeight;
        // Texture row 0 is uploaded from the top of the frame, so v=0 is the top edge.
        int i = 0;
        out[i++] = x0; out[i++] = yBottom; out[i++] = 0f; out[i++] = 1f;
        out[i++] = x1; out[i++] = yBottom; out[i++] = 1f; out[i++] = 1f;
        out[i++] = x0; out[i++] = yTop;    out[i++] = 0f; out[i++] = 0f;
        out[i++] = x1; out[i++] = yTop;    out[i++] = 1f; out[i++] = 0f;
    }

    private void postReady(@NonNull String renderer) {
        mMainHandler.post(() -> mListener.onGlReady(renderer));
    }

    private void postState(boolean shown, boolean pending) {
        mMainHandler.post(() -> mListener.onGlStateChanged(shown, pending));
    }
}
