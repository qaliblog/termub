package com.termux.app.desktop;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.util.AttributeSet;
import android.util.Log;
import android.util.SparseIntArray;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.termux.extrakeys.SpecialButton;

import java.util.ArrayList;
import java.util.List;

/**
 * Hosts the Lomiri desktop surface.
 *
 * <p>Presents frames produced by the Mir compositor (running inside the Ubuntu 26.04 LTS
 * guest) onto this Android surface, and forwards touch input back to the guest bridge.
 * The compositor keeps its own device-independent coordinate space (the shared
 * framebuffer), so pointer coordinates are translated from view space to frame space
 * before being sent.
 *
 * <p>This view is the "app surface" that Mir's output is delivered to. It does not use
 * VNC or any remote-desktop transport.
 *
 * <p>While no frame has arrived yet the view explains itself: bringing the guest up
 * takes a while (proot, Mir, Lomiri, first paint) and a desktop that never gets there
 * would otherwise just be a black screen. The producer publishes what it is doing in
 * the shared framebuffer header, so the surface can name the state and repeat the
 * producer's own last log lines.
 */
public final class LomiriDesktopView extends View {

    private static final String LOG_TAG = "LomiriDesktopView";

    /**
     * Target interval between presented frames. 1 ms targets the fastest possible fps; the
     * render loop only sleeps when a frame was presented, and even then only for the remainder
     * of the budget, so a slow frame does not additionally delay the next one.
     */
    private static final long FRAME_INTERVAL_MS = 1;
    /**
     * Poll interval while the guest is streaming.
     *
     * <p>A poll returns a frame only when the guest published a new one, so the loop normally
     * sees "nothing new" on the poll right after a frame was presented. Treating that as idle
     * (the old behaviour slept {@link #IDLE_INTERVAL_MS}) capped presentation at about 10 fps
     * while the guest was publishing 30 - measured on the device as
     * {@code queueBuffer: fps=9.5 max=116ms}. Polling at this interval keeps a new frame from
     * waiting more than a few milliseconds for the next look.
     */
    private static final long ACTIVE_POLL_MS = 4;
    /**
     * Poll interval for a streaming guest that has been idle for a while. The guest only
     * publishes frames on change (input or its own animations), and input wakes this loop
     * immediately (see {@link #wakeRenderLoop}), so while nothing is happening there is no
     * reason to wake up every 16 ms - that idle polling alone cost ~5% of a CPU core.
     */
    private static final long SLOW_POLL_MS = 100;
    /** Poll interval while no frame has ever arrived or the guest is not streaming. */
    private static final long IDLE_INTERVAL_MS = 100;
    /** How long after the last frame or input before the poll loop eases off. */
    private static final long ACTIVE_WINDOW_MS = 2000L;
    /** Delay before the view says anything about missing frames. */
    private static final float SPINNER_RADIUS_DP = 40f;
    private final Paint mSpinnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Diagnostics: the first few frames/notices and then every {@link #FRAME_LOG_EVERY}. */
    private static final int FRAME_LOG_EVERY = 300;
    /** How long a finger has to stay down for the release to become a right-click. */
    private static final long LONG_PRESS_MS = 400L;
    /** Movement below this (dp) is still a tap rather than a drag. */
    private static final float TAP_SLOP_DP = 6f;

    /**
     * Paint for drawing the guest frame into the view.
     *
     * <p>Filtering is on: the desktop is rendered at a smaller output size and scaled up to the
     * surface, and the scale is done by the GPU as part of the draw, so smooth filtering costs
     * nothing measurable while nearest-neighbour upscaling of small text is unreadable.
     */
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint mNoticePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBackdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    /** Render-thread private: the destination computed for the frame it is about to publish. */
    private final Rect mRenderRect = new Rect();
    /** UI-thread private: the destination the current frame is drawn into. */
    private final Rect mDrawRect = new Rect();
    private final RectF mMenuRect = new RectF();

    private LomiriDesktopDisplay mDisplay;
    private volatile Thread mRenderThread;

    /** The frame the UI thread draws: written by the render thread, read by {@link #onDraw}. */
    private final Object mFrameLock = new Object();
    /**
     * The guest's most recent frame, drawn straight into the destination rectangle.
     *
     * <p>It is deliberately <b>not</b> copied into a surface-sized scratch bitmap first. That copy
     * was a full software scale - and a full surface-sized texture upload - on every single frame,
     * and it is what made the desktop lag while the surface was being resized: the guest renders at
     * a few hundred pixels wide, the copy blew it up to the whole screen on the CPU, and the GPU
     * then uploaded and drew the blown-up copy. The display hands out a frame from a back buffer
     * that is not written again until the frame after it, so the UI thread can draw it directly
     * while the guest renders into the other one, and the scale is the GPU's job.
     */
    @Nullable
    private Bitmap mFrame;
    /** Size of {@link #mFrame}, published with it so a draw does not have to ask the bitmap. */
    private volatile int mFrameWidth;
    private volatile int mFrameHeight;
    /**
     * Scratch rectangle for input mapping.
     *
     * <p>The render thread and touch handling must never share one: they used to share a single
     * {@code mDestination} field, so the render thread overwrote it (twice per frame) while a finger
     * was being mapped through it, and the pointer landed at coordinates computed from a
     * half-updated rectangle. That is what made movement jumpy and clicks land on the wrong window.
     */
    private final Rect mInputRect = new Rect();

    /** When the surface started waiting for a restarted guest session, or 0. */
    private long mPendingSince;

    /**
     * Pointer-interaction mode selected from the floating control menu.
     *
     * <p>{@code touch}: a touch anywhere on the desktop surface moves the pointer to the
     * location touched (tap = left-click there, hold = right-click there).
     *
     * <p>{@code drag}: the whole desktop surface acts as a laptop touchpad - dragging moves the
     * pointer relative to where it was, and the floating circle can be dragged around on its own.
     */
    private enum PointerMode { TOUCH, DRAG }

    /** The current pointer interaction mode; touch is what a finger on a screen expects. */
    private PointerMode mPointerMode = PointerMode.TOUCH;

    /**
     * Callback used to tell the host Activity whether the focused desktop application has an
     * active text input (terminal or text field), so the Android soft keyboard opens only for
     * real text inputs. The guest publishes this state; see
     * {@link LomiriDesktopDisplay#isTextInputActive()}.
     */
    public interface SoftKeyboardRequester {
        void onTextInputFocusChanged(boolean textInputActive);
    }

    @Nullable
    private SoftKeyboardRequester mSoftKeyboardRequester;

    public void setSoftKeyboardRequester(@Nullable SoftKeyboardRequester requester) {
        mSoftKeyboardRequester = requester;
    }

    /** Reads and consumes toggled mini-keyboard modifiers (CTRL/ALT/SHIFT). */
    public interface ExtraKeyModifierReader {
        boolean read(SpecialButton button);
    }

    @Nullable
    private ExtraKeyModifierReader mExtraKeyModifierReader;

    public void setExtraKeyModifierReader(@Nullable ExtraKeyModifierReader reader) {
        mExtraKeyModifierReader = reader;
    }

    /** Effective modifiers used for each key currently held down (see forwardKeyToGuest). */
    private final SparseIntArray mPendingKeyMods = new SparseIntArray();

    /** Add any pending mini-keyboard modifier not already supplied by the key event itself. */
    private int combineExtraKeyModifiers(int mods) {
        ExtraKeyModifierReader reader = mExtraKeyModifierReader;
        if (reader == null) return mods;
        if ((mods & DesktopKeyMap.MOD_CTRL) == 0 && reader.read(SpecialButton.CTRL)) {
            mods |= DesktopKeyMap.MOD_CTRL;
        }
        if ((mods & DesktopKeyMap.MOD_ALT) == 0 && reader.read(SpecialButton.ALT)) {
            mods |= DesktopKeyMap.MOD_ALT;
        }
        if ((mods & DesktopKeyMap.MOD_SHIFT) == 0 && reader.read(SpecialButton.SHIFT)) {
            mods |= DesktopKeyMap.MOD_SHIFT;
        }
        return mods;
    }

    /** How long the guest gets to finish a focus change before its text-input state is read. */
    private static final long TEXT_INPUT_CHECK_DELAY_MS = 150L;
    @Nullable
    private LomiriDesktopDisplay mKeyboardCheckDisplay;
    private int mKeyboardCheckX;
    private int mKeyboardCheckY;
    private final Runnable mKeyboardCheck = () -> {
        LomiriDesktopDisplay display = mKeyboardCheckDisplay;
        if (display == null || mSoftKeyboardRequester == null) return;
        // Only open the keyboard when the focused application has an active text input AND
        // the tap landed inside that application's client area. A tap on the wallpaper,
        // launcher, panel or an icon never opens it, even while a background window still
        // has its text input focused.
        boolean show = display.isTextInputActive()
            && display.isPointInFocusedWindow(mKeyboardCheckX, mKeyboardCheckY);
        mSoftKeyboardRequester.onTextInputFocusChanged(show);
    };

    /**
     * Settings live in the app's SharedPreferences, not in the guest: the Ubuntu rootfs is
     * replaced wholesale when the runtime is reinstalled, and the pointer mode and desktop size
     * must survive that (and an APK update) instead of snapping back to the defaults.
     */
    private static final String DESKTOP_PREFS = "termub-desktop";
    private static final String PREF_POINTER_MODE = "pointer_mode";

    /** What the finger that is currently down is operating. */
    private static final int TARGET_NONE = 0;
    private static final int TARGET_DESKTOP = 1;
    private static final int TARGET_HANDLE = 2;
    private static final int TARGET_MENU = 3;

    /** The floating control handle: a white circle that opens the mode menu or can be dragged. */
    private static final float HANDLE_RADIUS_DP = 18f;
    private static final float MENU_GAP_DP = 8f;
    private static final float MENU_WIDTH_DP = 88f;
    private static final float MENU_ITEM_HEIGHT_DP = 34f;
    private static final float MENU_TEXT_DP = 12f;
    /** drag / touch - the menu is only about how a tap behaves. */
    private static final int MENU_ITEMS = 2;

    /** The handle's centre, in view coordinates. */
    private float mHandleX;
    private float mHandleY;
    private boolean mHandleVisible;

    /** Whether the handle's mini menu is showing. */
    private boolean mMenuVisible;

    private float mHandleRadiusPx;
    private float mMenuGapPx;
    private float mMenuWidthPx;
    private float mMenuItemHeightPx;
    private float mTapSlopPx;

    /** The point the current gesture started at, and the last point it passed through. */
    private float mDownX;
    private float mDownY;
    private float mLastX;
    private float mLastY;
    private long mDownTime;
    private int mTarget = TARGET_NONE;
    /** The handle was actually dragged, so releasing it must not toggle the menu. */
    private boolean mHandleDragged;
    /** The finger moved far enough to be a drag (suppresses the click on release). */
    private boolean mMoved;
    /** Menu item the finger went down on (0 = drag, 1 = touch, -1 = none). */
    private int mMenuDownItem = -1;

    /** Pointer position in frame pixels while in drag mode. */
    private int mPointerX;
    private int mPointerY;
    private boolean mPointerValid;
    private int mPointerFrameWidth;

    /** View-space position of the last injected pointer, for drawing the cursor. */
    private boolean mCursorValid;
    private float mCursorViewX;
    private float mCursorViewY;
    private int mPointerFrameHeight;

    /** Scratch for {@link #viewToFrame} so a move does not allocate. */
    private float mInjectedX;
    private float mInjectedY;

    /**
     * Sub-pixel remainder of a drag.
     *
     * <p>Drag deltas are view pixels scaled down into frame pixels, which on a high-density screen
     * is a fraction of a pixel per touch event. Rounding each event on its own threw that fraction
     * away every time, so a slow drag produced no motion at all and the pointer only jumped when
     * the finger moved quickly. Carrying the remainder makes slow movement smooth.
     */
    private float mDragRemainderX;
    private float mDragRemainderY;

    /** Paint used for the handle circle and menu. */
    private final Paint mHandlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMenuPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMenuTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Pre-allocated cursor path/paints so onDraw() never allocates per frame. */
    private final android.graphics.Path mCursorPath = new android.graphics.Path();
    private final Paint mCursorFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mCursorStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStagePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** Active button currently held down on the guest pointer (0 = none). */
    private int mHeldButton;
    /** Two-finger scroll tracking state. */
    private boolean mTwoFingerScroll;
    private float mScrollLastX;
    private float mScrollLastY;
    private float mScrollRemainderX;
    private float mScrollRemainderY;
    /** Last known mouse button mask from onGenericMotionEvent() / onTouchEvent() for physical mice. */
    private int mLastMouseButtons;

    /** True once a frame has reached the screen; the notice is only for the time before that. */
    private volatile boolean mFrameShown;
    /** True while the EGL/GLES presenter owns frame presentation behind this view. */
    private volatile boolean mGpuPresentation;
    /** True once the GPU presenter has put a frame on screen. */
    private volatile boolean mGpuFrameShown;
    /** Wakes the GPU presenter's poll loop when input is sent to the guest. */
    @Nullable
    private volatile Runnable mGpuWake;
    private final long mStartedAt = SystemClock.elapsedRealtime();

    private int mFramesPresented;
    private int mNextFrameLog;
    private int mNoticesLogged;
    private boolean mFirstPresentMilestoneLogged;
    private boolean mInteractiveMilestoneLogged;
    /** When a frame or input last happened, so the poll loop can tell active from idle. */
    private long mLastActivityAt = SystemClock.elapsedRealtime();
    /** Lock/flag used to wake the poll loop early when input is sent to the guest. */
    private final Object mPollLock = new Object();
    private boolean mPollWake;

    public LomiriDesktopView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mNoticePaint.setColor(Color.WHITE);
        mPaint.setColor(Color.BLACK);
        setBackgroundColor(Color.BLACK);
        setFocusable(true);
        setFocusableInTouchMode(true);

        mHandlePaint.setColor(Color.WHITE);
        mHandlePaint.setStyle(Paint.Style.FILL);
        mMenuPaint.setColor(0xE6000000);
        mMenuPaint.setStyle(Paint.Style.FILL);
        mMenuTextPaint.setColor(Color.WHITE);
        mMenuTextPaint.setAntiAlias(true);

        // Touch mode is permanent now (the mode-switching circle is disabled, see below).
        // The old persisted pointer mode is deliberately ignored so an install that had
        // selected drag mode before also comes back in touch mode.
        /*
        String savedMode = getContext().getSharedPreferences(DESKTOP_PREFS, Context.MODE_PRIVATE)
            .getString(PREF_POINTER_MODE, null);
        if ("drag".equals(savedMode)) mPointerMode = PointerMode.DRAG;
        else if ("touch".equals(savedMode)) mPointerMode = PointerMode.TOUCH;
        */
        mPointerMode = PointerMode.TOUCH;

        initHandleSizes();
    }

    public void setDisplay(LomiriDesktopDisplay display) {
        mDisplay = display;
        if (display != null) display.setInputListener(this::wakeRenderLoop);
    }

    /**
     * Switch between the EGL/GLES presenter (this view becomes a transparent touch/overlay
     * layer over the TextureView) and the original Bitmap/Canvas fallback.
     */
    public void setGpuPresentation(boolean active) {
        if (mGpuPresentation == active) return;
        mGpuPresentation = active;
        if (active) {
            mGpuFrameShown = false;
            setBackgroundColor(Color.TRANSPARENT);
        } else {
            setBackgroundColor(Color.BLACK);
            LomiriDesktopDisplay display = mDisplay;
            if (display != null) display.resetPresentationCursor();
        }
        wakeRenderLoop();
        invalidate();
    }

    public boolean isGpuPresentationActive() {
        return mGpuPresentation;
    }

    public void setGpuWake(@Nullable Runnable wake) {
        mGpuWake = wake;
    }

    /** Called by the GPU presenter when its first-frame / session-pending state changes. */
    public void setGpuFrameState(boolean frameShown, boolean sessionPending) {
        if (frameShown) {
            mFrameShown = true;
            logInteractiveMilestoneIfReady();
        }
        boolean changed = mGpuFrameShown != frameShown;
        mGpuFrameShown = frameShown;
        if (changed || sessionPending || frameShown) invalidate();
    }

    /** One-time lightweight milestone: the desktop can receive input once a frame is up. */
    private void logInteractiveMilestoneIfReady() {
        if (mInteractiveMilestoneLogged || mDisplay == null || !mDisplay.hasInputClient()) return;
        mInteractiveMilestoneLogged = true;
        long elapsed = SystemClock.elapsedRealtime() - mDisplay.getStartupT0();
        Log.i(LOG_TAG, "Startup milestone: desktop interactive ready +" + elapsed + "ms");
    }

    /**
     * Wake the frame-poll loop and mark the desktop as active. Called after every input
     * record is sent: the guest answers input with fresh frames within milliseconds, so
     * the loop must switch back to fast polling immediately rather than finish an idle
     * sleep first.
     */
    private void wakeRenderLoop() {
        mLastActivityAt = SystemClock.elapsedRealtime();
        synchronized (mPollLock) {
            mPollWake = true;
            mPollLock.notifyAll();
        }
        Runnable gpuWake = mGpuWake;
        if (gpuWake != null) gpuWake.run();
    }

    /** Sleep up to {@code ms}, returning early after a wake request or interrupt. */
    private void pollWait(long ms) throws InterruptedException {
        synchronized (mPollLock) {
            if (!mPollWake && ms > 0) mPollLock.wait(ms);
            mPollWake = false;
        }
    }

    private void initHandleSizes() {
        float density = getResources().getDisplayMetrics().density;
        mHandleRadiusPx = HANDLE_RADIUS_DP * density;
        mMenuGapPx = MENU_GAP_DP * density;
        mMenuWidthPx = MENU_WIDTH_DP * density;
        mMenuItemHeightPx = MENU_ITEM_HEIGHT_DP * density;
        mTapSlopPx = TAP_SLOP_DP * density;
        mMenuTextPaint.setTextSize(MENU_TEXT_DP * density);
        mCursorFillPaint.setColor(Color.WHITE);
        mCursorFillPaint.setStyle(Paint.Style.FILL);
        mCursorStrokePaint.setColor(Color.BLACK);
        mCursorStrokePaint.setStyle(Paint.Style.STROKE);
        mCursorStrokePaint.setStrokeWidth(1.5f * density);
        mCursorStrokePaint.setStrokeJoin(Paint.Join.ROUND);
        mStagePaint.setColor(0xDDFFFFFF);
        mStagePaint.setTextAlign(Paint.Align.CENTER);
        mStagePaint.setTextSize(14f * density);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        initHandleSizes();
        startRenderThread();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        // The handle keeps its position across a return to the desktop: it is the user's
        // placement, not a per-attach default. Only the open menu is dismissed.
        mMenuVisible = false;
        removeCallbacks(mKeyboardCheck);
        releaseHeldButtonIfNeeded();
        stopRenderThread();
        super.onDetachedFromWindow();
    }

    private void releaseHeldButtonIfNeeded() {
        int button = mHeldButton;
        if (button == 0) return;
        mHeldButton = 0;
        LomiriDesktopDisplay display = mDisplay;
        if (display != null && display.hasInputClient()) {
            display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_UP, mPointerX, mPointerY, button);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        keepHandleInView();
    }

    private void startRenderThread() {
        if (mRenderThread != null) return;
        Thread thread = new Thread(this::renderLoop, "termub-desktop-render");
        mRenderThread = thread;
        thread.start();
    }

    private void stopRenderThread() {
        Thread thread = mRenderThread;
        mRenderThread = null;
        synchronized (mPollLock) {
            mPollLock.notifyAll();
        }
        if (thread != null) {
            try {
                thread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Look for frames the guest produced and hand them to the UI thread.
     *
     * <p>The display copies the guest's shared-memory frame into one of two bitmaps (never the one
     * the view is drawing) and this loop only publishes the reference, so nothing is copied or
     * scaled here: see {@link #mFrame}.
     */
    private void renderLoop() {
        Thread self = Thread.currentThread();

        while (mRenderThread == self) {
            LomiriDesktopDisplay display = mDisplay;
            // With the GPU presenter active it consumes the shared framebuffer; this loop
            // only keeps the overlay up to date and must not touch pollFrame().
            Bitmap frame = (!mGpuPresentation && display != null) ? display.pollFrame() : null;

            if (frame != null) {
                mLastActivityAt = SystemClock.elapsedRealtime();
                if (stageFrame(frame)) postInvalidateOnAnimation();
            } else if (!mGpuPresentation && !mFrameShown) {
                // Nothing has ever reached the screen: repaint so the notice is redrawn with the
                // current producer state.
                postInvalidateOnAnimation();
            }

            // The presentation rate is decided here, not by the sleep alone: a poll that finds
            // no new frame says nothing about whether the guest is still producing them, so the
            // producer's own state (and how recently a frame arrived) picks the interval.
            long interval;
            if (mGpuPresentation) {
                interval = IDLE_INTERVAL_MS;
            } else if (frame != null) {
                interval = FRAME_INTERVAL_MS;
            } else if (display != null
                    && display.getProducerState() == LomiriDesktopDisplay.STATE_STREAMING) {
                interval = SystemClock.elapsedRealtime() - mLastActivityAt < ACTIVE_WINDOW_MS
                    ? ACTIVE_POLL_MS : SLOW_POLL_MS;
            } else {
                interval = IDLE_INTERVAL_MS;
            }
            try {
                pollWait(interval);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** @return true if the frame was staged for drawing. */
    private boolean stageFrame(@NonNull Bitmap frame) {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return false;
        if (frame.getWidth() <= 0 || frame.getHeight() <= 0) return false;

        // Publishing is just handing over the reference (the display owns the double buffer) plus
        // the frame size; the destination is computed per draw, so a resize between two frames is
        // picked up by the very next draw instead of one frame later.
        synchronized (mFrameLock) {
            mFrame = frame;
            mFrameWidth = frame.getWidth();
            mFrameHeight = frame.getHeight();
            return true;
        }
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);

        if (mGpuPresentation) {
            drawGpuOverlay(canvas);
            return;
        }

        Bitmap frame;
        int frameWidth;
        int frameHeight;
        synchronized (mFrameLock) {
            frame = mFrame;
            frameWidth = mFrameWidth;
            frameHeight = mFrameHeight;
            if (frame != null) mFrameShown = true;
        }

        if (frame != null && frameWidth > 0 && frameHeight > 0) {
            int viewWidth = getWidth();
            int viewHeight = getHeight();
            // The destination is computed fresh on every draw from the current view size and the
            // frame size. A rotation re-lays the view out immediately, and the desktop must stay on
            // screen scaled into the new window until the restarted guest publishes its first
            // frame, instead of going black the moment the rotation happens.
            computeDestination(viewWidth, viewHeight, frameWidth, frameHeight, mDrawRect);
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(frame, null, mDrawRect, mPaint);
            mFramesPresented++;
            if (!mFirstPresentMilestoneLogged) {
                mFirstPresentMilestoneLogged = true;
                long elapsed = SystemClock.elapsedRealtime()
                    - (mDisplay != null ? mDisplay.getStartupT0() : mStartedAt);
                Log.i(LOG_TAG, "Startup milestone: first Android-presented frame +" + elapsed
                    + "ms (Canvas)");
                logInteractiveMilestoneIfReady();
            }
            if (mFramesPresented <= 3) {
                Log.i(LOG_TAG, "Drew frame " + mFramesPresented + " at " + mDrawRect.left + ","
                    + mDrawRect.top + " " + mDrawRect.width() + "x" + mDrawRect.height()
                    + " in a " + viewWidth + "x" + viewHeight + " view");
            }
            // A restarted session keeps the previous desktop on screen (see stageFrame); a
            // spinner over it is what says "still starting" - the old frame alone would leave
            // the user looking at a stale desktop of the previous orientation.
            if (mDisplay != null && mDisplay.isNewSessionPending()) {
                drawLoadingSpinner(canvas, true);
            } else {
                mPendingSince = 0;
            }
            // The first frames and then one occasionally: a desktop that is on screen is otherwise
            // indistinguishable in the logs from a view that keeps drawing a frame nobody can see,
            // and the pixel value says what was actually put there.
            if (mFramesPresented <= 3 || mFramesPresented >= mNextFrameLog) {
                if (mNextFrameLog == 0) mNextFrameLog = FRAME_LOG_EVERY;
                else mNextFrameLog = mFramesPresented + FRAME_LOG_EVERY;
                // Sampled before the draw above has been uploaded as a texture would force a
                // read-back; the value is only a diagnostic, so a failure is not interesting.
                int centre = 0;
                try {
                    centre = frame.getPixel(frameWidth / 2, frameHeight / 2);
                } catch (RuntimeException ignored) {
                    // Bitmap already recycled by a restarted session.
                }
                Log.i(LOG_TAG, "Drew frame " + mFramesPresented + " (" + frameWidth + "x"
                    + frameHeight + " view content, centre pixel 0x"
                    + Integer.toHexString(centre) + ")");
            }
        } else {
            LomiriDesktopDisplay display = mDisplay;
            if (display != null) {
                int state = display.getProducerState();
                if (mNoticesLogged < 2) {
                    mNoticesLogged++;
                    Log.i(LOG_TAG, "No frame to draw yet (producer state " + state + ")");
                }
                // A starting desktop is a spinner in the middle of the screen, not a wall of
                // text: the old notice said "starting (Ns)..." and nothing else, and it covered
                // the very pixels the first frame appeared in. Words are kept for the two states
                // where they carry information - a bridge that failed, or a compositor that
                // stopped producing frames.
                if (state == LomiriDesktopDisplay.STATE_ERROR
                        || state == LomiriDesktopDisplay.STATE_STALLED) {
                    drawNotice(canvas, display, state,
                        (SystemClock.elapsedRealtime() - mStartedAt) / 1000);
                } else {
                    drawLoadingSpinner(canvas, false);
                }
            }
        }

        // Android-side cursor overlay: DISABLED. Lomiri draws its own cursor inside the
        // guest (the MousePointer QML item), and that cursor is part of the captured frame the
        // bridge publishes. Drawing a second arrow here on top of the frame put two pointers
        // (a black guest cursor and a white Android one) at the same coordinates. The guest
        // cursor is the real one - it carries the right shape per window (arrow, text beam,
        // resize handles) and follows the bridge's pointer coordinates - so only it is shown.
        // drawPointerCursor(canvas);

        // White touch/drag mode-switch circle: DISABLED. Touch mode is now the permanent
        // default and the desktop is operated directly through touch. The drawing code is kept
        // commented out (and drawPointerHandle()/menu helpers below are left in place, unused)
        // so it can be restored for future development without redesigning the view.
        // drawPointerHandle(canvas);
    }

    /** With the GPU presenter active this view only draws the spinner/state overlay. */
    private void drawGpuOverlay(@NonNull Canvas canvas) {
        LomiriDesktopDisplay display = mDisplay;
        boolean pending = display != null && display.isNewSessionPending();
        if (!mGpuFrameShown) {
            int state = display != null ? display.getProducerState()
                : LomiriDesktopDisplay.STATE_STARTING;
            if (display != null && (state == LomiriDesktopDisplay.STATE_ERROR
                    || state == LomiriDesktopDisplay.STATE_STALLED)) {
                drawNotice(canvas, display, state,
                    (SystemClock.elapsedRealtime() - mStartedAt) / 1000);
            } else {
                drawLoadingSpinner(canvas, false);
            }
        } else if (pending) {
            drawLoadingSpinner(canvas, true);
        }
    }

    private static int displayState(LomiriDesktopDisplay display) {
        return display.getProducerState();
    }

    /**
     * The loading spinner shown in the middle of the desktop while nothing is on screen yet
     * (first start, or a restart after a rotation).
     *
     * <p>It animates itself: the render loop only invalidates when frames arrive, and there are
     * none during a come-up, so the spinner schedules its own next frame.
     */
    private void drawLoadingSpinner(@NonNull Canvas canvas, boolean overFrame) {
        float density = getResources().getDisplayMetrics().density;
        if (overFrame) {
            mBackdropPaint.setColor(0x80000000);
            canvas.drawRect(0, 0, canvas.getWidth(), canvas.getHeight(), mBackdropPaint);
        } else {
            canvas.drawColor(Color.BLACK);
        }

        float cx = canvas.getWidth() / 2f;
        float cy = canvas.getHeight() / 2f;
        float radius = SPINNER_RADIUS_DP * density;
        mSpinnerPaint.setStyle(Paint.Style.STROKE);
        mSpinnerPaint.setStrokeWidth(Math.max(3f, radius * 0.14f));
        mSpinnerPaint.setStrokeCap(Paint.Cap.ROUND);

        mSpinnerPaint.setColor(0x40FFFFFF);
        canvas.drawCircle(cx, cy, radius, mSpinnerPaint);

        mSpinnerPaint.setColor(0xFFFFFFFF);
        float start = (SystemClock.uptimeMillis() / 4f) % 360f;
        canvas.drawArc(cx - radius, cy - radius, cx + radius, cy + radius,
            start, 100f, false, mSpinnerPaint);

        LomiriDesktopDisplay display = mDisplay;
        String stage = (display != null) ? display.getStartupStage() : "";
        if (!stage.isEmpty() && !"Ready".equals(stage)) {
            canvas.drawText(stage, cx, cy + radius + 28f * density, mStagePaint);
        }

        postInvalidateDelayed(16);
    }

    /**
     * Show why there is no frame yet: the producer's state and its own last log lines when it
     * has failed. Only for failure states - a starting desktop shows a spinner instead.
     */
    private void drawNotice(@NonNull Canvas canvas, @NonNull LomiriDesktopDisplay display, int state,
                            long seconds) {
        float textSize = Math.max(22f, Math.min(canvas.getWidth(), canvas.getHeight()) / 24f);
        mNoticePaint.setTextSize(textSize);
        canvas.drawColor(Color.BLACK);

        float x = textSize;
        float y = textSize * 2f;
        float lineHeight = textSize * 1.35f;
        float maxWidth = canvas.getWidth() - 2f * x;
        for (String line : noticeLines(display, state, maxWidth)) {
            canvas.drawText(line, x, y, mNoticePaint);
            y += lineHeight;
            if (y > canvas.getHeight() - textSize) break;
        }
    }

    private List<String> noticeLines(@NonNull LomiriDesktopDisplay display, int state,
                                     float maxWidth) {
        List<String> lines = new ArrayList<>();
        if (state == LomiriDesktopDisplay.STATE_ERROR) {
            lines.add("TermUB desktop: the guest display bridge failed.");
            lines.addAll(wrap(display.getProducerReason(), maxWidth));
            lines.add("Details are in the desktop session log and runtime/bridge.log.");
            return lines;
        }
        if (state == LomiriDesktopDisplay.STATE_STALLED) {
            lines.add("TermUB desktop: the compositor is not producing frames.");
            lines.addAll(wrap(display.getProducerReason(), maxWidth));
            lines.add("Details are in the desktop session log and runtime/bridge.log.");
            return lines;
        }
        lines.add("The guest is rendering, but no frame has reached this view yet.");
        lines.add("Check the app log (LomiriDesktopDisplay) for the reason.");
        return lines;
    }

    @Nullable
    private List<String> wrap(@Nullable String text, float maxWidth) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) return lines;

        StringBuilder current = new StringBuilder();
        for (String word : text.split("\\s+")) {
            while (!word.isEmpty()) {
                String candidate = current.length() == 0 ? word : current + " " + word;
                if (mNoticePaint.measureText(candidate) <= maxWidth) {
                    current.setLength(0);
                    current.append(candidate);
                    word = "";
                    break;
                }
                if (current.length() > 0) {
                    lines.add(current.toString());
                    current.setLength(0);
                    continue;
                }
                // A single word longer than the line: hard-split it.
                int fit = word.length();
                while (fit > 1 && mNoticePaint.measureText(word.substring(0, fit)) > maxWidth) fit--;
                lines.add(word.substring(0, fit));
                word = word.substring(fit);
            }
        }
        if (current.length() > 0) lines.add(current.toString());
        return lines;
    }

    // ---------------------------------------------------------------- control handle

    /** Put the handle at a sensible spot (near the right edge, above the middle). */
    private void resetHandle() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            mHandleVisible = true;
            mHandleX = 0;
            mHandleY = 0;
            return;
        }
        mHandleX = width - mHandleRadiusPx - mMenuGapPx * 2f;
        mHandleY = height * 0.62f;
        mHandleVisible = true;
        keepHandleInView();
    }

    private void keepHandleInView() {
        if (!mHandleVisible) {
            resetHandle();
            return;
        }
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return;
        mHandleX = Math.max(mHandleRadiusPx, Math.min(width - mHandleRadiusPx, mHandleX));
        mHandleY = Math.max(mHandleRadiusPx, Math.min(height - mHandleRadiusPx, mHandleY));
    }

    /** Whether {@code (x, y)} falls inside the visible handle circle. */
    private boolean hitHandle(float x, float y) {
        if (!mHandleVisible) return false;
        float dx = x - mHandleX;
        float dy = y - mHandleY;
        return dx * dx + dy * dy <= mHandleRadiusPx * mHandleRadiusPx;
    }

    /** Move the handle centre to the given view coordinate, clamped to the view. */
    private void moveHandleTo(float x, float y) {
        mHandleX = Math.max(mHandleRadiusPx, Math.min(getWidth() - mHandleRadiusPx, x));
        mHandleY = Math.max(mHandleRadiusPx, Math.min(getHeight() - mHandleRadiusPx, y));
    }

    /**
     * Where the mode menu is drawn: to the left of the circle, vertically centred on it. When the
     * circle sits too close to the left edge for that, the menu is placed to its right instead so
     * it never ends up half off screen.
     */
    private void menuBounds(@NonNull RectF out) {
        float height = mMenuItemHeightPx * MENU_ITEMS;
        float left = mHandleX - mHandleRadiusPx - mMenuGapPx - mMenuWidthPx;
        if (left < mMenuGapPx) {
            left = Math.min(getWidth() - mMenuWidthPx - mMenuGapPx,
                mHandleX + mHandleRadiusPx + mMenuGapPx);
        }
        left = Math.max(mMenuGapPx, left);
        float top = mHandleY - height / 2f;
        top = Math.max(mMenuGapPx, Math.min(getHeight() - height - mMenuGapPx, top));
        out.set(left, top, left + mMenuWidthPx, top + height);
    }

    /**
     * @return 0 for drag, 1 for touch, -1 when the point is not on the menu.
     */
    private int menuItemAt(float x, float y) {
        if (!mMenuVisible) return -1;
        menuBounds(mMenuRect);
        if (!mMenuRect.contains(x, y)) return -1;
        int index = (int) ((y - mMenuRect.top) / mMenuItemHeightPx);
        return Math.max(0, Math.min(MENU_ITEMS - 1, index));
    }

    /** Draw the floating control handle and, when open, its mode menu. */
    private void drawPointerHandle(@NonNull Canvas canvas) {
        if (!mHandleVisible) {
            keepHandleInView();
            if (!mHandleVisible) return;
        }

        if (mMenuVisible) {
            menuBounds(mMenuRect);
            canvas.drawRoundRect(mMenuRect, mMenuItemHeightPx * 0.55f,
                mMenuItemHeightPx * 0.55f, mMenuPaint);

            String[] items = {"drag", "touch"};
            for (int i = 0; i < items.length; i++) {
                float itemTop = mMenuRect.top + i * mMenuItemHeightPx;
                boolean selected = (mPointerMode == PointerMode.DRAG && i == 0)
                    || (mPointerMode == PointerMode.TOUCH && i == 1);
                mMenuTextPaint.setColor(selected ? 0xFF4CA6FF : Color.WHITE);
                mMenuTextPaint.setFakeBoldText(selected);
                Paint.FontMetrics fm = mMenuTextPaint.getFontMetrics();
                float baseline = itemTop + mMenuItemHeightPx / 2f - (fm.ascent + fm.descent) / 2f;
                canvas.drawText(items[i], mMenuRect.left + mMenuGapPx * 1.5f, baseline,
                    mMenuTextPaint);
            }
            mMenuTextPaint.setColor(Color.WHITE);
            mMenuTextPaint.setFakeBoldText(false);
        }

        // White circle with a thin dark ring, so it stays visible over light desktop areas.
        canvas.drawCircle(mHandleX, mHandleY, mHandleRadiusPx, mHandlePaint);
        mHandlePaint.setStyle(Paint.Style.STROKE);
        mHandlePaint.setStrokeWidth(Math.max(2f, mHandleRadiusPx / 9f));
        mHandlePaint.setColor(0xFF404040);
        canvas.drawCircle(mHandleX, mHandleY, mHandleRadiusPx, mHandlePaint);
        mHandlePaint.setColor(Color.WHITE);
        mHandlePaint.setStyle(Paint.Style.FILL);
        mHandlePaint.setStrokeWidth(0);
    }

    // ---------------------------------------------------------------- input

    @Override
    public boolean onGenericMotionEvent(MotionEvent event) {
        if (!event.isFromSource(android.view.InputDevice.SOURCE_CLASS_POINTER)) {
            return super.onGenericMotionEvent(event);
        }
        LomiriDesktopDisplay display = mDisplay;
        if (display == null || !display.hasInputClient()) return super.onGenericMotionEvent(event);

        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_HOVER_MOVE:
                movePointerTo(display, event.getX(), event.getY());
                return true;
            case MotionEvent.ACTION_SCROLL: {
                float vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL);
                float hScroll = event.getAxisValue(MotionEvent.AXIS_HSCROLL);
                // Invert Y to match Wayland scroll direction (wheel up -> negative delta).
                int dy = Math.round(-vScroll * 15f);
                int dx = Math.round(hScroll * 15f);
                if (dx != 0 || dy != 0) display.sendScroll(dx, dy);
                return true;
            }
            case MotionEvent.ACTION_BUTTON_PRESS:
            case MotionEvent.ACTION_BUTTON_RELEASE: {
                movePointerTo(display, event.getX(), event.getY());
                int button = mapMouseButton(event.getActionButton());
                if (button != 0) {
                    boolean down = (action == MotionEvent.ACTION_BUTTON_PRESS);
                    if (down) {
                        mHeldButton = button;
                        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_DOWN,
                            mPointerX, mPointerY, button);
                    } else {
                        if (mHeldButton == button) mHeldButton = 0;
                        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_UP,
                            mPointerX, mPointerY, button);
                        scheduleTextInputCheck(display);
                    }
                }
                return true;
            }
            default:
                return super.onGenericMotionEvent(event);
        }
    }

    private static int mapMouseButton(int actionButton) {
        if (actionButton == MotionEvent.BUTTON_PRIMARY) {
            return LomiriDesktopDisplay.POINTER_BUTTON_LEFT;
        }
        if (actionButton == MotionEvent.BUTTON_SECONDARY) {
            return LomiriDesktopDisplay.POINTER_BUTTON_RIGHT;
        }
        if (actionButton == MotionEvent.BUTTON_TERTIARY) {
            return LomiriDesktopDisplay.POINTER_BUTTON_MIDDLE;
        }
        return 0;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = event.getX();
        float y = event.getY();
        int action = event.getActionMasked();

        switch (action) {
            case MotionEvent.ACTION_DOWN:
                Log.i(LOG_TAG, "DOWN " + (int) x + "," + (int) y + " handle="
                    + (mHandleVisible ? (int) mHandleX + "," + (int) mHandleY : "hidden")
                    + " menu=" + mMenuVisible);
                mDownX = x;
                mDownY = y;
                mLastX = x;
                mLastY = y;
                mDownTime = event.getEventTime();
                mHandleDragged = false;
                mMoved = false;
                mTwoFingerScroll = false;
                mScrollRemainderX = 0f;
                mScrollRemainderY = 0f;
                mMenuDownItem = -1;
                mLastMouseButtons = event.getButtonState();

                // Mode-switch circle / menu interaction: DISABLED (touch mode is permanent).
                /*
                if (mMenuVisible) {
                    int item = menuItemAt(x, y);
                    if (item >= 0) {
                        mTarget = TARGET_MENU;
                        mMenuDownItem = item;
                        return true;
                    }
                    // A tap anywhere else closes the menu (and still reaches the desktop).
                    // The handle itself is excluded: its release toggles the menu, so closing
                    // it here as well would close and immediately reopen it on every tap.
                    if (!hitHandle(x, y)) {
                        mMenuVisible = false;
                        invalidate();
                    }
                }

                if (hitHandle(x, y)) {
                    mTarget = TARGET_HANDLE;
                    return true;
                }
                */

                mTarget = TARGET_DESKTOP;
                LomiriDesktopDisplay pressed = mDisplay;
                if (pressed == null || !pressed.hasInputClient()) return true;
                if (mPointerMode == PointerMode.TOUCH) {
                    // Touch mode: the pointer jumps to the touched spot right away.
                    movePointerTo(pressed, x, y);
                }
                // Physical mouse click routed through onTouchEvent on some Android devices.
                if (event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) {
                    int btn = (mLastMouseButtons & MotionEvent.BUTTON_SECONDARY) != 0
                        ? LomiriDesktopDisplay.POINTER_BUTTON_RIGHT
                        : (mLastMouseButtons & MotionEvent.BUTTON_TERTIARY) != 0
                            ? LomiriDesktopDisplay.POINTER_BUTTON_MIDDLE
                            : LomiriDesktopDisplay.POINTER_BUTTON_LEFT;
                    movePointerTo(pressed, x, y);
                    mHeldButton = btn;
                    pressed.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_DOWN,
                        mPointerX, mPointerY, btn);
                }
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (mTarget == TARGET_DESKTOP && event.getPointerCount() >= 2) {
                    // Switching to two-finger scroll cancels any in-progress button drag.
                    releaseHeldButtonIfNeeded();
                    mTwoFingerScroll = true;
                    mMoved = true;
                    mScrollLastX = (event.getX(0) + event.getX(1)) * 0.5f;
                    mScrollLastY = (event.getY(0) + event.getY(1)) * 0.5f;
                    mScrollRemainderX = 0f;
                    mScrollRemainderY = 0f;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (mTwoFingerScroll && event.getPointerCount() >= 2) {
                    LomiriDesktopDisplay scrolling = mDisplay;
                    if (scrolling != null && scrolling.hasInputClient()) {
                        float cx = (event.getX(0) + event.getX(1)) * 0.5f;
                        float cy = (event.getY(0) + event.getY(1)) * 0.5f;
                        float d = getResources().getDisplayMetrics().density;
                        float stepScale = Math.max(1f, 3f * d);
                        // Natural scrolling: fingers down moves page up (negative Wayland axis).
                        mScrollRemainderX += (mScrollLastX - cx) / stepScale * 10f;
                        mScrollRemainderY += (mScrollLastY - cy) / stepScale * 10f;
                        int sx = (int) mScrollRemainderX;
                        int sy = (int) mScrollRemainderY;
                        mScrollRemainderX -= sx;
                        mScrollRemainderY -= sy;
                        if (sx != 0 || sy != 0) scrolling.sendScroll(sx, sy);
                        mScrollLastX = cx;
                        mScrollLastY = cy;
                    }
                    return true;
                }

                if (!mMoved && distance(x, y, mDownX, mDownY) > mTapSlopPx) mMoved = true;

                if (mTarget == TARGET_MENU) return true;

                if (mTarget == TARGET_HANDLE) {
                    if (mMoved) {
                        mHandleDragged = true;
                        moveHandleTo(x, y);
                        invalidate();
                    }
                    return true;
                }

                if (mTarget != TARGET_DESKTOP) return true;

                LomiriDesktopDisplay moved = mDisplay;
                if (moved == null || !moved.hasInputClient()) return true;

                if (mPointerMode == PointerMode.TOUCH) {
                    // Real drag in TOUCH mode: once the finger crosses slop, press the left
                    // button and keep it held while moving so window dragging, resizing,
                    // text selection, and launcher edge-swipes all work natively.
                    if (mMoved && mHeldButton == 0
                            && !event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) {
                        mHeldButton = LomiriDesktopDisplay.POINTER_BUTTON_LEFT;
                        moved.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_DOWN,
                            mPointerX, mPointerY, mHeldButton);
                    }
                    movePointerTo(moved, x, y);
                } else {
                    // Drag mode: the surface is a touchpad; motion is relative.
                    dragPointerBy(moved, x - mLastX, y - mLastY);
                    mLastX = x;
                    mLastY = y;
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (event.getPointerCount() <= 2) {
                    mTwoFingerScroll = false;
                }
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                int target = mTarget;
                boolean heldLong = event.getEventTime() - mDownTime >= LONG_PRESS_MS;
                boolean wasScroll = mTwoFingerScroll;
                mTwoFingerScroll = false;
                mTarget = TARGET_NONE;

                // Mode-switch circle / menu release handling: DISABLED (touch mode is permanent).
                /*
                if (target == TARGET_MENU) {
                    if (action == MotionEvent.ACTION_UP && mMenuDownItem >= 0
                            && menuItemAt(x, y) == mMenuDownItem) {
                        setPointerMode(mMenuDownItem == 0 ? PointerMode.DRAG : PointerMode.TOUCH);
                    }
                    mMenuDownItem = -1;
                    invalidate();
                    return true;
                }

                if (target == TARGET_HANDLE) {
                    if (!mHandleDragged && action == MotionEvent.ACTION_UP) {
                        // A tap (not a drag) opens the menu; the next tap closes it again.
                        mMenuVisible = !mMenuVisible;
                    }
                    invalidate();
                    return true;
                }
                */

                if (target == TARGET_DESKTOP) {
                    if (mHeldButton != 0) {
                        releaseHeldButtonIfNeeded();
                    } else if (action == MotionEvent.ACTION_UP && !wasScroll) {
                        LomiriDesktopDisplay display = mDisplay;
                        if (display != null && display.hasInputClient()) {
                            if (!mMoved) {
                                // A tap is a left-click at that spot; a hold is a right-click.
                                if (mPointerMode == PointerMode.TOUCH) {
                                    movePointerTo(display, x, y);
                                }
                                clickPointer(display,
                                    heldLong ? LomiriDesktopDisplay.POINTER_BUTTON_RIGHT
                                        : LomiriDesktopDisplay.POINTER_BUTTON_LEFT);
                                if (!heldLong) scheduleTextInputCheck(display);
                            } else if (mPointerMode == PointerMode.DRAG && heldLong) {
                                clickPointer(display, LomiriDesktopDisplay.POINTER_BUTTON_RIGHT);
                            }
                        }
                    }
                }
                mMoved = false;
                mHandleDragged = false;
                invalidate();
                return true;

            default:
                return true;
        }
    }

    private static float distance(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return (float) Math.sqrt(dx * dx + dy * dy);
    }

    private void setPointerMode(@NonNull PointerMode mode) {
        mMenuVisible = false;
        if (mPointerMode != mode) {
            mPointerMode = mode;
            mPointerValid = false;
            Log.i(LOG_TAG, "Pointer mode: " + mode);
        }
        // Persist even when unchanged, so a first run records the default explicitly.
        getContext().getSharedPreferences(DESKTOP_PREFS, Context.MODE_PRIVATE).edit()
            .putString(PREF_POINTER_MODE, mode == PointerMode.DRAG ? "drag" : "touch")
            .apply();
        invalidate();
    }

    /**
     * Translate a view coordinate into frame pixels.
     *
     * @return false when there is no frame or no usable scale yet.
     */
    private boolean viewToFrame(@NonNull LomiriDesktopDisplay display, float x, float y) {
        int frameWidth = display.getInputWidth();
        int frameHeight = display.getInputHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return false;
        // A private rectangle, never the render thread's: see mInputRect.
        computeDestination(getWidth(), getHeight(), frameWidth, frameHeight, mInputRect);
        float sx = (float) mInputRect.width() / frameWidth;
        float sy = (float) mInputRect.height() / frameHeight;
        if (sx <= 0f || sy <= 0f) return false;
        mInjectedX = (x - mInputRect.left) / sx;
        mInjectedY = (y - mInputRect.top) / sy;
        return true;
    }

    /** Move the guest pointer to a view coordinate (absolute motion, no button). */
    private void movePointerTo(@NonNull LomiriDesktopDisplay display, float x, float y) {
        if (!viewToFrame(display, x, y)) return;
        int frameWidth = display.getInputWidth();
        int frameHeight = display.getInputHeight();
        int px = clamp((int) Math.round(mInjectedX), 0, frameWidth - 1);
        int py = clamp((int) Math.round(mInjectedY), 0, frameHeight - 1);
        if (mPointerValid && px == mPointerX && py == mPointerY) return;
        mPointerX = px;
        mPointerY = py;
        mPointerValid = true;
        mPointerFrameWidth = frameWidth;
        mPointerFrameHeight = frameHeight;
        mCursorValid = true;
        mCursorViewX = x;
        mCursorViewY = y;
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_MOVE, px, py);
        postInvalidateOnAnimation();
    }

    /** Move the guest pointer by a view-space delta (touchpad behaviour). */
    private void dragPointerBy(@NonNull LomiriDesktopDisplay display, float dx, float dy) {
        int frameWidth = display.getInputWidth();
        int frameHeight = display.getInputHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return;
        computeDestination(getWidth(), getHeight(), frameWidth, frameHeight, mInputRect);
        float sx = (float) mInputRect.width() / frameWidth;
        float sy = (float) mInputRect.height() / frameHeight;
        if (sx <= 0f || sy <= 0f) return;

        if (!mPointerValid || mPointerFrameWidth != frameWidth
                || mPointerFrameHeight != frameHeight) {
            // Unknown pointer position for this session: start from the middle of the output
            // (once - after that the pointer stays where the user left it, which is the whole
            // point of a touchpad mode; re-centring on every gesture made it jump around).
            mPointerX = frameWidth / 2;
            mPointerY = frameHeight / 2;
            mPointerValid = true;
            mPointerFrameWidth = frameWidth;
            mPointerFrameHeight = frameHeight;
            updateCursorViewFromPointer();
            mDragRemainderX = 0f;
            mDragRemainderY = 0f;
        }

        mDragRemainderX += dx / sx;
        mDragRemainderY += dy / sy;
        int stepX = (int) mDragRemainderX;
        int stepY = (int) mDragRemainderY;
        mDragRemainderX -= stepX;
        mDragRemainderY -= stepY;
        if (stepX == 0 && stepY == 0) return;

        mPointerX = clamp(mPointerX + stepX, 0, frameWidth - 1);
        mPointerY = clamp(mPointerY + stepY, 0, frameHeight - 1);
        updateCursorViewFromPointer();
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_MOVE, mPointerX, mPointerY);
        postInvalidateOnAnimation();
    }

    /** Press and release a pointer button at the current pointer position. */
    private void clickPointer(@NonNull LomiriDesktopDisplay display, int button) {
        if (!display.hasInputClient()) {
            // This is the difference between a guest whose input bridge is down and a click the
            // compositor ignored: say which one it is, instead of dropping it silently.
            Log.w(LOG_TAG, "Click dropped: the guest input bridge is not connected");
            return;
        }
        int frameWidth = display.getInputWidth();
        int frameHeight = display.getInputHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return;
        if (!mPointerValid || mPointerFrameWidth != frameWidth
                || mPointerFrameHeight != frameHeight) {
            mPointerX = frameWidth / 2;
            mPointerY = frameHeight / 2;
            mPointerValid = true;
            mPointerFrameWidth = frameWidth;
            mPointerFrameHeight = frameHeight;
            updateCursorViewFromPointer();
        }
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_DOWN, mPointerX, mPointerY, button);
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_UP, mPointerX, mPointerY, button);
    }

    /**
     * After a click, let the guest finish moving focus and then read whether the focused
     * application has an active text input. The guest's helper publishes that state; the host
     * opens the soft keyboard only when it is true, and hides it when focus lands on the
     * wallpaper, launcher, an icon or a non-text control.
     */
    private void scheduleTextInputCheck(@NonNull LomiriDesktopDisplay display) {
        if (mSoftKeyboardRequester == null) return;
        mKeyboardCheckDisplay = display;
        mKeyboardCheckX = mPointerX;
        mKeyboardCheckY = mPointerY;
        removeCallbacks(mKeyboardCheck);
        postDelayed(mKeyboardCheck, TEXT_INPUT_CHECK_DELAY_MS);
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) return min;
        return Math.max(min, Math.min(max, value));
    }

    /** Keep the drawn cursor aligned with the guest pointer position. */
    private void updateCursorViewFromPointer() {
        LomiriDesktopDisplay display = mDisplay;
        int frameWidth = (display != null && display.getInputWidth() > 0)
            ? display.getInputWidth() : mFrameWidth;
        int frameHeight = (display != null && display.getInputHeight() > 0)
            ? display.getInputHeight() : mFrameHeight;
        if (!mPointerValid || frameWidth <= 0 || frameHeight <= 0) return;
        computeDestination(getWidth(), getHeight(), frameWidth, frameHeight, mInputRect);
        float sx = (float) mInputRect.width() / frameWidth;
        float sy = (float) mInputRect.height() / frameHeight;
        mCursorViewX = mInputRect.left + (mPointerX + 0.5f) * sx;
        mCursorViewY = mInputRect.top + (mPointerY + 0.5f) * sy;
        mCursorValid = true;
    }

    /** Draw a visible pointer so touch/trackpad position is visible on the desktop. */
    private void drawPointerCursor(@NonNull Canvas canvas) {
        if (!mCursorValid) return;
        float x = mCursorViewX;
        float y = mCursorViewY;
        float d = getResources().getDisplayMetrics().density;
        float h = 18f * d; // cursor height
        float w = 12f * d;
        // White arrow with dark outline (reuses pre-allocated path and paints).
        mCursorPath.reset();
        mCursorPath.moveTo(x, y);
        mCursorPath.lineTo(x, y + h);
        mCursorPath.lineTo(x + w * 0.32f, y + h * 0.72f);
        mCursorPath.lineTo(x + w * 0.58f, y + h * 0.98f);
        mCursorPath.lineTo(x + w * 0.74f, y + h * 0.90f);
        mCursorPath.lineTo(x + w * 0.48f, y + h * 0.62f);
        mCursorPath.lineTo(x + w, y + h * 0.62f);
        mCursorPath.close();
        canvas.drawPath(mCursorPath, mCursorFillPaint);
        canvas.drawPath(mCursorPath, mCursorStrokePaint);
    }

    // ---------------------------------------------------------------- geometry

    /**
     * The rectangle the frame is drawn into, in view coordinates.
     *
     * <p>The guest output is sized to the desktop surface, so the two aspects normally agree and
     * the frame fills the area edge to edge - any difference left is rounding (a few pixels),
     * and it is stretched out rather than shown as hairline bars. When they genuinely differ
     * (a frame from the other orientation, still on screen during a restart) it letterboxes,
     * because stretching that would be visibly wrong.
     */
    private static void computeDestination(int viewWidth, int viewHeight, int frameWidth,
                                           int frameHeight, Rect out) {
        if (viewWidth <= 0 || viewHeight <= 0 || frameWidth <= 0 || frameHeight <= 0) {
            out.set(0, 0, Math.max(0, viewWidth), Math.max(0, viewHeight));
            return;
        }
        float aspectRatio = ((float) frameWidth / frameHeight)
            / ((float) viewWidth / viewHeight);
        if (aspectRatio > 0.96f && aspectRatio < 1.04f) {
            out.set(0, 0, viewWidth, viewHeight);
            return;
        }
        float scale = Math.min((float) viewWidth / frameWidth, (float) viewHeight / frameHeight);
        int drawWidth = Math.round(frameWidth * scale);
        int drawHeight = Math.round(frameHeight * scale);
        int left = (viewWidth - drawWidth) / 2;
        int top = (viewHeight - drawHeight) / 2;
        out.set(left, top, left + drawWidth, top + drawHeight);
    }

    // ---------------------------------------------------------------- text input

    /**
     * Send committed IME text into the guest. Newlines and tabs become real key events so the
     * terminal receives Enter/Tab rather than control characters; everything else is injected as
     * a Unicode code point through the bridge's xkb keymap lookup.
     */
    private void sendCommittedText(@NonNull CharSequence text) {
        LomiriDesktopDisplay display = mDisplay;
        if (display == null) return;
        int mods = combineExtraKeyModifiers(0);
        for (int i = 0; i < text.length(); ) {
            int cp = Character.codePointAt(text, i);
            i += Character.charCount(cp);
            if (cp == '\r' || cp == '\n') {
                if (cp == '\r' && i < text.length() && text.charAt(i) == '\n') i++;
                display.sendKey(true, 28, mods);
                display.sendKey(false, 28, mods);
                mods &= DesktopKeyMap.MOD_SHIFT;
            } else if (cp == '\t') {
                display.sendKey(true, 15, mods);
                display.sendKey(false, 15, mods);
                mods &= DesktopKeyMap.MOD_SHIFT;
            } else if (cp >= 32 && cp != 127) {
                if (mods != 0) {
                    int keyCode = DesktopKeyMap.keyCodeForChar(cp);
                    int evdev = keyCode > 0 ? DesktopKeyMap.toEvdev(keyCode) : -1;
                    if (evdev > 0) {
                        boolean shift = DesktopKeyMap.charNeedsShift(cp)
                            || DesktopKeyMap.needsShift(keyCode);
                        int keyMods = mods | (shift ? DesktopKeyMap.MOD_SHIFT : 0);
                        display.sendKey(true, evdev, keyMods);
                        display.sendKey(false, evdev, keyMods);
                        // Ctrl/Alt are one-shot; Shift applies to the rest of the word.
                        mods &= DesktopKeyMap.MOD_SHIFT;
                        continue;
                    }
                }
                display.sendText(cp);
            }
        }
    }

    /** Forward a key event from the IME or a hardware keyboard to the guest. */
    private boolean forwardKeyToGuest(@Nullable KeyEvent event) {
        LomiriDesktopDisplay display = mDisplay;
        if (display == null || event == null) return false;
        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_BACK) return false;
        if (DesktopKeyMap.isModifierKey(keyCode)) return false;
        int evdev = DesktopKeyMap.toEvdev(keyCode);
        if (evdev > 0) {
            int eventMods = DesktopKeyMap.modifiersFromMetaState(event.getMetaState());
            if (DesktopKeyMap.needsShift(keyCode)) eventMods |= DesktopKeyMap.MOD_SHIFT;
            int mods;
            if (action == KeyEvent.ACTION_DOWN) {
                mods = combineExtraKeyModifiers(eventMods);
                // Keep the consumed mini-keyboard modifiers for the matching key-up so the
                // guest releases the same modifier set it pressed on key-down.
                mPendingKeyMods.put(keyCode, mods);
            } else {
                int pending = mPendingKeyMods.get(keyCode, -1);
                if (pending >= 0) mPendingKeyMods.delete(keyCode);
                mods = pending >= 0 ? pending : eventMods;
            }
            display.sendKey(action == KeyEvent.ACTION_DOWN, evdev, mods);
            return true;
        }
        // Key codes without an evdev slot (some punctuation/IME virtual keys): fall back to the
        // character the key map produces on press, so nothing printable is lost.
        if (action == KeyEvent.ACTION_DOWN) {
            int cp = event.getUnicodeChar(event.getMetaState());
            if (cp >= 32) {
                sendCommittedText(new String(Character.toChars(cp)));
                return true;
            }
        }
        return false;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        // TYPE_NULL is what Termux's own TerminalView uses: most soft keyboards then deliver key
        // events (handled below), while keyboards that commit text use commitText(). The bridge
        // consumes the keys; there is no real editable field in this view.
        outAttrs.inputType = InputType.TYPE_NULL;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
            | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        return new BaseInputConnection(this, true) {
            @Override
            public boolean finishComposingText() {
                super.finishComposingText();
                Editable editable = getEditable();
                if (editable != null && editable.length() > 0) {
                    sendCommittedText(editable);
                    editable.clear();
                }
                return true;
            }

            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                super.commitText(text, newCursorPosition);
                Editable editable = getEditable();
                if (editable != null && editable.length() > 0) {
                    sendCommittedText(editable);
                    editable.clear();
                } else if (text != null && text.length() > 0) {
                    sendCommittedText(text);
                }
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                LomiriDesktopDisplay display = mDisplay;
                if (display != null) {
                    for (int i = 0; i < beforeLength; i++) {
                        display.sendKey(true, 14, 0);
                        display.sendKey(false, 14, 0);
                    }
                }
                return true;
            }

            @Override
            public boolean sendKeyEvent(KeyEvent event) {
                if (forwardKeyToGuest(event)) return true;
                return super.sendKeyEvent(event);
            }
        };
    }

}

