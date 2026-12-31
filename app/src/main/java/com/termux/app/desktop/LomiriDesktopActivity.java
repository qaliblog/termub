package com.termux.app.desktop;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.SparseIntArray;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;

import androidx.core.graphics.Insets;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.app.TermuxInstaller;
import com.termux.app.TermuxService;
import com.termux.shared.logger.Logger;
import com.termux.shared.shell.ShellUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysConstants;
import com.termux.shared.termux.extrakeys.ExtraKeysInfo;
import com.termux.shared.termux.extrakeys.ExtraKeysView;
import com.termux.shared.termux.extrakeys.SpecialButton;
import com.termux.shared.termux.settings.properties.TermuxAppSharedProperties;
import com.termux.shared.termux.settings.properties.TermuxPropertyConstants;
import com.termux.shared.termux.settings.preferences.TermuxAppSharedPreferences;

import org.json.JSONException;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Full Lomiri desktop environment rendered through Mir.
 *
 * <p>The heavy lifting happens inside the packaged Ubuntu 26.04 LTS guest: the
 * {@code termub-desktop} host script enters Ubuntu via proot and starts the
 * {@code termub-desktop-session} script, which brings up a Mir compositor with a
 * software (egl-generic) renderer on a virtual output, starts the Lomiri shell on it,
 * and runs {@code termub-mir-bridge} to pump frames into the shared framebuffer and
 * inject injected input.
 *
 * <p>This activity owns the Android side of that bridge: the shared framebuffer is
 * presented on {@link LomiriDesktopView}, and the existing mini-keyboard (reused
 * unchanged) plus touch gestures feed input back to the guest.
 *
 * <p>No VNC or remote-desktop protocol is involved: frames travel through a local
 * memory-mapped file and input through a local abstract socket.
 */
public final class LomiriDesktopActivity extends AppCompatActivity implements ServiceConnection {

    private static final String LOG_TAG = "LomiriDesktopActivity";

    public static final String EXTRA_FORCE_TERMINAL = "com.termux.app.desktop.FORCE_TERMINAL";

    /** Desktop sessions are background Termux sessions; this name deduplicates them. */
    private static final String DESKTOP_SESSION_NAME = "termub-desktop";

    /** Saved state key for the left sidebar toggle (preserved across activity recreation). */
    private static final String STATE_SIDEBAR_VISIBLE = "termub_sidebar_visible";
    /** Shared-runtime control file watched by the guest (1 = visible, 0 = hidden). */
    private static final String SIDEBAR_STATE_FILE = "sidebar-visible";
    /** Guest top-bar controls: guest writes desired actions, host publishes authoritative state. */
    private static final String TOPBAR_STATE_FILE = "topbar-state.ini";
    private static final String TOPBAR_ACTION_FILE = "topbar-action.ini";

    /**
     * Longest edge of the guest desktop output, in pixels.
     *
     * <p>The guest renders into a software (llvmpipe) compositor and every capture copies the
     * whole output into shared memory, so the pixel count is the per-frame cost. The previous
     * 600 px portrait / 300 px landscape outputs (340x600, 906x300 on the POCO X6 Pro) were
     * upscaled about 3.6x to the phone surface and text looked soft. A 1200 px long edge renders
     * the same layout at twice the sharpness while keeping the physical UI size unchanged (the
     * Lomiri grid unit is scaled with the output, see GRID_UNIT_PX in termub-desktop-session),
     * and keeps the pixel count at about 0.8 MP portrait / 0.5 MP landscape - practical for
     * llvmpipe. Both orientations are derived from the same long edge, so DPI stays consistent
     * across rotation.
     */
    private static final int DESKTOP_MAX_EDGE = 1200;
    /**
     * Desktop grid unit (GRID_UNIT_PX) that matches the readability profile:
     * 1200/120 = 10 (was 8 at 150), so the same 1200 px desktop renders 25% larger UI.
     */
    private static final float DESKTOP_MAX_EDGE_PER_GU = 120f;

    /**
     * Ask the guest's outer Mir server to resize its virtual output in place, and watch for
     * the result. The patched virtual display platform (`mir-virtual-resize`) applies the
     * request as a live display configuration change; the nested Lomiri shell and the bridge
     * follow the new output size, so the running desktop, its windows and its applications
     * stay alive across the rotation. The Ctrl-Alt-Right shortcut this used before never
     * worked through the virtual keyboard (and restarted the whole guest in the end); the
     * restart is kept only as a fallback when the live request is not honoured.
     */
    private void requestRotation(int gw, int gh) {
        if (mDisplay == null) return;
        mFastRotationPending = true;
        mFastRotationStartedAt = SystemClock.elapsedRealtime();
        mFastRotationTargetWidth = gw;
        mFastRotationTargetHeight = gh;
        if (mDisplay.requestOutputResize(gw, gh)) {
            Log.i(LOG_TAG, "Requested a live output resize to " + gw + "x" + gh
                + " (the desktop session stays alive)");
        } else {
            Log.w(LOG_TAG, "Could not write the live resize request; restarting the desktop instead");
            mFastRotationPending = false;
            restartSession(gw, gh);
            return;
        }
        scheduleSurfaceCheck();
    }

    /**
     * Resolve a rotation that was handed to the guest: keep it if the guest now produces frames
     * at the requested size, restart the desktop if it never does.
     */
    private void checkFastRotation() {
        if (!mFastRotationPending || mDisplay == null) return;
        scheduleSurfaceCheck();

        int frameWidth = mDisplay.getFrameWidth();
        int frameHeight = mDisplay.getFrameHeight();
        if (frameWidth > 0 && frameHeight > 0
                && Math.abs(frameWidth - mFastRotationTargetWidth) <= 8
                && Math.abs(frameHeight - mFastRotationTargetHeight) <= 8) {
            mFastRotationPending = false;
            mSessionGeometryWidth = frameWidth;
            mSessionGeometryHeight = frameHeight;
            mSettledWidth = mFastRotationTargetWidth;
            mSettledHeight = mFastRotationTargetHeight;
            rememberGeometry(frameWidth, frameHeight);
            Log.i(LOG_TAG, "Desktop resized live without restarting the guest (the guest now renders "
                + frameWidth + "x" + frameHeight + ")");
            return;
        }

        long elapsed = SystemClock.elapsedRealtime() - mFastRotationStartedAt;
        if (elapsed < FAST_ROTATION_TIMEOUT_MS) return;

        mFastRotationPending = false;
        Log.w(LOG_TAG, "The compositor did not resize its output within "
            + FAST_ROTATION_TIMEOUT_MS + "ms; restarting the desktop instead");
        restartSession(mFastRotationTargetWidth, mFastRotationTargetHeight);
    }

    /**
     * The geometry the desktop last actually ran at, remembered across app starts.
     *
     * <p>The guest come-up (proot, Mir on llvmpipe, Lomiri) is tens of seconds, so the wait for the
     * first layout pass before it can start is on the critical path of every cold start. Starting
     * the remembered geometry as soon as the runtime is ready takes that wait out, and if the
     * layout then lands in the other orientation the ordinary rotation path replaces the session
     * anyway. Stored per the user's last desktop orientation, which is what "loads in the state I
     * left it in" means here.
     */
    private static final String DESKTOP_PREFS = "termub-desktop";
    private static final String PREF_GEOMETRY_WIDTH = "geometry_width";
    private static final String PREF_GEOMETRY_HEIGHT = "geometry_height";
    /** Immersive fullscreen preference; enabled by default on a fresh install. */
    private static final String PREF_FULLSCREEN = "fullscreen_mode";
    /** Helper navbar visibility preference; default matches the historical always-visible bar. */
    private static final String PREF_HELPER_NAVBAR_VISIBLE = "helper_navbar_visible";
    private static final String STATE_FULLSCREEN = "termub_fullscreen";
    private static final String STATE_HELPER_NAVBAR_VISIBLE = "termub_helper_navbar_visible";

    /**
     * How long a surface size has to hold before a session is started (or restarted) for it.
     * A rotation reports several intermediate sizes as the window animates; starting the guest
     * at one of those would leave it rendering for a shape the screen no longer has, and a
     * same-orientation size change is deliberately absorbed by scaling rather than restarted.
     */
    private static final long GEOMETRY_SETTLE_MS = 50;
    private int mSettledWidth;
    private int mSettledHeight;
    private long mSettledSince;
    // A settle wake-up is always scheduled from geometrySettled(); it needs no "posted" guard
    // because an extra wake-up only re-runs the (idempotent) geometry check.

    private static final float DEFAULT_EXTRA_KEYS_ROW_DP = 37.5f;

    private TermuxService mTermuxService;
    private boolean mSessionRequested;
    /** The reason syncSessionToSurface() is currently blocked, logged once when it changes. */
    @Nullable
    private String mSessionBlockReason;
    /** The last "desktop geometry not usable" reason logged, so the 100ms re-check does not spam. */
    @Nullable
    private String mGeometryDiagReason;
    private boolean mIsInvalidState;

    private LomiriDesktopDisplay mDisplay;
    private LomiriDesktopView mDesktopSurface;
    @Nullable
    private GpuDesktopPresenter mGpuPresenter;
    /** Left launcher/sidebar state. Always hidden on a fresh desktop launch. */
    private boolean mSidebarVisible;
    private ImageButton mSidebarButton;
    private ExtraKeysView mExtraKeysView;
    private View mKeyboardContainer;
    private boolean mSoftKeyboardVisible;
    /** Inner content (helper navbar + surface + mini-keyboard); receives system-bar/IME insets. */
    private View mContentRoot;
    /** Existing top helper strip carrying the sidebar button and Terminal escape hatch. */
    private View mHelperNavbar;
    /** Latest window insets, kept so the selected fullscreen state can be reapplied. */
    @Nullable
    private WindowInsetsCompat mLastInsets;
    /** True while the Android status bar is hidden for immersive desktop mode. */
    private boolean mFullscreenMode;
    /** True while the existing helper navbar strip is shown. */
    private boolean mHelperNavbarVisible;

    /** Shared clipboard bridge with the guest (event-driven AF_UNIX socket). */
    private DesktopClipboardBridge mClipboardBridge;
    private ClipboardManager mClipboardManager;
    private boolean mClipboardResumed;
    private boolean mClipboardListenerRegistered;
    private String mLastAndroidClipboardText;
    private boolean mHasLastAndroidClipboardText;
    private String mPendingDesktopClipboardText;
    private boolean mHasPendingDesktopClipboardText;
    private final ClipboardManager.OnPrimaryClipChangedListener mClipboardListener = () -> {
        if (!mClipboardResumed) return;
        syncAndroidClipboardToDesktop(true);
    };
    /** True while the device is in landscape; selects the one-row landscape mini-keyboard. */
    private boolean mLandscape;
    private TermuxAppSharedProperties mProperties;
    private TermuxAppSharedPreferences mPreferences;
    private float mDefaultExtraKeysRowHeightPx;
    /**
     * The geometry the running (or most recently started) guest session renders at, or 0 before the
     * first session is started. A guest session renders at exactly one size - the Mir output size
     * is fixed when the compositor starts - so this is what a rotation has to be compared against,
     * not "whatever size the view has right now".
     */
    private int mSessionGeometryWidth;
    private int mSessionGeometryHeight;
    /** Coalesces the burst of layout/config callbacks a rotation produces into a single check. */
    private final Handler mSurfaceHandler = new Handler(Looper.getMainLooper());
    private final Runnable mSurfaceCheck = this::syncSessionToSurface;
    /**
     * How long to wait before re-checking the desktop geometry after a configuration change.
     * A layout change (the view's OnLayoutChangeListener) checks immediately, so this delay is
     * only for the case where the configuration change fires before the layout completes - it
     * coalesces a burst of configuration changes into one check instead of checking many times.
     */
    private static final long SURFACE_CHECK_DELAY_MS = 50L;
    /** How often to make sure a desktop session actually exists while one should be running. */
    private static final long SESSION_WATCHDOG_INTERVAL_MS = 5000L;

    /**
     * Evdev code of the key that turns Mir's output a quarter turn (KEY_RIGHT).
     *
     * <p>Mir's demo server rotates its output on Ctrl-Alt-arrow when it is started with
     * {@code --screen-rotation}. Rotating the output repaints the shell at the new shape in a
     * few hundred milliseconds, where restarting the guest costs the whole come-up (proot, Mir
     * on llvmpipe, Lomiri) - measured in tens of seconds. So a rotation is attempted that way
     * first, and the restart is kept only as the fallback for a compositor that does not
     * follow it.
     */
    private static final int KEY_ROTATE = 106;
    /** Mir modifier bits the bridge presses around the key (see termub-mir-bridge.c). */
    private static final int MOD_CTRL = 1;
    private static final int MOD_ALT = 2;
    /**
     * How long the compositor gets to apply the live output resize before the desktop is
     * restarted. A session with several open windows can take a couple of seconds under
     * llvmpipe to relayout and acknowledge the new output size; restarting at 1.5s dropped
     * those windows even though the live resize was still making progress. A healthy
     * session is still detected as soon as the first frame at the new size arrives.
     */
    private static final long FAST_ROTATION_TIMEOUT_MS = 5000L;
    /** A rotation handed to the compositor whose new shape has not been seen yet. */
    private boolean mFastRotationPending;
    private long mFastRotationStartedAt;
    private int mFastRotationTargetWidth;
    private int mFastRotationTargetHeight;
    private final Runnable mSessionWatchdog = this::checkSessionWatchdog;
    private boolean mSessionWatchdogPosted;

    /**
     * How long a running session may produce nothing at all (no bridge attached to the
     * framebuffer, no frame) before it is treated as failed and replaced.
     *
     * <p>Comfortably longer than a healthy come-up (measured at 35-45s on the device: proot, Mir
     * on llvmpipe, Lomiri, the bridge), so a slow start is never mistaken for a broken one.
     */
    private static final long SESSION_PRODUCTIVE_GRACE_MS = 90_000L;
    /** How many times a silent-but-alive session is replaced before it is left alone. */
    private static final int MAX_UNPRODUCTIVE_RESTARTS = 3;

    /** Geometry of the PTY the desktop session is started with (its output is not shown). */
    private static final int SESSION_PTY_COLUMNS = 100;
    private static final int SESSION_PTY_ROWS = 30;
    private static final int SESSION_PTY_CELL_WIDTH_PX = 8;
    private static final int SESSION_PTY_CELL_HEIGHT_PX = 16;

    /** When the current guest session was started, or 0 while none has been started. */
    private long mSessionStartedAtMs;
    /** Consecutive sessions that produced nothing and were replaced (see the watchdog). */
    private int mUnproductiveRestarts;
    /**
     * True while a session is being stopped and replaced. A restart is asynchronous (stopping the
     * guest means signalling processes, which must not happen on the main thread), and both the
     * layout listener and the watchdog ask for it, so the state has to be explicit.
     */
    private boolean mRestartInProgress;
    /** Set while the desktop overlay install has been requested and has not finished yet. */
    private boolean mOverlayInstallRequested;
    /**
     * True once the Termux bootstrap has finished installing (so {@code $PREFIX/bin/bash} and the
     * core packages exist). Nothing may start a desktop session before that: the session's host
     * entry point is launched through {@code bash}, and - worse - the overlay install that a
     * premature start triggers writes into {@code $PREFIX/bin}, recreating the prefix directory
     * while the bootstrap is still extracting into its staging directory. The bootstrap's final
     * staging-to-prefix rename then fails ("Moving termux prefix staging to prefix directory
     * failed") and the user is shown a bootstrap error, with bash left stranded in staging.
     */
    private boolean mRuntimeReady;
    /** True while a rebind of the Termux service is posted and has not run yet (see rebind doc). */
    private boolean mServiceRebindPosted;
    /** Delay before re-binding the service after it stops itself, so a rebind cannot spin. */
    private static final long SERVICE_REBIND_DELAY_MS = 500L;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        Logger.logDebug(LOG_TAG, "onCreate");
        super.onCreate(savedInstanceState);

        // Fresh launch starts with the sidebar hidden; only a system-recreated
        // activity (saved instance state) keeps its previous state.
        mSidebarVisible = savedInstanceState != null
            && savedInstanceState.getBoolean(STATE_SIDEBAR_VISIBLE, false);

        // Fullscreen is on by default on a fresh install. The helper navbar keeps its
        // existing initial (visible) behavior, while later toggles are remembered.
        SharedPreferences desktopPrefs = getSharedPreferences(DESKTOP_PREFS, Context.MODE_PRIVATE);
        boolean defaultFullscreen = desktopPrefs.getBoolean(PREF_FULLSCREEN, true);
        boolean defaultHelperNavbar = desktopPrefs.getBoolean(PREF_HELPER_NAVBAR_VISIBLE, true);
        if (savedInstanceState != null) {
            mFullscreenMode = savedInstanceState.getBoolean(STATE_FULLSCREEN, defaultFullscreen);
            mHelperNavbarVisible = savedInstanceState.getBoolean(STATE_HELPER_NAVBAR_VISIBLE, defaultHelperNavbar);
        } else {
            mFullscreenMode = defaultFullscreen;
            mHelperNavbarVisible = defaultHelperNavbar;
        }

        mProperties = TermuxAppSharedProperties.getProperties();
        mProperties.loadTermuxPropertiesFromDisk();

        mPreferences = TermuxAppSharedPreferences.build(this, true);
        if (mPreferences == null) {
            mIsInvalidState = true;
            finish();
            return;
        }

        // Immersive mode is driven by WindowInsetsControllerCompat (see applySystemBars())
        // rather than deprecated fullscreen window flags; the navigation bar is left alone.
        configureEdgeToEdgeWindow();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        setContentView(R.layout.activity_lomiri_desktop);

        // Report the real Android GPU renderer/EGL/Vulkan capabilities once per
        // SDK/device, off the main thread so it never delays the session starting.
        try {
            GpuProbe.probeAsync(this);
        } catch (Throwable t) {
            Log.w(LOG_TAG, "Android GPU probe failed", t);
        }

        mDefaultExtraKeysRowHeightPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
            DEFAULT_EXTRA_KEYS_ROW_DP, getResources().getDisplayMetrics());

        int maxWidth = 1920;
        int maxHeight = 1200;
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            // The framebuffer mapping is sized to fit the largest frame the guest can produce in
            // either orientation of the screen. The guest renders at a capped size (long edge at
            // most DESKTOP_MAX_EDGE, about 400x800 portrait and 800x400 landscape) and the Android
            // view scales it up, so the mapping only needs to cover that area in either
            // orientation; the max*min device resolution is a safe ceiling and fits with room to
            // spare.
            maxWidth = Math.max(metrics.widthPixels, metrics.heightPixels);
            maxHeight = Math.min(metrics.widthPixels, metrics.heightPixels);
        }

        try {
            File runtimeDir = LomiriDesktopDisplay.runtimeDir(getFilesDir());
            mDisplay = new LomiriDesktopDisplay(runtimeDir, roundUpTo(maxWidth, 16), roundUpTo(maxHeight, 16));
            mDisplay.open();
            mDisplay.startInputServer();
        } catch (IOException e) {
            Log.e(LOG_TAG, "Failed to initialise desktop display bridge", e);
            Logger.showToast(this, "TermUB desktop: display bridge failed: " + e.getMessage(), true);
            mIsInvalidState = true;
            finish();
            return;
        }

        mDesktopSurface = findViewById(R.id.lomiri_desktop_surface);
        mDesktopSurface.setDisplay(mDisplay);
        mDesktopSurface.setExtraKeyModifierReader(this::readExtraKeyModifier);
        // The guest publishes whether the focused application has an active text input
        // (terminal, text field). Show the Android soft keyboard only then; hiding it when
        // focus moves to the wallpaper, launcher, an icon or a non-text control keeps it from
        // staying open over unrelated desktop applications.
        mDesktopSurface.setSoftKeyboardRequester(textInputActive -> {
            if (textInputActive) {
                showSoftKeyboard();
            } else {
                hideSoftKeyboard();
            }
        });
        // GPU presentation: upload frames from the shared mapping into a GLES texture and
        // draw/scale them on the device GPU. The old Bitmap/Canvas path stays as the fallback
        // if EGL cannot be initialised on this surface.
        TextureView glSurface = findViewById(R.id.lomiri_desktop_gl_surface);
        if (glSurface != null) {
            mDesktopSurface.setGpuPresentation(true);
            mGpuPresenter = new GpuDesktopPresenter(this, glSurface, mDisplay,
                new GpuDesktopPresenter.Listener() {
                    @Override
                    public void onGlReady(@NonNull String renderer) {
                        Log.i(LOG_TAG, "Desktop presentation: OpenGL ES via " + renderer);
                        if (mDesktopSurface != null) {
                            mDesktopSurface.setGpuFrameState(false,
                                mDisplay != null && mDisplay.isNewSessionPending());
                        }
                    }

                    @Override
                    public void onGlUnavailable(@NonNull String reason) {
                        Log.w(LOG_TAG, "Desktop GPU presenter unavailable: " + reason
                            + "; using the Canvas fallback");
                        if (mDesktopSurface != null) {
                            mDesktopSurface.setGpuPresentation(false);
                            mDesktopSurface.setGpuFrameState(false, false);
                        }
                    }

                    @Override
                    public void onGlStateChanged(boolean frameShown, boolean sessionPending) {
                        if (mDesktopSurface != null) {
                            mDesktopSurface.setGpuFrameState(frameShown, sessionPending);
                        }
                    }
                });
            mDesktopSurface.setGpuWake(mGpuPresenter::wake);
        }
        mDesktopSurface.requestFocus();

        // The guest renders at exactly the size of this view, and a rotation changes it. The
        // configuration callback is delivered *before* the new layout, so reading the view size
        // there used to read the old one (or nothing at all, when the view had not been laid out
        // yet) and the desktop was never restarted: the running guest kept publishing a
        // portrait-shaped frame that was then letterboxed into a landscape window, i.e. a desktop
        // occupying a strip in the middle of the screen. Watching the view's own layout makes the
        // size itself the trigger, whatever caused it.
        mDesktopSurface.addOnLayoutChangeListener((v, left, top, right, bottom,
                                                   oldLeft, oldTop, oldRight, oldBottom) -> {
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)
                // The view's size just changed (a rotation, an inset change, ...) and the
                // layout is already done, so the new size is real. Check immediately rather
                // than waiting for a timer: the desktop restart is posted to a background
                // thread, so this stays on the main thread.
                syncSessionToSurface();
        });

        mLandscape = getResources().getConfiguration().orientation
            == Configuration.ORIENTATION_LANDSCAPE;
        setUpMiniKeyboard();

        mContentRoot = findViewById(R.id.lomiri_desktop_content);
        mHelperNavbar = findViewById(R.id.lomiri_desktop_top_bar);
        updateHelperNavbarVisibility();

        // The minikeyboard is only shown while Android's IME is visible; when the keyboard
        // closes it takes no permanent space from the desktop. Because the window draws
        // edge-to-edge (setDecorFitsSystemWindows(false)), the system no longer pads the
        // content automatically: this listener applies the status bar, cutout, navigation
        // bar and IME insets to the inner content (helper navbar + surface + mini-keyboard)
        // so the desktop shrinks above the keyboard and fits between the system bars when
        // fullscreen is off, and expands into the top area when it is on.
        View root = findViewById(R.id.activity_termux_root_view);
        if (root != null) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                WindowInsetsCompat compat = WindowInsetsCompat.toWindowInsetsCompat(insets);
                mLastInsets = compat;
                boolean imeVisible = compat.isVisible(WindowInsetsCompat.Type.ime());
                setMiniKeyboardImeVisible(imeVisible);
                applyContentInsets(compat);
                return WindowInsetsCompat.CONSUMED.toWindowInsets();
            });
        }

        // Shared clipboard: the guest helper connects to this bridge's abstract socket and
        // exchanges framed UTF-8 text. Android's clipboard is read only in the foreground.
        mClipboardManager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        mClipboardBridge = new DesktopClipboardBridge();
        mClipboardBridge.setListener(text -> {
            if (mClipboardResumed) {
                applyDesktopClipboardToAndroid(text);
            } else {
                mPendingDesktopClipboardText = text;
                mHasPendingDesktopClipboardText = true;
            }
        });
        // A restarted guest helper starts with no selection: re-sync Android's current
        // clipboard to it (when resumed now, or on the next resume) instead of leaving the
        // desktop clipboard empty until Android's clipboard changes again.
        mClipboardBridge.setOnClientConnected(() -> {
            mHasLastAndroidClipboardText = false;
            if (mClipboardResumed) syncAndroidClipboardToDesktop(false);
        });
        mClipboardBridge.start();

        findViewById(R.id.lomiri_desktop_terminal_button).setOnClickListener(v -> openTerminal());

        mSidebarButton = findViewById(R.id.lomiri_desktop_sidebar_button);
        if (mSidebarButton != null) {
            mSidebarButton.setOnClickListener(v -> toggleSidebar());
            updateSidebarButton();
        }
        writeSidebarState();
        publishTopbarState();

        Intent serviceIntent = new Intent(this, TermuxService.class);
        startService(serviceIntent);
        if (!bindService(serviceIntent, this, 0)) {
            Log.e(LOG_TAG, "bindService() failed");
            mIsInvalidState = true;
            finish();
        }
    }

    private static int roundUpTo(int value, int multiple) {
        return ((value + multiple - 1) / multiple) * multiple;
    }

    /**
     * Inflate the existing mini-keyboard (its layout and widget are unchanged) and size
     * it exactly like {@link TermuxActivity} sizes the terminal toolbar.
     */
    private void setUpMiniKeyboard() {
        FrameLayout container = findViewById(R.id.lomiri_desktop_keyboard_container);
        mKeyboardContainer = container;
        mExtraKeysView = findViewById(R.id.terminal_toolbar_extra_keys);
        if (mExtraKeysView == null || container == null) return;

        ExtraKeysInfo extraKeysInfo = buildExtraKeysInfo();
        if (extraKeysInfo == null) {
            container.setVisibility(View.GONE);
            return;
        }

        LomiriDesktopExtraKeys client = new LomiriDesktopExtraKeys(mDisplay, new LomiriDesktopExtraKeys.SpecialKeyHandler() {
            @Override
            public void onToggleSoftKeyboard() {
                InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm == null || mDesktopSurface == null) return;
                if (mSoftKeyboardVisible) {
                    imm.hideSoftInputFromWindow(mDesktopSurface.getWindowToken(), 0);
                    mSoftKeyboardVisible = false;
                } else {
                    showSoftKeyboard();
                }
            }

            @Override
            public void onPasteFromClipboard() {
                // Paste through the guest's own Ctrl+V so the application reads the
                // synchronized Wayland selection (Unicode, multiline, large text) instead
                // of injecting characters that an app may treat as typing.
                int evdev = DesktopKeyMap.toEvdev(KeyEvent.KEYCODE_V);
                if (evdev > 0) {
                    mDisplay.sendKey(true, evdev, LomiriDesktopExtraKeys.MOD_CTRL);
                    mDisplay.sendKey(false, evdev, LomiriDesktopExtraKeys.MOD_CTRL);
                }
            }
        }, this::readExtraKeyModifier);

        mExtraKeysView.setExtraKeysViewClient(client);
        mExtraKeysView.setButtonTextAllCaps(mProperties.shouldExtraKeysTextBeAllCaps());
        mExtraKeysView.reload(extraKeysInfo, mDefaultExtraKeysRowHeightPx);

        ViewGroup.LayoutParams params = container.getLayoutParams();
        params.height = Math.round(mDefaultExtraKeysRowHeightPx * extraKeysInfo.getMatrix().length);
        container.setLayoutParams(params);
        container.setVisibility(mSoftKeyboardVisible ? View.VISIBLE : View.GONE);
    }

    /** Show the reused Termux minikeyboard only while the Android IME is on screen. */
    private void setMiniKeyboardImeVisible(boolean visible) {
        mSoftKeyboardVisible = visible;
        if (mKeyboardContainer == null || mKeyboardContainer.getVisibility()
                == (visible ? View.VISIBLE : View.GONE)) {
            return;
        }
        mKeyboardContainer.setVisibility(visible ? View.VISIBLE : View.GONE);
        Log.i(LOG_TAG, "Android IME " + (visible ? "visible: minikeyboard shown"
            : "hidden: minikeyboard hidden"));
    }

    /** Read Android's current clipboard as text, or null when there is no clip at all. */
    @Nullable
    private String readAndroidClipboardText() {
        if (mClipboardManager == null || !mClipboardManager.hasPrimaryClip()) return null;
        ClipData clip = mClipboardManager.getPrimaryClip();
        if (clip == null) return null;
        if (clip.getItemCount() == 0) return "";
        ClipData.Item item = clip.getItemAt(0);
        CharSequence text = item.getText();
        if (text == null) text = item.coerceToText(this);
        return text == null ? "" : text.toString();
    }

    /** Push an Android clipboard change to the desktop, suppressing unchanged values. */
    private void syncAndroidClipboardToDesktop(boolean fromClipboardChange) {
        if (mClipboardBridge == null || !mClipboardResumed) return;
        String text = readAndroidClipboardText();
        if (text == null) {
            // A cleared clipboard only matters when it was a change event; an app that
            // has never copied anything yet must not erase the desktop selection on resume.
            if (!fromClipboardChange) return;
            text = "";
        }
        if (mHasLastAndroidClipboardText && text.equals(mLastAndroidClipboardText)) return;
        mLastAndroidClipboardText = text;
        mHasLastAndroidClipboardText = true;
        mClipboardBridge.sendText(text);
    }

    /** Apply text copied in the desktop to Android's clipboard without echoing it back. */
    private void applyDesktopClipboardToAndroid(String text) {
        if (mClipboardManager == null) return;
        String safe = text == null ? "" : text;
        String current = readAndroidClipboardText();
        if (current != null && current.equals(safe)) {
            mLastAndroidClipboardText = safe;
            mHasLastAndroidClipboardText = true;
            return;
        }
        boolean hadLast = mHasLastAndroidClipboardText;
        String previousLast = mLastAndroidClipboardText;
        mLastAndroidClipboardText = safe;
        mHasLastAndroidClipboardText = true;
        try {
            mClipboardManager.setPrimaryClip(ClipData.newPlainText("TermUB", safe));
            Log.i(LOG_TAG, "Desktop clipboard applied to Android ("
                + safe.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + " bytes)");
        } catch (Exception e) {
            // Android rejected the value (for example TransactionTooLargeException above
            // the ClipboardManager binder limit). The clipboard still holds the previous
            // text, so restore the cache to match it instead of suppressing the next sync.
            mHasLastAndroidClipboardText = hadLast;
            mLastAndroidClipboardText = previousLast;
            Log.w(LOG_TAG, "Could not update Android clipboard", e);
        }
    }

    /** Show the Android soft keyboard and keep the desktop view focused so IME text reaches it. */
    private void showSoftKeyboard() {
        if (mDesktopSurface == null) return;
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm == null) return;
        mDesktopSurface.requestFocus();
        if (!imm.showSoftInput(mDesktopSurface, InputMethodManager.SHOW_IMPLICIT)) {
            imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
        }
        mSoftKeyboardVisible = true;
    }

    /** Hide the Android soft keyboard when desktop focus moves away from a text input. */
    private void hideSoftKeyboard() {
        if (mDesktopSurface == null || !mSoftKeyboardVisible) return;
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(mDesktopSurface.getWindowToken(), 0);
        }
        mSoftKeyboardVisible = false;
    }

    /**
     * Watch the guest's text-input focus state so the keyboard closes whenever the focused
     * desktop app deactivates its text input (closing a terminal, switching to a non-text app,
     * focusing a non-text control). Activation itself is driven by taps (see
     * {@link LomiriDesktopView}), so merely opening an app from its icon never pops the keyboard.
     */
    @Nullable
    private FileObserver mRuntimeObserver;
    private final Runnable mTopbarActionRunnable = this::handleTopbarActionFile;

    private void startRuntimeObserver() {
        if (mRuntimeObserver != null) return;
        File runtimeDir = LomiriDesktopDisplay.runtimeDir(getFilesDir());
        if (!runtimeDir.isDirectory()) return;
        // Ignore a stale action from a previous run; the guest only writes new
        // top-bar actions while this activity is in the foreground.
        File staleAction = new File(runtimeDir, TOPBAR_ACTION_FILE);
        if (staleAction.exists() && !staleAction.delete()) {
            Log.w(LOG_TAG, "Could not clear stale topbar action file " + staleAction);
        }
        mRuntimeObserver = new FileObserver(runtimeDir.getAbsolutePath(),
            FileObserver.CREATE | FileObserver.MODIFY
                | FileObserver.CLOSE_WRITE | FileObserver.MOVED_TO) {
            @Override
            public void onEvent(int event, @Nullable String path) {
                if (path == null || "text-input".equals(path)) {
                    runOnUiThread(() -> {
                        if (mDisplay != null && !mDisplay.isTextInputActive()) hideSoftKeyboard();
                    });
                    return;
                }
                if (TOPBAR_ACTION_FILE.equals(path)) {
                    runOnUiThread(() -> {
                        if (mRuntimeObserver == null) return;
                        mSurfaceHandler.removeCallbacks(mTopbarActionRunnable);
                        mSurfaceHandler.postDelayed(mTopbarActionRunnable, 50L);
                    });
                }
            }
        };
        mRuntimeObserver.startWatching();
    }

    private void stopRuntimeObserver() {
        if (mRuntimeObserver != null) {
            mRuntimeObserver.stopWatching();
            mRuntimeObserver = null;
        }
        mSurfaceHandler.removeCallbacks(mTopbarActionRunnable);
    }

    /** Toggle the guest launcher/sidebar and publish the state to the running desktop. */
    private void toggleSidebar() {
        mSidebarVisible = !mSidebarVisible;
        updateSidebarButton();
        writeSidebarState();
        Log.i(LOG_TAG, "Sidebar toggled " + (mSidebarVisible ? "visible" : "hidden"));
    }

    private void updateSidebarButton() {
        if (mSidebarButton == null) return;
        mSidebarButton.setAlpha(mSidebarVisible ? 1f : 0.55f);
        mSidebarButton.setSelected(mSidebarVisible);
        mSidebarButton.setContentDescription(getString(mSidebarVisible
            ? R.string.action_hide_sidebar : R.string.action_show_sidebar));
    }

    /**
     * Publish the sidebar state to /run/termub/sidebar-visible. The guest's
     * termub-fake-systemd watches it and updates com.lomiri.Shell autohide-launcher,
     * and a newly started session reads it (together with TERMUB_SIDEBAR_VISIBLE)
     * before Lomiri starts. Written via a temporary file and rename so the guest
     * never observes a partially written value.
     */
    private void writeSidebarState() {
        File runtimeDir = LomiriDesktopDisplay.runtimeDir(getFilesDir());
        if (!runtimeDir.isDirectory() && !runtimeDir.mkdirs()) {
            Log.w(LOG_TAG, "Cannot create desktop runtime directory " + runtimeDir);
            return;
        }
        File tmp = new File(runtimeDir, SIDEBAR_STATE_FILE + ".tmp");
        File dst = new File(runtimeDir, SIDEBAR_STATE_FILE);
        byte[] value = (mSidebarVisible ? "1\n" : "0\n").getBytes(StandardCharsets.US_ASCII);
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(value);
                out.flush();
            }
            if (!tmp.renameTo(dst)) {
                if (dst.exists() && !dst.delete()) {
                    Log.w(LOG_TAG, "Could not replace sidebar state file " + dst);
                }
                if (!tmp.renameTo(dst)) {
                    Log.w(LOG_TAG, "Could not publish sidebar state to " + dst);
                }
            }
            if (mDisplay != null) mDisplay.wakeFrameCapture();
        } catch (IOException e) {
            Log.w(LOG_TAG, "Could not write sidebar state file", e);
        }
    }

    /** Draw edge-to-edge (behind system bars and into the cutout area) and set transient bar behavior. */
    private void configureEdgeToEdgeWindow() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        if (Build.VERSION.SDK_INT >= 30) {
            attrs.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= 28) {
            attrs.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        getWindow().setAttributes(attrs);
        WindowInsetsControllerCompat controller =
            WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setSystemBarsBehavior(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    /** Apply the chosen immersive state to the Android status bar, never the navigation bar. */
    private void applySystemBars() {
        if (getWindow() == null) return;
        WindowInsetsControllerCompat controller =
            WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setSystemBarsBehavior(
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        if (mFullscreenMode) {
            controller.hide(WindowInsetsCompat.Type.statusBars());
        } else {
            controller.show(WindowInsetsCompat.Type.statusBars());
        }
    }

    /** Apply the host fullscreen preference (idempotent; also persisted for recreation). */
    private void setFullscreenMode(boolean enabled) {
        if (mFullscreenMode == enabled) return;
        mFullscreenMode = enabled;
        getSharedPreferences(DESKTOP_PREFS, MODE_PRIVATE).edit()
            .putBoolean(PREF_FULLSCREEN, mFullscreenMode).apply();
        applySystemBars();
        if (mLastInsets != null) applyContentInsets(mLastInsets);
        publishTopbarState();
        Log.i(LOG_TAG, "Fullscreen " + (mFullscreenMode ? "enabled" : "disabled"));
    }

    /** Apply the helper-navbar visibility preference (idempotent). */
    private void setHelperNavbarVisible(boolean visible) {
        if (mHelperNavbarVisible == visible) return;
        mHelperNavbarVisible = visible;
        getSharedPreferences(DESKTOP_PREFS, MODE_PRIVATE).edit()
            .putBoolean(PREF_HELPER_NAVBAR_VISIBLE, mHelperNavbarVisible).apply();
        updateHelperNavbarVisibility();
        publishTopbarState();
        Log.i(LOG_TAG, "Helper navbar toggled " + (mHelperNavbarVisible ? "visible" : "hidden"));
    }

    private void updateHelperNavbarVisibility() {
        if (mHelperNavbar != null) {
            mHelperNavbar.setVisibility(mHelperNavbarVisible ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * Publish the host-owned toggles to the guest top bar at /run/termub/topbar-state.ini.
     * Written atomically (temp + rename) because the guest QML polls and syncs the file.
     */
    private void publishTopbarState() {
        String content = "[state]\n"
            + "fullscreen=" + (mFullscreenMode ? "true" : "false") + "\n"
            + "helper_navbar=" + (mHelperNavbarVisible ? "true" : "false") + "\n";
        writeRuntimeFile(TOPBAR_STATE_FILE, content);
    }

    /** Apply a desired-state action written by the guest top bar; idempotent for quick taps. */
    private void handleTopbarActionFile() {
        File runtimeDir = LomiriDesktopDisplay.runtimeDir(getFilesDir());
        File actionFile = new File(runtimeDir, TOPBAR_ACTION_FILE);
        if (!actionFile.isFile()) return;
        Boolean[] actions = readTopbarActions(actionFile);
        if (!actionFile.delete()) {
            Log.w(LOG_TAG, "Could not remove processed topbar action file " + actionFile);
        }
        if (actions[0] != null) setFullscreenMode(actions[0]);
        if (actions[1] != null) setHelperNavbarVisible(actions[1]);
        // Re-publish even for an unchanged/no-op action so a guest that missed an
        // update converges on the authoritative state.
        publishTopbarState();
    }

    @Nullable
    private static Boolean[] readTopbarActions(File file) {
        Boolean fullscreen = null;
        Boolean helperNavbar = null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String section = "";
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue;
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length() - 1).trim();
                    continue;
                }
                if (!"action".equalsIgnoreCase(section)) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim().toLowerCase(Locale.US);
                String value = line.substring(eq + 1).trim();
                if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                        || (value.startsWith("'") && value.endsWith("'")))) {
                    value = value.substring(1, value.length() - 1);
                }
                if ("fullscreen".equals(key)) {
                    fullscreen = parseIniBoolean(value);
                } else if ("helper_navbar".equals(key)) {
                    helperNavbar = parseIniBoolean(value);
                }
            }
        } catch (IOException e) {
            Log.w(LOG_TAG, "Could not read topbar action file", e);
        }
        return new Boolean[] { fullscreen, helperNavbar };
    }

    @Nullable
    private static Boolean parseIniBoolean(String raw) {
        if (raw == null) return null;
        String value = raw.trim().toLowerCase(Locale.US);
        if ("true".equals(value) || "1".equals(value) || "yes".equals(value) || "on".equals(value)) {
            return Boolean.TRUE;
        }
        if ("false".equals(value) || "0".equals(value) || "no".equals(value) || "off".equals(value)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private void writeRuntimeFile(String name, String content) {
        File runtimeDir = LomiriDesktopDisplay.runtimeDir(getFilesDir());
        if (!runtimeDir.isDirectory() && !runtimeDir.mkdirs()) {
            Log.w(LOG_TAG, "Cannot create desktop runtime directory " + runtimeDir);
            return;
        }
        File tmp = new File(runtimeDir, name + ".tmp");
        File dst = new File(runtimeDir, name);
        byte[] value = content.getBytes(StandardCharsets.UTF_8);
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(value);
                out.flush();
            }
            if (!tmp.renameTo(dst)) {
                if (dst.exists() && !dst.delete()) {
                    Log.w(LOG_TAG, "Could not replace runtime file " + dst);
                }
                if (!tmp.renameTo(dst)) {
                    Log.w(LOG_TAG, "Could not publish runtime file " + dst);
                }
            }
        } catch (IOException e) {
            Log.w(LOG_TAG, "Could not write runtime file " + name, e);
        }
    }

    /**
     * Apply system-bar, cutout and IME insets to the inner content. The root stays edge-to-edge;
     * the desktop surface and helper navbar stay out of the navigation bar/cutout sides, expand
     * into the status-bar strip when fullscreen is on, and shrink above the IME when the keyboard
     * is visible.
     */
    private void applyContentInsets(WindowInsetsCompat insets) {
        if (mContentRoot == null || insets == null) return;
        Insets nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
        Insets cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout());
        Insets status = insets.getInsets(WindowInsetsCompat.Type.statusBars());
        Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
        int top = mFullscreenMode ? 0 : Math.max(status.top, cutout.top);
        int left = Math.max(nav.left, cutout.left);
        int right = Math.max(nav.right, cutout.right);
        int bottom = Math.max(Math.max(nav.bottom, cutout.bottom), ime.bottom);
        if (mContentRoot.getPaddingLeft() != left || mContentRoot.getPaddingTop() != top
                || mContentRoot.getPaddingRight() != right || mContentRoot.getPaddingBottom() != bottom) {
            mContentRoot.setPadding(left, top, right, bottom);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_SIDEBAR_VISIBLE, mSidebarVisible);
        outState.putBoolean(STATE_FULLSCREEN, mFullscreenMode);
        outState.putBoolean(STATE_HELPER_NAVBAR_VISIBLE, mHelperNavbarVisible);
    }

    @Override
    protected void onResume() {
        super.onResume();
        startRuntimeObserver();
        applySystemBars();
        publishTopbarState();
        // Android's clipboard is only readable while the app is foreground (Android 10+).
        // Sync on resume and listen for changes only while resumed; no background polling.
        mClipboardResumed = true;
        if (mClipboardManager != null && !mClipboardListenerRegistered) {
            mClipboardManager.addPrimaryClipChangedListener(mClipboardListener);
            mClipboardListenerRegistered = true;
        }
        if (mHasPendingDesktopClipboardText) {
            String pending = mPendingDesktopClipboardText;
            mHasPendingDesktopClipboardText = false;
            mPendingDesktopClipboardText = null;
            applyDesktopClipboardToAndroid(pending);
        }
        syncAndroidClipboardToDesktop(false);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            // Re-assert the selected immersive state when the window gains focus (returning
            // from background or another activity). Transient system-bar reveals do not
            // cause a focus change, so this does not fight the swipe-to-reveal gesture.
            applySystemBars();
        }
        // onResume() frequently runs before this window has focus, and Android refuses
        // clipboard reads until the app actually has focus. Retry once focus arrives.
        if (hasFocus && mClipboardResumed) {
            syncAndroidClipboardToDesktop(false);
        }
    }

    @Override
    protected void onPause() {
        stopRuntimeObserver();
        mClipboardResumed = false;
        if (mClipboardManager != null && mClipboardListenerRegistered) {
            mClipboardManager.removePrimaryClipChangedListener(mClipboardListener);
            mClipboardListenerRegistered = false;
        }
        super.onPause();
    }

    /**
     * Landscape mini-keyboard row: exactly Tab, Ctrl, Alt, Left, Up, Down, Right, Esc in one row.
     * Portrait keeps the termux.properties layout (unchanged).
     */
    private static final String LANDSCAPE_EXTRA_KEYS =
        "[[\"TAB\",\"CTRL\",\"ALT\",\"LEFT\",\"UP\",\"DOWN\",\"RIGHT\",\"ESC\"]]";

    /** Build {@link ExtraKeysInfo} from termux.properties, mirroring the terminal's logic. */
    @Nullable
    private ExtraKeysInfo buildExtraKeysInfo() {
        try {
            String extraKeysStyle = (String) mProperties.getInternalPropertyValue(
                TermuxPropertyConstants.KEY_EXTRA_KEYS_STYLE, true);
            if (mLandscape) {
                return new ExtraKeysInfo(LANDSCAPE_EXTRA_KEYS, extraKeysStyle,
                    ExtraKeysConstants.CONTROL_CHARS_ALIASES);
            }
            String extraKeys = (String) mProperties.getInternalPropertyValue(TermuxPropertyConstants.KEY_EXTRA_KEYS, true);
            return new ExtraKeysInfo(extraKeys, extraKeysStyle, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
        } catch (JSONException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Could not build extra keys info", e);
            try {
                return new ExtraKeysInfo(TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS,
                    TermuxPropertyConstants.DEFAULT_IVALUE_EXTRA_KEYS_STYLE, ExtraKeysConstants.CONTROL_CHARS_ALIASES);
            } catch (JSONException e2) {
                return null;
            }
        }
    }

    @Override
    public void onServiceConnected(ComponentName componentName, IBinder service) {
        mTermuxService = ((TermuxService.LocalBinder) service).service;
        Log.i(LOG_TAG, "Termux service connected (sessionRequested=" + mSessionRequested
            + ", runtimeReady=" + mRuntimeReady + ")");
        if (mSessionRequested) {
            // This is a rebind after the service stopped itself (it does that whenever its session
            // list empties, e.g. while the desktop session is being replaced). Bring the desktop
            // straight back instead of returning: the runtime may not have finished installing the
            // first time, in which case that is re-driven, and otherwise a session check is kicked
            // so a session is started immediately rather than on the next 5s watchdog tick.
            if (!mRuntimeReady) {
                ensureRuntimeAndStartDesktop();
            } else {
                syncSessionToSurface();
            }
            scheduleSessionWatchdog();
            return;
        }
        mSessionRequested = true;
        ensureRuntimeAndStartDesktop();
        scheduleSessionWatchdog();
    }

    /** Re-check the desktop geometry soon, coalescing the callbacks a rotation produces. */
    /** Re-check the desktop geometry soon, coalescing the callbacks a rotation produces. */
    private void scheduleSurfaceCheck() {
        mSurfaceHandler.removeCallbacks(mSurfaceCheck);
        mSurfaceHandler.postDelayed(mSurfaceCheck, SURFACE_CHECK_DELAY_MS);
    }

    private void scheduleSessionWatchdog() {
        if (mSessionWatchdogPosted) return;
        mSessionWatchdogPosted = true;
        mSurfaceHandler.postDelayed(mSessionWatchdog, SESSION_WATCHDOG_INTERVAL_MS);
    }

    /**
     * The desktop session, but only while its shell is actually running.
     *
     * <p>A registered session whose process has already exited is not a desktop: it occupies the
     * shell name (so {@code createTermuxSession()} would refuse to start another) while producing
     * nothing at all. Anything that asks "is the desktop running?" has to ask this instead.
     */
    @Nullable
    private TermuxSession runningDesktopSession() {
        if (mTermuxService == null) return null;
        TermuxSession session = mTermuxService.getTermuxSessionForShellName(DESKTOP_SESSION_NAME);
        if (session == null || session.getTerminalSession() == null) return null;
        return session.getTerminalSession().isRunning() ? session : null;
    }

    /** The exit status of a session's shell, or -1 when it is not known (it may still be running). */
    private static int exitStatusOf(TermuxSession session) {
        try {
            return session.getTerminalSession().getExitStatus();
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Make sure a desktop session is actually running while one should be.
     *
     * <p>The session is normally started from the service connection and from the geometry check.
     * Both can be missed - the runtime install can finish after the service was connected, a start
     * can lose a race with a session that is still being torn down, the shell can exit immediately
     * - and the desktop then simply never appears: the view keeps counting the seconds since it
     * started, with nothing ever coming, until the user opens the terminal and something else kicks
     * the service. This watchdog is what makes the desktop come up on its own, and it is also what
     * makes a dead session recoverable rather than a permanent block.
     */
    private void checkSessionWatchdog() {
        mSessionWatchdogPosted = false;
        if (isFinishing() || mDisplay == null || mTermuxService == null) {
            // A disconnected service (TermuxService stops itself whenever its session list empties,
            // which happens transiently whenever the desktop session is replaced) used to end this
            // watchdog chain for good: this early-return did not re-post, so once the service went
            // away nothing ever asked for a session again and the desktop stayed blank until the
            // user tapped the terminal. Keep the chain alive while not finishing; it will start a
            // session as soon as {@link #onServiceConnected} rebinds the service.
            if (!isFinishing() && mDisplay != null) scheduleSessionWatchdog();
            return;
        }

        if (!mRuntimeReady) {
            // The bootstrap is still installing; there is nothing to watchdog yet.
            scheduleSessionWatchdog();
            return;
        }

        if (mRestartInProgress) {
            Log.i(LOG_TAG, "Waiting for the desktop restart in progress");
            scheduleSessionWatchdog();
            return;
        }

        TermuxSession registered = mTermuxService.getTermuxSessionForShellName(DESKTOP_SESSION_NAME);
        if (runningDesktopSession() == null) {
            if (registered != null && registered.getTerminalSession() != null) {
                Log.w(LOG_TAG, "The desktop session is registered but its shell is not running"
                    + " (pid " + registered.getTerminalSession().getPid() + ", exit status "
                    + exitStatusOf(registered) + "); replacing it");
                // The session's own output is the only place its failure is explained (a missing
                // interpreter, a missing binary, a script that exited early).
                String transcript = ShellUtils.getTerminalSessionTranscriptText(
                    registered.getTerminalSession(), true, true);
                if (transcript != null && !transcript.isEmpty())
                    Log.w(LOG_TAG, "Last output of the stopped desktop session:\n" + transcript);
            } else {
                Log.w(LOG_TAG, "No desktop session is running; starting one");
            }
            mSessionGeometryWidth = 0;
            mSessionGeometryHeight = 0;
            int[] geo = getDesktopGeometry();
            if (geo == null) {
                scheduleSurfaceCheck();
            } else {
                restartSession(roundUpTo(geo[0], 2), roundUpTo(geo[1], 2));
            }
            scheduleSessionWatchdog();
            return;
        }

        // A live rotation is already in flight: checkFastRotation owns its timeout and will
        // restart the session if the compositor does not honour it. The watchdog must not
        // preempt it in the few milliseconds before the new frame header is published.
        if (mFastRotationPending) {
            scheduleSessionWatchdog();
            return;
        }

        // Safety net for a rotation whose geometry never reached the restart path (the size
        // settle, a burst of configuration changes, a view that was resized twice): the
        // desktop must never keep rendering an output for the other orientation while the
        // surface is in this one. Checked every watchdog tick, so the worst case is 5s.
        if (!mRestartInProgress && mSessionGeometryWidth > 0) {
            int[] watchdogGeo = getDesktopGeometry();
            if (watchdogGeo != null) {
                int gw = roundUpTo(watchdogGeo[0], 2);
                int gh = roundUpTo(watchdogGeo[1], 2);
                boolean sessionPortrait = mSessionGeometryWidth <= mSessionGeometryHeight;
                if (sessionPortrait != (gw <= gh)) {
                    Log.w(LOG_TAG, "The desktop is still rendering " + mSessionGeometryWidth + "x"
                        + mSessionGeometryHeight + " for a " + gw + "x" + gh
                        + " surface; restarting it (watchdog)");
                    restartSession(gw, gh);
                    scheduleSessionWatchdog();
                    return;
                }
            }
        }

        // A session whose shell is alive can still be going nowhere: a guest that never even
        // attaches its bridge to the framebuffer is not "a desktop that is coming up", it is a
        // failure that would otherwise sit there counting. It is replaced, but only a few times -
        // past that the guest is simply not coming up and restarting it again only costs the
        // device.
        if (!mDisplay.isProducerReady()
                && System.currentTimeMillis() - mSessionStartedAtMs > SESSION_PRODUCTIVE_GRACE_MS) {
            if (mUnproductiveRestarts < MAX_UNPRODUCTIVE_RESTARTS) {
                mUnproductiveRestarts++;
                Log.w(LOG_TAG, "The desktop session has produced nothing for "
                    + (SESSION_PRODUCTIVE_GRACE_MS / 1000) + "s (no bridge attached to the "
                    + "framebuffer); restarting it (attempt " + mUnproductiveRestarts + " of "
                    + MAX_UNPRODUCTIVE_RESTARTS + ")");
                int[] geo = getDesktopGeometry();
                if (geo != null) restartSession(roundUpTo(geo[0], 2), roundUpTo(geo[1], 2));
            } else {
                Log.w(LOG_TAG, "The desktop session is still producing nothing after "
                    + MAX_UNPRODUCTIVE_RESTARTS + " restarts; leaving it alone");
            }
        }
        scheduleSessionWatchdog();
    }

    /**
     * Make sure the Termux bootstrap, the Ubuntu runtime and the Lomiri desktop
     * overlay are all present before launching the guest session.
     */
    private void ensureRuntimeAndStartDesktop() {
        long runtimeCheckStartedAt = System.currentTimeMillis();
        TermuxInstaller.setupBootstrapIfNeeded(this, () -> {
            if (isFinishing() || mTermuxService == null) return;

            File ubuntuRoot = new File(getFilesDir(), "ubuntu-root");
            boolean runtimeInstalled = new File(ubuntuRoot, "etc/os-release").isFile();
            Log.i(LOG_TAG, "Runtime state check finished after "
                + (System.currentTimeMillis() - runtimeCheckStartedAt) + "ms: rootfs=" + runtimeInstalled
                + " provisioned=" + TermuxInstaller.isDesktopProvisioned(ubuntuRoot)
                + " hostOverlayCurrent=" + TermuxInstaller.isDesktopHostOverlayCurrent(this)
                + " termUbAssets=" + TermuxInstaller.hasTermUBAssets(this)
                + " desktopAssets=" + TermuxInstaller.hasDesktopAssets(this));

            // The desktop may only start once BOTH the Termux bootstrap and the Ubuntu runtime
            // (rootfs) are in place. The first session's host script enters Ubuntu through proot, so
            // a session started while the 1.7 GB rootfs is still extracting immediately exits with
            // "Ubuntu rootfs not found". That exit empties the service's session list, which makes
            // TermuxService stop itself (see TermuxService.updateNotification -> requestStopService)
            // and take down the very connection this desktop needs to recover - it then never comes
            // up without the user tapping the terminal to rebind the service. This completion
            // callback runs only after whatever install the branches below kicked off has finished,
            // so it is the correct place to mark the runtime ready and allow the first start.
            Runnable installDesktop = () -> {
                if (!TermuxInstaller.isDesktopHostOverlayCurrent(LomiriDesktopActivity.this)
                        && TermuxInstaller.hasDesktopAssets(LomiriDesktopActivity.this)) {
                    TermuxInstaller.installDesktopRuntime(LomiriDesktopActivity.this, () -> {
                        mRuntimeReady = true;
                        Log.i(LOG_TAG, "Desktop runtime marked ready after "
                            + (System.currentTimeMillis() - runtimeCheckStartedAt) + "ms (overlay installed)");
                        syncSessionToSurface();
                    });
                } else {
                    mRuntimeReady = true;
                    Log.i(LOG_TAG, "Desktop runtime marked ready after "
                        + (System.currentTimeMillis() - runtimeCheckStartedAt) + "ms");
                    syncSessionToSurface();
                }
            };

            if (!runtimeInstalled && TermuxInstaller.hasTermUBAssets(this)) {
                TermuxInstaller.installTermUBRuntime(this, installDesktop);
            } else if (!TermuxInstaller.isDesktopProvisioned(ubuntuRoot)
                    && TermuxInstaller.hasTermUBAssets(this)
                    && TermuxInstaller.hasDesktopAssets(this)) {
                // The installed rootfs came from an older desktop APK that shipped a rootfs
                // without the Lomiri/Mir payload (or its extraction was incomplete). Reinstall
                // the runtime so the bundled desktop-provisioned rootfs is unpacked; otherwise
                // the guest session aborts with "no Mir server binary found", because the
                // extraction step only runs when ubuntu-root is absent.
                TermuxInstaller.reinstallTermUBRuntime(this, installDesktop);
            } else if (!TermuxInstaller.isDesktopProvisioned(ubuntuRoot)) {
                // This APK has no Lomiri/Mir payload (it is the terminal-only build). Do not
                // wipe and re-extract the guest rootfs in an endless loop: show the reason and
                // leave the user's installed runtime intact.
                Log.e(LOG_TAG, "This APK does not include the Lomiri/Mir desktop payload; "
                    + "install the Lomiri desktop APK to use the desktop.");
                return;
            } else if (!TermuxInstaller.isDesktopHostOverlayCurrent(this) && TermuxInstaller.hasDesktopAssets(this)) {
                // The guest rootfs already carries the Lomiri/Mir payload (it was provisioned by a
                // previous desktop build), but the host-side overlay that enters Ubuntu and starts
                // the session ({@code $PREFIX/bin/termub-desktop}) is either missing or left over
                // from an earlier APK after an upgrade that did not wipe {@code files/}. Install
                // it from this APK's assets before starting the session: without it the session
                // cannot start at all (the file the app executes does not exist, which is the
                // "exec failed: No such file or directory" this used to fail with), and a stale
                // one means the current build's fixes never reach the device.
                TermuxInstaller.installDesktopRuntime(this, installDesktop);
            } else {
                installDesktop.run();
            }
        });
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        Logger.logWarn(LOG_TAG, "TermuxService disconnected; rebinding so the desktop can recover");
        mTermuxService = null;
        scheduleServiceRebind();
    }

    /**
     * Re-start and re-bind the Termux service after it stopped itself.
     *
     * <p>{@link TermuxService#updateNotification()} calls {@code stopSelf()} whenever the session
     * list is empty (and no wake lock is held), which happens every time the desktop session is
     * replaced or exits. The desktop activity is only a bound client of that service, so it has to
     * re-establish the connection itself; without this the connection stays dead, the watchdog
     * finds no service, and the desktop never comes back until the user taps the terminal.
     *
     * <p>The rebind is delayed slightly and guarded so it cannot spin: one attempt is posted at a
     * time, and a failed {@code bindService} retries on the next delay rather than immediately.
     */
    private void scheduleServiceRebind() {
        if (mServiceRebindPosted || isFinishing()) return;
        mServiceRebindPosted = true;
        mSurfaceHandler.postDelayed(() -> {
            mServiceRebindPosted = false;
            if (isFinishing() || mTermuxService != null) return;
            Logger.logInfo(LOG_TAG, "Rebinding to TermuxService");
            Intent intent = new Intent(this, TermuxService.class);
            // The service may already be gone (stopSelf), so it is started again first: a plain
            // bindService(flags=0) will not create a service that is no longer running.
            try {
                startService(intent);
            } catch (Exception e) {
                Log.w(LOG_TAG, "Could not restart TermuxService before rebinding", e);
            }
            if (!bindService(intent, this, 0)) {
                Log.e(LOG_TAG, "Rebind to TermuxService failed; retrying");
                scheduleServiceRebind();
            }
        }, SERVICE_REBIND_DELAY_MS);
    }

    /**
     * Make the guest session match the current desktop surface size.
     *
     * <p>The guest renders at exactly the size the surface had when it started (the Mir output size
     * is fixed when the compositor starts), so a size change that turns the surface from portrait
     * into landscape - or back - cannot be absorbed by scaling: the desktop is restarted at the new
     * size. A change *within* one orientation (the mini-keyboard's height, an inset) only changes
     * how the frame is letterboxed, because a restart costs the whole guest come-up.
     */
    private void syncSessionToSurface() {
        if (isFinishing() || mDisplay == null || mRestartInProgress) return;
        if (mTermuxService == null || !mRuntimeReady) {
            // Not yet possible (the service is still connecting, the bootstrap/rootfs check is
            // still running) - starting a session now would fail (no interpreter yet) and an
            // overlay install would recreate $PREFIX while the bootstrap extracts into staging.
            //
            // This used to be a dead return, which meant a cold process start lost both the
            // layout trigger and the service-connected trigger: the loading screen sat there until
            // the next 5s watchdog tick rescued it (measured: view and surface ready at ~0.5s,
            // session only started 5s later). Re-check on the next 100ms tick instead so the
            // session starts within a tick of becoming possible.
            String reason = (mTermuxService == null ? "the Termux service is not connected yet"
                                                    : "the runtime is not marked ready yet");
            if (!reason.equals(mSessionBlockReason)) {
                mSessionBlockReason = reason;
                Log.i(LOG_TAG, "Cannot start the desktop yet: " + reason + "; re-checking");
            }
            scheduleSurfaceCheck();
            return;
        }
        mSessionBlockReason = null;

        // A rotation that was handed to the compositor is resolved before anything else: it may
        // have changed the frame size, which the surface geometry check below would read as
        // "another rotation" and answer with a restart.
        if (mFastRotationPending) {
            checkFastRotation();
            return;
        }

        int[] geo = getDesktopGeometry();
        if (geo == null) {
            // Not laid out yet. Start at the geometry the desktop last ran at (when it is the
            // orientation the device is in now) instead of waiting for the first layout pass;
            // see PREF_GEOMETRY_WIDTH. A wrong guess only costs a restart on the next tick.
            int[] preferred = preferredGeometry();
            if (preferred != null && !mRestartInProgress && mSessionGeometryWidth == 0
                    && runningDesktopSession() == null) {
                Log.i(LOG_TAG, "Starting the desktop at the remembered geometry " + preferred[0]
                    + "x" + preferred[1] + " before the surface is laid out");
                startSession(preferred[0], preferred[1], true);
                return;
            }
            // Not laid out yet: the layout listener runs the check again when it is.
            scheduleSurfaceCheck();
            return;
        }
        int gw = roundUpTo(geo[0], 2);
        int gh = roundUpTo(geo[1], 2);
        if (!geometrySettled(gw, gh)) return;
        mGeometryDiagReason = null;

        TermuxSession session = runningDesktopSession();
        // An Activity can be recreated (or reopened) while the guest session is still alive:
        // TermuxService keeps the session, and the framebuffer header keeps the geometry. Adopt
        // that geometry instead of treating the session as not started - otherwise the check
        // below starts a second session and kills the running desktop.
        if (mSessionGeometryWidth == 0 && session != null) {
            int liveWidth = mDisplay.getFrameWidth();
            int liveHeight = mDisplay.getFrameHeight();
            if (liveWidth <= 0 || liveHeight <= 0) {
                liveWidth = mDisplay.getGeometryWidth();
                liveHeight = mDisplay.getGeometryHeight();
            }
            if (liveWidth > 0 && liveHeight > 0 && mDisplay.fitsGeometry(liveWidth, liveHeight)) {
                mSessionGeometryWidth = liveWidth;
                mSessionGeometryHeight = liveHeight;
                Log.i(LOG_TAG, "Reattached to the running desktop session (" + liveWidth + "x"
                    + liveHeight + ")");
            }
        }
        boolean started = mSessionGeometryWidth > 0;
        boolean sameOrientation = started
            && (mSessionGeometryWidth <= mSessionGeometryHeight) == (gw <= gh);

        if (sameOrientation) {
            if (gw == mSessionGeometryWidth && gh == mSessionGeometryHeight) {
                if (session == null) {
                    if (mRestartInProgress) return;
                    Log.w(LOG_TAG, "Desktop session is gone; starting a new one at " + gw + "x" + gh);
                    restartSession(gw, gh);
                }
                return;
            }
            if (session != null) {
                Log.i(LOG_TAG, "Desktop surface is now " + gw + "x" + gh + " while the guest renders at "
                    + mSessionGeometryWidth + "x" + mSessionGeometryHeight
                    + "; the frame is scaled into it (no restart for a same-orientation change)");
                return;
            }
        }

        if (!mDisplay.fitsGeometry(gw, gh)) {
            int fw = mDisplay.getGeometryWidth();
            int fh = mDisplay.getGeometryHeight();
            Log.w(LOG_TAG, "Desktop surface " + gw + "x" + gh + " does not fit the framebuffer ("
                + fw + "x" + fh + " is kept); the frame is scaled into it instead");
            if (session == null && fw > 0 && fh > 0) startSession(fw, fh, true);
            return;
        }

        if (started) {
            if (!mDisplay.hasInputClient()) {
                Log.w(LOG_TAG, "Desktop orientation changed (" + mSessionGeometryWidth + "x"
                    + mSessionGeometryHeight + " -> " + gw + "x" + gh
                    + ") with no input bridge connected; restarting desktop directly");
                restartSession(gw, gh);
                return;
            }
            Log.i(LOG_TAG, "Desktop orientation changed (" + mSessionGeometryWidth + "x"
                + mSessionGeometryHeight + " -> " + gw + "x" + gh
                + "); rotating the compositor output");
            // Fast path: the compositor turns its own output, the shell repaints at the new
            // shape and the guest keeps running. If that does not take, the session is
            // replaced instead (checkFastRotation). The frame that is already on screen stays
            // on screen - scaled into the new window - for the whole time either way.
            requestRotation(gw, gh);
        } else {
            Log.i(LOG_TAG, "Starting the desktop at " + gw + "x" + gh);
            startSession(gw, gh, true);
        }
    }

    /** Log a geometry wait once per distinct reason (the check runs every 100ms). */
    private void logGeometryNotUsable(String reason) {
        if (reason.equals(mGeometryDiagReason)) return;
        mGeometryDiagReason = reason;
        Log.i(LOG_TAG, "Desktop geometry not usable yet: " + reason);
    }

    /**
     * @return whether this surface size has been stable long enough to start a session for it.
     *         While it has not, a re-check is scheduled and the caller must do nothing.
     */
    private boolean geometrySettled(int width, int height) {
        long now = System.currentTimeMillis();
        if (width != mSettledWidth || height != mSettledHeight) {
            Log.i(LOG_TAG, "Desktop geometry candidate " + width + "x" + height
                + " (was " + mSettledWidth + "x" + mSettledHeight + ")");
            mSettledWidth = width;
            mSettledHeight = height;
            mSettledSince = now;
            scheduleSettleCheck();
            return false;
        }
        if (now - mSettledSince >= GEOMETRY_SETTLE_MS) return true;
        // Still waiting for the size to hold. Always schedule the wake-up from here: a
        // single guarded post used to be able to lose its callback (a burst of layout
        // changes posts once), after which a rotation waited forever for a check that
        // was never going to run - the desktop stayed at the old orientation.
        scheduleSettleCheck();
        return false;
    }

    /** Run another geometry check once the settle window has passed. Extra posts are harmless. */
    private void scheduleSettleCheck() {
        mSurfaceHandler.postDelayed(this::syncSessionToSurface, GEOMETRY_SETTLE_MS);
    }

    /**
     * Stop the running guest session and start a new one at this geometry, off the main thread.
     *
     * <p>Stopping the guest means running {@code pkill} for each of its process names and waiting
     * for the kernel to reap them; on the main thread that is a stall the system can turn into an
     * "application not responding" dialog, so it happens on its own thread and the new session is
     * started back on the main thread (the session registry is not thread safe).
     */
    private void restartSession(int gw, int gh) {
        if (mRestartInProgress) {
            Log.i(LOG_TAG, "A desktop restart is already in progress; not starting another");
            return;
        }
        mRestartInProgress = true;
        // Whatever rotation was being attempted, the session it applied to is going away.
        mFastRotationPending = false;
        // Hold the service across the whole swap: the session list is empty between the stop
        // below and the replacement being registered, and stopping the service in that window
        // kills the replacement as it starts (seen before as a "session is gone" second start
        // plus a service rebind on every rotation).
        TermuxService service = mTermuxService;
        if (service != null) service.holdSessionReplacement();
        stopDesktopSession();
        Thread thread = new Thread(() -> {
            killGuestProcesses();
            mSurfaceHandler.post(() -> {
                mRestartInProgress = false;
                boolean finishing = isFinishing();
                // The guest of the session that is being replaced has already been killed above.
                if (!finishing) startSession(gw, gh, false);
                if (service != null) service.releaseSessionReplacementHold();
            });
        }, "termub-desktop-restart");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Start the guest desktop session at this geometry.
     *
     * <p>The new session always gets a brand new framebuffer file
     * ({@link LomiriDesktopDisplay#beginNewSession}): a session that is being replaced may still
     * have a bridge running for a moment, and one that keeps publishing frames laid out with the
     * old geometry's row length would put them into the bytes the new geometry describes - a
     * desktop occupying part of the screen.
     *
     * @param cleanUpLeftoverGuest whether to kill guest processes from a previous run of the app
     *                             before starting. A desktop session that is registered with the
     *                             service owns its own guest, and killing it would stop a desktop the
     *                             user is looking at; a guest with no session behind it is a
     *                             leftover (the host script dies with the app, its proot and
     *                             compositor do not), and starting a second one on top of it means
     *                             two compositors, two bridges and two copies of the frame budget.
     */
    private void startSession(int gw, int gh, boolean cleanUpLeftoverGuest) {
        if (mTermuxService == null || mDisplay == null) return;
        if (!mRuntimeReady) {
            // Never start a session (or install the overlay) before the bootstrap has finished:
            // it would recreate $PREFIX while the bootstrap is still extracting into staging.
            Log.i(LOG_TAG, "Not starting the desktop session yet: the Termux bootstrap is still installing");
            return;
        }

        if (cleanUpLeftoverGuest
                && mTermuxService.getTermuxSessionForShellName(DESKTOP_SESSION_NAME) == null) {
            Log.i(LOG_TAG, "No desktop session is registered; clearing out any guest processes "
                + "left behind by a previous run before starting one");
            killGuestProcesses();
        }

        File script = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "termub-desktop");
        File interpreter = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH, "bash");
        if (!script.isFile() || !interpreter.isFile()) {
            Log.e(LOG_TAG, "Cannot start the desktop: " + script + " (" + script.isFile()
                + ") or " + interpreter + " (" + interpreter.isFile() + ") is missing");
            requestDesktopOverlayInstall();
            return;
        }

        if (!mDisplay.beginNewSession(gw, gh)) {
            Log.w(LOG_TAG, "Could not start a session at " + gw + "x" + gh
                + "; the previous desktop stays up");
            return;
        }
        // The next cold start may begin before the first layout pass has run.
        rememberGeometry(gw, gh);

        // createTermuxSession() refuses to start when a session already holds this shell name (even
        // one whose shell has already exited), and a session that is still being torn down would
        // then leave the desktop with nothing at all.
        TermuxSession stale = mTermuxService.getTermuxSessionForShellName(DESKTOP_SESSION_NAME);
        boolean heldForStale = false;
        if (stale != null) {
            Log.w(LOG_TAG, "A desktop session is still registered; stopping it before starting another");
            // Removing the old session empties the list for a moment; hold the service so it
            // does not stop itself - and thereby kill this very session - in that window.
            mTermuxService.holdSessionReplacement();
            heldForStale = true;
            mTermuxService.removeTermuxSession(stale.getTerminalSession());
        }

        // The host entry point is a shell script, and it is started through this app's own bash
        // rather than executed directly. The script's shebang is #!/bin/bash, which does not exist
        // on Android: the kernel cannot resolve it, and executing the script itself fails with
        // "exec failed: No such file or directory" (reproduced on the device). Passing the
        // interpreter explicitly cannot fail that way, whatever the shebang is.
        //
        // The guest renders at a fixed output size (the Mir output size is fixed when the compositor
        // starts), so the fastest path is to render as small as the desktop stays legible and let
        // the Android view scale it up on the cheap. Export the capped, aspect-preserving geometry
        // into the session (about 400x800 portrait, 800x400 landscape) instead of falling back to
        // the session script's built-in default.
        HashMap<String, String> hostEnv = new HashMap<>();
        hostEnv.put("TERMUB_DESKTOP_WIDTH", String.valueOf(gw));
        hostEnv.put("TERMUB_DESKTOP_HEIGHT", String.valueOf(gh));
        hostEnv.put("TERMUB_SIDEBAR_VISIBLE", mSidebarVisible ? "1" : "0");
        TermuxSession created = mTermuxService.createTermuxSession(interpreter.getAbsolutePath(),
            new String[]{script.getAbsolutePath()}, null,
            TermuxConstants.TERMUX_HOME_DIR_PATH, false, DESKTOP_SESSION_NAME, hostEnv);
        if (created == null) {
            Log.e(LOG_TAG, "The desktop session for " + gw + "x" + gh + " was not created");
            if (heldForStale) mTermuxService.releaseSessionReplacementHold();
            return;
        }

        int pid = startSessionProcess(created);
        if (pid <= 0) {
            Log.e(LOG_TAG, "The desktop session has no process (pid " + pid
                + "); its shell never started - removing the session so it can be retried");
            mTermuxService.removeTermuxSession(created.getTerminalSession());
            mSessionGeometryWidth = 0;
            mSessionGeometryHeight = 0;
            if (heldForStale) mTermuxService.releaseSessionReplacementHold();
            return;
        }

        mSessionGeometryWidth = gw;
        mSessionGeometryHeight = gh;
        mSessionStartedAtMs = System.currentTimeMillis();
        Log.i(LOG_TAG, "Desktop session started for " + gw + "x" + gh + " (pid " + pid + ")");
        if (heldForStale) mTermuxService.releaseSessionReplacementHold();
    }

    /**
     * Start the session's shell process and return its pid.
     *
     * <p>A Termux terminal session does not fork its process when the session object is created:
     * it forks when a {@code TerminalView} first sizes the pseudo-terminal, and its
     * {@code TerminalSession} reports such a session as running all the same. The desktop has no
     * terminal view anywhere, so without this the guest only ever started as a side effect of the
     * user opening the terminal - which is exactly the "the desktop counts the seconds until I tap
     * the terminal button" symptom, and why the watchdog used to see a session that was "running"
     * while nothing existed to run.
     */
    private int startSessionProcess(TermuxSession session) {
        try {
            session.getTerminalSession().updateSize(SESSION_PTY_COLUMNS, SESSION_PTY_ROWS,
                SESSION_PTY_CELL_WIDTH_PX, SESSION_PTY_CELL_HEIGHT_PX);
        } catch (Exception e) {
            Log.e(LOG_TAG, "Could not start the desktop session's process", e);
            return -1;
        }
        return session.getTerminalSession().getPid();
    }

    /**
     * Ask for the desktop overlay to be (re)installed from the APK assets when the host entry
     * point it lives in is missing. Only one request is outstanding at a time, and the install
     * completes by running the normal session check. */
    private void requestDesktopOverlayInstall() {
        if (mOverlayInstallRequested || !TermuxInstaller.hasDesktopAssets(this)) return;
        mOverlayInstallRequested = true;
        Log.w(LOG_TAG, "Installing the desktop overlay before starting a session");
        TermuxInstaller.installDesktopRuntime(this, () -> {
            mOverlayInstallRequested = false;
            syncSessionToSurface();
        });
    }

    /**
     * Forward hardware/Android key events (physical keyboards, remotes, adb input keyevent) into
     * the guest. Back is left to Android so the desktop can still be closed. Modifier keys are
     * skipped here: their state arrives as metaState on the key event they modify, which the
     * bridge applies around that key.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && mDisplay != null) {
            int action = event.getAction();
            int keyCode = event.getKeyCode();
            if ((action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP)
                    && keyCode != KeyEvent.KEYCODE_BACK
                    && !DesktopKeyMap.isModifierKey(keyCode)) {
                int evdev = DesktopKeyMap.toEvdev(keyCode);
                if (evdev > 0) {
                    int eventMods = DesktopKeyMap.modifiersFromMetaState(event.getMetaState());
                    if (DesktopKeyMap.needsShift(keyCode)) eventMods |= DesktopKeyMap.MOD_SHIFT;
                    int mods;
                    if (action == KeyEvent.ACTION_DOWN) {
                        mods = combineExtraKeyModifiers(eventMods);
                        // The mini-keyboard modifiers are consumed on key-down; remember the
                        // effective set so the matching key-up releases the same modifiers
                        // instead of leaving them stuck in the guest.
                        mPendingKeyMods.put(keyCode, mods);
                    } else {
                        int pending = mPendingKeyMods.get(keyCode, -1);
                        if (pending >= 0) mPendingKeyMods.delete(keyCode);
                        mods = pending >= 0 ? pending : eventMods;
                    }
                    mDisplay.sendKey(action == KeyEvent.ACTION_DOWN, evdev, mods);
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** Effective modifiers used for each key currently held down (see dispatchKeyEvent). */
    private final SparseIntArray mPendingKeyMods = new SparseIntArray();

    /** Read and consume a toggled mini-keyboard special button (one-shot unless locked). */
    private boolean readExtraKeyModifier(SpecialButton button) {
        if (mExtraKeysView == null) return false;
        Boolean state = mExtraKeysView.readSpecialButton(button, true);
        return state != null && state;
    }

    /** Add pending mini-keyboard modifiers not already present in the key event's own state. */
    private int combineExtraKeyModifiers(int mods) {
        if ((mods & DesktopKeyMap.MOD_CTRL) == 0 && readExtraKeyModifier(SpecialButton.CTRL)) {
            mods |= DesktopKeyMap.MOD_CTRL;
        }
        if ((mods & DesktopKeyMap.MOD_ALT) == 0 && readExtraKeyModifier(SpecialButton.ALT)) {
            mods |= DesktopKeyMap.MOD_ALT;
        }
        if ((mods & DesktopKeyMap.MOD_SHIFT) == 0 && readExtraKeyModifier(SpecialButton.SHIFT)) {
            mods |= DesktopKeyMap.MOD_SHIFT;
        }
        return mods;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Forward hardware volume/system keys to the guest where meaningful; leave the
        // Android back button to close the desktop.
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event);
        return super.onKeyDown(keyCode, event);
    }

    /**
     * Back sends TermUB to the background; it must not close the desktop session.
     *
     * <p>Finishing the Activity used to unbind the service and close the framebuffer mapping;
     * reopening the app then started a fresh guest session and lost every open window and
     * terminal. Keeping the Activity/task alive preserves the session and its processes, and
     * resuming the app simply reattaches the view to the still-running desktop.
     */
    @Override
    public void onBackPressed() {
        if (mDesktopSurface != null && mSoftKeyboardVisible) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(mDesktopSurface.getWindowToken(), 0);
                mSoftKeyboardVisible = false;
                return;
            }
        }
        Log.i(LOG_TAG, "Back pressed: moving TermUB to the background; the desktop session stays alive");
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        stopRuntimeObserver();
        if (mClipboardManager != null && mClipboardListenerRegistered) {
            mClipboardManager.removePrimaryClipChangedListener(mClipboardListener);
            mClipboardListenerRegistered = false;
        }
        if (mClipboardBridge != null) {
            mClipboardBridge.close();
            mClipboardBridge = null;
        }
        // No pending geometry check or watchdog may run against a display that is being closed.
        mSurfaceHandler.removeCallbacksAndMessages(null);
        if (mGpuPresenter != null) {
            mGpuPresenter.release();
            mGpuPresenter = null;
        }
        super.onDestroy();
        if (mDisplay != null) {
            mDisplay.close();
            mDisplay = null;
        }
        try {
            unbindService(this);
        } catch (Exception ignored) {
        }
    }

    /** Open the classic terminal UI instead of the desktop. */
    public void openTerminal() {
        Intent intent = new Intent(this, TermuxActivity.class);
        intent.putExtra(TermuxActivity.EXTRA_FORCE_TERMINAL, true);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(intent);
    }

    /**
     * The guest output size for the current desktop area.
     *
     * <p>The output has the <b>surface's</b> aspect ratio - the area between the top bar and the
     * mini-keyboard - so the frame fills it edge to edge in both dimensions; a screen-shaped
     * output letterboxed it. The height is the requested one for the orientation (600 px in
     * portrait, 300 px in landscape, i.e. the 300x600 / 600x300 pairs with the width adapted to
     * the area so nothing is cropped or bar-shaped either).
     *
     * <p>Measurements whose orientation contradicts the screen are ignored: the surface briefly
     * reports sizes like 1220x415 while the window is rotating, and a session started from one
     * of those never corrects itself, because a same-orientation size change is absorbed by
     * scaling rather than a restart.
     */
    @Nullable
    private int[] getDesktopGeometry() {
        if (mDesktopSurface == null) return null;
        int surfaceWidth = mDesktopSurface.getWidth();
        int surfaceHeight = mDesktopSurface.getHeight();
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            logGeometryNotUsable("surface " + surfaceWidth + "x" + surfaceHeight + " is not laid out");
            return null;
        }

        boolean screenPortrait = getResources().getConfiguration().orientation
            == Configuration.ORIENTATION_PORTRAIT;
        if (screenPortrait != (surfaceHeight > surfaceWidth)) {
            // The configuration and the view disagree for a moment during a rotation (the
            // activity is not recreated, so the two are updated by different traversals).
            // Staying here forever means a rotation that never restarts the desktop, so the
            // condition is logged (once per distinct value) instead of waiting silently.
            logGeometryNotUsable("surface " + surfaceWidth + "x" + surfaceHeight + " vs "
                + (screenPortrait ? "portrait" : "landscape") + " configuration");
            return null;
        }

        // Scale the whole surface down so its longest edge is DESKTOP_MAX_EDGE. Using the same
        // long-edge target in both orientations keeps the desktop DPI consistent across rotation
        // and gives the guest the surface's exact aspect ratio, so no frame is letterboxed or
        // stretched.
        int longEdge = Math.max(surfaceWidth, surfaceHeight);
        float scale = DESKTOP_MAX_EDGE / (float) longEdge;
        int gw = Math.round(surfaceWidth * scale);
        int gh = Math.round(surfaceHeight * scale);
        if (gw < 16) gw = 16;
        if (gh < 16) gh = 16;
        // Even sizes keep the stride and the aspect round; nothing in the pipeline needs 16.
        gw += gw & 1;
        gh += gh & 1;
        return new int[]{gw, gh};
    }

    /**
     * The desktop geometry this app last started a session at, or null when there is none for the
     * orientation the device is in right now.
     *
     * @see #PREF_GEOMETRY_WIDTH
     */
    @Nullable
    private int[] preferredGeometry() {
        SharedPreferences prefs = getSharedPreferences(DESKTOP_PREFS, Context.MODE_PRIVATE);
        int width = prefs.getInt(PREF_GEOMETRY_WIDTH, 0);
        int height = prefs.getInt(PREF_GEOMETRY_HEIGHT, 0);
        if (width <= 0 || height <= 0) return null;
        boolean screenPortrait = getResources().getConfiguration().orientation
            == Configuration.ORIENTATION_PORTRAIT;
        if (screenPortrait != (height > width)) return null;
        if (!mDisplay.fitsGeometry(width, height)) return null;
        return new int[]{roundUpTo(width, 2), roundUpTo(height, 2)};
    }

    /** Remember the geometry a session was started at, so the next start can skip the wait. */
    private void rememberGeometry(int gw, int gh) {
        if (gw <= 0 || gh <= 0) return;
        getSharedPreferences(DESKTOP_PREFS, Context.MODE_PRIVATE).edit()
            .putInt(PREF_GEOMETRY_WIDTH, gw)
            .putInt(PREF_GEOMETRY_HEIGHT, gh)
            .apply();
    }

    /**
     * Stop the desktop's Termux session (the host shell that owns the guest).
     *
     * <p>The session is removed from the service, which kills its shell: the guest itself is
     * stopped separately by {@link #killGuestProcesses()}.
     */
    private void stopDesktopSession() {
        if (mTermuxService == null) return;
        TermuxSession oldSession = mTermuxService.getTermuxSessionForShellName(DESKTOP_SESSION_NAME);
        if (oldSession != null) {
            mTermuxService.removeTermuxSession(oldSession.getTerminalSession());
        }
    }

    /**
     * Kill the guest processes of the desktop session: the proot that holds the guest, the
     * compositor, the shell, the shell's helpers and the display bridge.
     *
     * <p>Each pattern is passed to {@code pkill} as an argument instead of being run through a
     * shell. With {@code sh -c "pkill -f termub-mir-bridge; pkill -f lomiri; ..."} the command line
     * of the shell that runs pkill contains *every* one of the patterns, so pkill matched and
     * killed its own parent with the first pattern and none of the remaining kills ever ran
     * (reproduced on the device: the shell died with SIGTERM and the rest of the sequence was
     * lost). A guest that survives into the next session is what makes the second and third
     * rotation pile another compositor and another bridge on top of the running ones until the
     * desktop can no longer come up. Without the shell wrapper there is nothing to match, and a
     * pattern that matches nothing is not an error.
     *
     * <p>The proot is matched by this app's own prefix so that an unrelated Termux-based app's
     * proot (a different uid, which would only produce a "permission denied") is never in the
     * pattern's way.
     */
    private void killGuestProcesses() {
        // Each pattern is written as an ERE where one literal character is bracketed
        // ([p]root, [l]omiri, ...). Android's pkill matches its own command line, so a
        // pattern written literally makes pkill SIGKILL itself; the match is still
        // delivered, but it relies on the signals being sent before the self-signal.
        // The bracketed form matches the same processes and never matches itself.
        //
        // Combined into two pkill calls instead of seven: under proot every pkill walks
        // all of /proc through syscall trapping, and seven separate walks plus the
        // per-process waitFor measured ~3s on some rotations. Two combined calls cuts
        // that to two walks.
        String[] patterns = {
            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/[p]root|termub-mir-[b]ridge|termub-[d]esktop-session|termub-[d]esktop|mir_[d]emo_server",
            "[l]omiri|[b]ox64",
        };
        List<Process> kills = new ArrayList<>(patterns.length);
        for (String pattern : patterns) kills.add(spawnPkill(pattern));
        boolean killedSomething = false;
        for (int i = 0; i < patterns.length; i++)
            killedSomething |= waitForPkill(patterns[i], kills.get(i));
        if (!killedSomething) return; // Nothing to reap: a clean start must not wait at all.
        // Give the kernel a moment to reap them before the new session maps the same files and
        // binds the same sockets.
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private Process spawnPkill(String pattern) {
        try {
            return new ProcessBuilder("/system/bin/pkill", "-SIGKILL", "-f", pattern)
                .redirectErrorStream(true)
                .start();
        } catch (Exception e) {
            Log.w(LOG_TAG, "pkill -f " + pattern + " failed to start", e);
            return null;
        }
    }

    /** @return whether the pattern matched (and therefore killed) at least one process. */
    private boolean waitForPkill(String pattern, Process process) {
        if (process == null) return false;
        try {
            // pkill returns in milliseconds; the bound is only so that a wedged helper cannot hold
            // up a rotation forever.
            if (!process.waitFor(3, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                Log.w(LOG_TAG, "pkill -f " + pattern + " did not finish within 3s");
                return false;
            }
            int code = process.exitValue();
            // 0 = killed something, 1 = matched nothing (normal on a clean start).
            // 137/143 are seen when a signal chain reaches the helper itself while leftovers
            // are being torn down; the target is killed in every observed case, so they count
            // as a match and are not logged. Any other code is a real failure worth seeing.
            boolean matched = code == 0 || code == 137 || code == 143;
            if (!matched && code != 1) {
                Log.w(LOG_TAG, "pkill -f " + pattern + " exited with " + code);
            }
            return matched;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return false;
        }
    }

    /**
     * A configuration change (in particular a rotation) only means the desktop may have to be
     * restarted at a new size; the decision itself is made from the actual view size, after the
     * layout that follows this callback. A short delay here is only so that a burst of configuration
     * changes (a rotation on some devices, split-screen drag, ...) coalesces into one check.
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        Log.i(LOG_TAG, "Configuration changed: orientation " + newConfig.orientation
            + " " + newConfig.screenWidthDp + "x" + newConfig.screenHeightDp + "dp");
        // Landscape uses the one-row mini-keyboard; portrait keeps the existing two-row layout.
        boolean landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE;
        if (landscape != mLandscape) {
            mLandscape = landscape;
            setUpMiniKeyboard();
        }
        // Rotation can reset system-bar appearance; reapply the selected state. The new
        // cutout/IME insets are applied by the root insets listener when the layout settles.
        applySystemBars();
        scheduleSurfaceCheck();
    }
}
