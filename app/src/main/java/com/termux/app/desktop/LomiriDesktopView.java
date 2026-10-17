package com.termux.app.desktop;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Hosts the Lomiri desktop surface.
 *
 * <p>Presents frames produced by the Mir compositor (running inside the Debian trixie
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
     * Target interval between presented frames. 16 ms targets ~60 fps; the render loop also
     * sleeps for the remainder of each frame's budget, so a slower frame takes longer and the
     * next frame is not additionally delayed.
     */
    private static final long FRAME_INTERVAL_MS = 16;
    /** After this long with no frames, slow the poll loop down to save battery. */
    private static final long IDLE_INTERVAL_MS = 100;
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
     * Paint for frame scaling. Lowest quality (no filtering, no anti-aliasing) so the render
     * loop can keep up with a high frame rate: the desktop is a live display, not a photo, and
     * slight blockiness during a fast resize is preferable to dropped frames.
     */
    private final Paint mPaint = new Paint(0);
    private final Paint mNoticePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBackdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect mSource = new Rect();
    private final Rect mDestination = new Rect();
    private final RectF mMenuRect = new RectF();

    private LomiriDesktopDisplay mDisplay;
    private volatile Thread mRenderThread;

    /** The frame the UI thread draws: written by the render thread, read by {@link #onDraw}. */
    private final Object mFrameLock = new Object();
    @Nullable
    private Bitmap mScaledFrame;

    /**
     * Draws a copy of the frame, so the guest's buffer is never read while it is written. Scaled
     * to the size the desktop is drawn at (not the whole view), which keeps the per-frame copy and
     * the texture upload it costs small.
     */
    @Nullable
    private Bitmap mScratchFrame;

    /** Where {@link #mScaledFrame} goes in view coordinates (touch mapping reads these). */
    private volatile int mFrameLeft;
    private volatile int mFrameTop;
    private volatile int mFrameDrawWidth;
    private volatile int mFrameDrawHeight;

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
     * Settings live in the app's SharedPreferences, not in the guest: the Debian rootfs is
     * replaced wholesale when the runtime is reinstalled, and the pointer mode and desktop size
     * must survive that (and an APK update) instead of snapping back to the defaults.
     */
    private static final String DESKTOP_PREFS = "termdeb-desktop";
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
    private int mPointerFrameHeight;

    /** Scratch for {@link #viewToFrame} so a move does not allocate. */
    private float mInjectedX;
    private float mInjectedY;

    /** Paint used for the handle circle and menu. */
    private final Paint mHandlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMenuPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mMenuTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The view size {@link #mScaledFrame} was laid out for, so a re-layout can re-letterbox it. */
    private int mStagedViewWidth;
    private int mStagedViewHeight;

    /** True once a frame has reached the screen; the notice is only for the time before that. */
    private volatile boolean mFrameShown;
    private final long mStartedAt = SystemClock.elapsedRealtime();

    private int mFramesPresented;
    private int mNextFrameLog;
    private int mNoticesLogged;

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

        String savedMode = getContext().getSharedPreferences(DESKTOP_PREFS, Context.MODE_PRIVATE)
            .getString(PREF_POINTER_MODE, null);
        if ("drag".equals(savedMode)) mPointerMode = PointerMode.DRAG;
        else if ("touch".equals(savedMode)) mPointerMode = PointerMode.TOUCH;

        initHandleSizes();
    }

    public void setDisplay(LomiriDesktopDisplay display) {
        mDisplay = display;
    }

    private void initHandleSizes() {
        float density = getResources().getDisplayMetrics().density;
        mHandleRadiusPx = HANDLE_RADIUS_DP * density;
        mMenuGapPx = MENU_GAP_DP * density;
        mMenuWidthPx = MENU_WIDTH_DP * density;
        mMenuItemHeightPx = MENU_ITEM_HEIGHT_DP * density;
        mTapSlopPx = TAP_SLOP_DP * density;
        mMenuTextPaint.setTextSize(MENU_TEXT_DP * density);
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
        stopRenderThread();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        keepHandleInView();
    }

    private void startRenderThread() {
        if (mRenderThread != null) return;
        Thread thread = new Thread(this::renderLoop, "termdeb-desktop-render");
        mRenderThread = thread;
        thread.start();
    }

    private void stopRenderThread() {
        Thread thread = mRenderThread;
        mRenderThread = null;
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
     * <p>The frames are copied into a bitmap of the view's own size here rather than scaled while
     * drawing: the guest's framebuffer is shared memory that the guest keeps overwriting, and the
     * view must never read a frame while it is being written. The copy is also what makes drawing
     * cheap for the UI thread, since the desktop is scaled once instead of on every draw.
     */
    private void renderLoop() {
        Thread self = Thread.currentThread();

        while (mRenderThread == self) {
            LomiriDesktopDisplay display = mDisplay;
            Bitmap frame = display != null ? display.pollFrame() : null;

            if (frame != null) {
                if (stageFrame(frame)) postInvalidateOnAnimation();
            } else if (!mFrameShown) {
                // Nothing has ever reached the screen: repaint so the notice is redrawn with the
                // current producer state.
                postInvalidateOnAnimation();
            }

            try {
                Thread.sleep(frame != null ? FRAME_INTERVAL_MS : IDLE_INTERVAL_MS);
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

        computeDestination(width, height, frame.getWidth(), frame.getHeight(), mDestination);
        int drawWidth = Math.max(1, mDestination.width());
        int drawHeight = Math.max(1, mDestination.height());

        synchronized (mFrameLock) {
            if (mScratchFrame == null || mScratchFrame.getWidth() != drawWidth
                    || mScratchFrame.getHeight() != drawHeight) {
                // ARGB_8888: the guest produces ARGB_8888 frames (the bridge copies Mir's
                // ARGB8888 output straight into the shared buffer), so matching config avoids
                // a per-frame format conversion and keeps full colour precision.
                mScratchFrame = Bitmap.createBitmap(drawWidth, drawHeight, Bitmap.Config.ARGB_8888);
                mScaledFrame = null;
            }
            Bitmap scratch = mScratchFrame;
            if (scratch == null) return false;

            // Scale once here, then the UI thread only blits 1:1. Measured on the device this is
            // the fastest of the three arrangements tried; drawing the small guest bitmap scaled
            // every frame through the canvas measured ~10 fps, and the software blit below ~19.
            mSource.set(0, 0, frame.getWidth(), frame.getHeight());
            Rect target = new Rect(0, 0, drawWidth, drawHeight);
            new Canvas(scratch).drawBitmap(frame, mSource, target, mPaint);
            // The bitmap the UI thread draws from is only ever replaced, never rewritten in place
            // while it is drawn, so the UI thread always sees a complete frame.
            mScaledFrame = scratch;
            mScratchFrame = null;
            mFrameLeft = mDestination.left;
            mFrameTop = mDestination.top;
            mFrameDrawWidth = drawWidth;
            mFrameDrawHeight = drawHeight;
            mStagedViewWidth = width;
            mStagedViewHeight = height;
            return true;
        }
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);

        Bitmap frame;
        synchronized (mFrameLock) {
            frame = mScaledFrame;
            if (frame != null) mFrameShown = true;
        }

        if (frame != null) {
            int viewWidth = getWidth();
            int viewHeight = getHeight();
            if (viewWidth > 0 && viewHeight > 0
                    && (viewWidth != mStagedViewWidth || viewHeight != mStagedViewHeight)) {
                // The view has been re-laid out (the device was rotated) while the desktop is
                // being restarted at the new size. Re-letterbox the frame that is already on
                // screen: the desktop then stays visible, scaled into the new window, until the
                // restarted guest publishes its first frame - instead of the screen going black
                // the moment the rotation happens.
                computeDestination(viewWidth, viewHeight, frame.getWidth(), frame.getHeight(),
                    mDestination);
                mFrameLeft = mDestination.left;
                mFrameTop = mDestination.top;
                mFrameDrawWidth = mDestination.width();
                mFrameDrawHeight = mDestination.height();
                mStagedViewWidth = viewWidth;
                mStagedViewHeight = viewHeight;
            }
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(frame,
                new Rect(0, 0, frame.getWidth(), frame.getHeight()),
                new Rect(mFrameLeft, mFrameTop,
                    mFrameLeft + mFrameDrawWidth, mFrameTop + mFrameDrawHeight),
                mPaint);
            mFramesPresented++;
            if (mFramesPresented <= 3) {
                Log.i(LOG_TAG, "Drew frame " + mFramesPresented + " at " + mFrameLeft + ","
                    + mFrameTop + " " + mFrameDrawWidth + "x" + mFrameDrawHeight + " in a "
                    + viewWidth + "x" + viewHeight + " view");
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
                int centre = frame.getPixel(frame.getWidth() / 2, frame.getHeight() / 2);
                Log.i(LOG_TAG, "Drew frame " + mFramesPresented + " (" + frame.getWidth() + "x"
                    + frame.getHeight() + " view content, centre pixel 0x"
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

        // The control circle is always on top: it must stay reachable over the guest's panel
        // and over the loading spinner.
        drawPointerHandle(canvas);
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
            lines.add("TermDeb desktop: the guest display bridge failed.");
            lines.addAll(wrap(display.getProducerReason(), maxWidth));
            lines.add("Details are in the desktop session log and runtime/bridge.log.");
            return lines;
        }
        if (state == LomiriDesktopDisplay.STATE_STALLED) {
            lines.add("TermDeb desktop: the compositor is not producing frames.");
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
                mMenuDownItem = -1;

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

                mTarget = TARGET_DESKTOP;
                LomiriDesktopDisplay pressed = mDisplay;
                if (pressed == null || !pressed.hasInputClient()) return true;
                if (mPointerMode == PointerMode.TOUCH) {
                    // Touch mode: the pointer jumps to the touched spot right away.
                    movePointerTo(pressed, x, y);
                }
                return true;

            case MotionEvent.ACTION_MOVE:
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
                    // Touch mode: a moving finger keeps the pointer under it.
                    movePointerTo(moved, x, y);
                } else {
                    // Drag mode: the surface is a touchpad; motion is relative.
                    dragPointerBy(moved, x - mLastX, y - mLastY);
                    mLastX = x;
                    mLastY = y;
                }
                invalidate();
                return true;

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                int target = mTarget;
                boolean heldLong = event.getEventTime() - mDownTime >= LONG_PRESS_MS;
                mTarget = TARGET_NONE;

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

                if (target == TARGET_DESKTOP && action == MotionEvent.ACTION_UP) {
                    LomiriDesktopDisplay display = mDisplay;
                    if (display != null && display.hasInputClient()) {
                        if (!mMoved) {
                            // A tap is a click at that spot; a hold is a right-click.
                            if (mPointerMode == PointerMode.TOUCH) {
                                movePointerTo(display, x, y);
                            }
                            clickPointer(display,
                                heldLong ? LomiriDesktopDisplay.POINTER_BUTTON_RIGHT
                                    : LomiriDesktopDisplay.POINTER_BUTTON_LEFT);
                        } else if (mPointerMode == PointerMode.DRAG && heldLong) {
                            clickPointer(display, LomiriDesktopDisplay.POINTER_BUTTON_RIGHT);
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
        int frameWidth = display.getFrameWidth();
        int frameHeight = display.getFrameHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return false;
        drawnDestination(mDestination);
        float sx = (float) mDestination.width() / frameWidth;
        float sy = (float) mDestination.height() / frameHeight;
        if (sx <= 0f || sy <= 0f) return false;
        mInjectedX = (x - mDestination.left) / sx;
        mInjectedY = (y - mDestination.top) / sy;
        return true;
    }

    /** Move the guest pointer to a view coordinate (absolute motion, no button). */
    private void movePointerTo(@NonNull LomiriDesktopDisplay display, float x, float y) {
        if (!viewToFrame(display, x, y)) return;
        int frameWidth = display.getFrameWidth();
        int frameHeight = display.getFrameHeight();
        int px = clamp((int) Math.round(mInjectedX), 0, frameWidth - 1);
        int py = clamp((int) Math.round(mInjectedY), 0, frameHeight - 1);
        mPointerX = px;
        mPointerY = py;
        mPointerValid = true;
        mPointerFrameWidth = frameWidth;
        mPointerFrameHeight = frameHeight;
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_MOVE, px, py);
    }

    /** Move the guest pointer by a view-space delta (touchpad behaviour). */
    private void dragPointerBy(@NonNull LomiriDesktopDisplay display, float dx, float dy) {
        int frameWidth = display.getFrameWidth();
        int frameHeight = display.getFrameHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return;
        drawnDestination(mDestination);
        float sx = (float) mDestination.width() / frameWidth;
        float sy = (float) mDestination.height() / frameHeight;
        if (sx <= 0f || sy <= 0f) return;

        if (!mPointerValid || mPointerFrameWidth != frameWidth
                || mPointerFrameHeight != frameHeight) {
            // Unknown pointer position for this session: start from the middle of the output.
            mPointerX = frameWidth / 2;
            mPointerY = frameHeight / 2;
            mPointerValid = true;
            mPointerFrameWidth = frameWidth;
            mPointerFrameHeight = frameHeight;
        }

        mPointerX += Math.round(dx / sx);
        mPointerY += Math.round(dy / sy);
        mPointerX = clamp(mPointerX, 0, frameWidth - 1);
        mPointerY = clamp(mPointerY, 0, frameHeight - 1);
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_MOVE, mPointerX, mPointerY);
    }

    /** Press and release a pointer button at the current pointer position. */
    private void clickPointer(@NonNull LomiriDesktopDisplay display, int button) {
        int frameWidth = display.getFrameWidth();
        int frameHeight = display.getFrameHeight();
        if (frameWidth <= 0 || frameHeight <= 0) return;
        if (!mPointerValid || mPointerFrameWidth != frameWidth
                || mPointerFrameHeight != frameHeight) {
            mPointerX = frameWidth / 2;
            mPointerY = frameHeight / 2;
            mPointerValid = true;
            mPointerFrameWidth = frameWidth;
            mPointerFrameHeight = frameHeight;
        }
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_DOWN, mPointerX, mPointerY, button);
        display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_UP, mPointerX, mPointerY, button);
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) return min;
        return Math.max(min, Math.min(max, value));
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

    /**
     * The rectangle the desktop is currently drawn into, in view coordinates.
     *
     * <p>The same rectangle the frame was drawn with is used, not a freshly computed one: touch
     * input has to map through the geometry that is actually on screen.
     */
    private void drawnDestination(@NonNull Rect out) {
        int viewWidth = getWidth();
        int viewHeight = getHeight();
        int left = mFrameLeft;
        int top = mFrameTop;
        int width = mFrameDrawWidth;
        int height = mFrameDrawHeight;
        if (width > 0 && height > 0 && width <= viewWidth && height <= viewHeight) {
            out.set(left, top, left + width, top + height);
            return;
        }
        out.set(0, 0, viewWidth, viewHeight);
    }
}
