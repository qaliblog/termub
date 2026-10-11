package com.termux.app.desktop;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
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

    private static final long FRAME_INTERVAL_MS = 16;
    /** After this long with no frames, slow the poll loop down to save battery. */
    private static final long IDLE_INTERVAL_MS = 100;
    /** Delay before the view says anything about missing frames. */
    private static final long NOTICE_DELAY_MS = 4000;
    /** Diagnostics: the first few frames/notices and then every {@link #FRAME_LOG_EVERY}. */
    private static final int FRAME_LOG_EVERY = 300;

    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint mNoticePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mBackdropPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect mSource = new Rect();
    private final Rect mDestination = new Rect();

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
    }

    public void setDisplay(LomiriDesktopDisplay display) {
        mDisplay = display;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startRenderThread();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopRenderThread();
        super.onDetachedFromWindow();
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
                // current producer state (and so a notice drawn before the view was laid out is
                // not the last thing the user sees).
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

        frameDestination(width, height, frame.getWidth(), frame.getHeight(), mDestination);
        int drawWidth = Math.max(1, mDestination.width());
        int drawHeight = Math.max(1, mDestination.height());

        synchronized (mFrameLock) {
            if (mScratchFrame == null || mScratchFrame.getWidth() != drawWidth
                    || mScratchFrame.getHeight() != drawHeight) {
                mScratchFrame = Bitmap.createBitmap(drawWidth, drawHeight, Bitmap.Config.ARGB_8888);
                mScaledFrame = null;
            }
            Bitmap scratch = mScratchFrame;
            if (scratch == null) return false;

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
                frameDestination(viewWidth, viewHeight, frame.getWidth(), frame.getHeight(),
                    mDestination);
                mFrameLeft = mDestination.left;
                mFrameTop = mDestination.top;
                mFrameDrawWidth = mDestination.width();
                mFrameDrawHeight = mDestination.height();
                mStagedViewWidth = viewWidth;
                mStagedViewHeight = viewHeight;
            }
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(frame, mFrameLeft, mFrameTop, null);
            mFramesPresented++;
            if (mFramesPresented <= 3) {
                Log.i(LOG_TAG, "Drew frame " + mFramesPresented + " at " + mFrameLeft + ","
                    + mFrameTop + " " + mFrameDrawWidth + "x" + mFrameDrawHeight + " in a "
                    + viewWidth + "x" + viewHeight + " view");
            }
            // A restarted session keeps the previous desktop on screen (see stageFrame); say so
            // over it rather than leaving the user to wonder why the screen looks like the old
            // orientation for a while.
            if (mDisplay != null && mDisplay.isNewSessionPending()) {
                if (mPendingSince == 0) mPendingSince = SystemClock.elapsedRealtime();
                long waiting = SystemClock.elapsedRealtime() - mPendingSince;
                if (waiting >= NOTICE_DELAY_MS) {
                    drawNotice(canvas, mDisplay, displayState(mDisplay), waiting / 1000, true);
                    return;
                }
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
                    + frame.getHeight() + " view content, centre pixel 0x" + Integer.toHexString(centre) + ")");
            }
            return;
        }

        LomiriDesktopDisplay display = mDisplay;
        if (display == null) return;

        long seconds = (SystemClock.elapsedRealtime() - mStartedAt) / 1000;
        if (SystemClock.elapsedRealtime() - mStartedAt < NOTICE_DELAY_MS) return;

        int state = display.getProducerState();
        if (mNoticesLogged < 2) {
            mNoticesLogged++;
            Log.i(LOG_TAG, "No frame to draw yet (producer state " + state + ")");
        }
        drawNotice(canvas, display, state, seconds, false);
    }

    private static int displayState(LomiriDesktopDisplay display) {
        return display.getProducerState();
    }

    /**
     * Show why there is no frame yet: the producer's state, how long the desktop has been starting,
     * and its own last log lines when it has failed.
     *
     * @param overFrame true when a desktop is still on screen behind the notice (a rotation
     *                  restart): the canvas is then dimmed rather than cleared, so the notice
     *                  reads as a status line over the desktop instead of replacing it with a
     *                  black screen.
     */
    private void drawNotice(@NonNull Canvas canvas, @NonNull LomiriDesktopDisplay display, int state,
                            long seconds, boolean overFrame) {
        float textSize = Math.max(22f, Math.min(canvas.getWidth(), canvas.getHeight()) / 24f);
        mNoticePaint.setTextSize(textSize);
        if (overFrame) {
            mBackdropPaint.setColor(0xC0000000);
            float height = Math.min(canvas.getHeight(), textSize * 4.5f);
            canvas.drawRect(0, 0, canvas.getWidth(), height, mBackdropPaint);
        } else {
            canvas.drawColor(Color.BLACK);
        }

        float x = textSize;
        float y = textSize * 2f;
        float lineHeight = textSize * 1.35f;
        float maxWidth = canvas.getWidth() - 2f * x;
        for (String line : noticeLines(display, state, seconds, maxWidth, overFrame)) {
            canvas.drawText(line, x, y, mNoticePaint);
            y += lineHeight;
            if (y > canvas.getHeight() - textSize) break;
        }
    }

    private List<String> noticeLines(@NonNull LomiriDesktopDisplay display, int state,
                                     long seconds, float maxWidth, boolean overFrame) {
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
        if (state == LomiriDesktopDisplay.STATE_STREAMING) {
            lines.add("The guest is rendering, but no frame has reached this view yet.");
            lines.add("Check the app log (LomiriDesktopDisplay) for the reason.");
            return lines;
        }
        if (overFrame) {
            lines.add("Restarting the desktop for this screen orientation (" + seconds + "s)...");
            lines.add("The desktop above is the previous frame, kept on screen while Mir and the");
            lines.add("Lomiri shell come back up at the new size.");
            return lines;
        }
        lines.add("TermDeb desktop is starting (" + seconds + "s)...");
        lines.add("Entering Debian, starting Mir and the Lomiri shell. The first frame can");
        lines.add("take a while; this screen fills in as soon as it arrives.");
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

    /**
     * Where to draw the staged frame: scaled to fill the whole view while the surface is waiting
     * for a restarted session at the new size, and letterboxed (aspect preserved) otherwise.
     *
     * <p>Filling is what keeps a rotation readable. The frame that is on screen during a restart
     * was rendered for the *previous* orientation, so letterboxing it into the new one puts a
     * portrait desktop in a strip in the middle of a landscape screen - which is exactly the
     * "rotation only half works" symptom this avoids. Stretching it is a few seconds of slightly
     * wrong proportions, and then the restarted guest publishes a frame that matches the surface
     * exactly.
     */
    private void frameDestination(int viewWidth, int viewHeight, int frameWidth, int frameHeight, Rect out) {
        if (mDisplay != null && mDisplay.isNewSessionPending()) {
            out.set(0, 0, viewWidth, viewHeight);
        } else {
            computeDestination(viewWidth, viewHeight, frameWidth, frameHeight, out);
        }
    }

    /** Letterbox the frame into the view, preserving the desktop aspect ratio. */
    private static void computeDestination(int viewWidth, int viewHeight, int frameWidth, int frameHeight,
                                           Rect out) {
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
     * input has to map through the geometry that is actually on screen, and during a restart that
     * is the filled (stretched) rectangle rather than a letterboxed one.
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

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        LomiriDesktopDisplay display = mDisplay;
        if (display == null || !display.hasInputClient()) return super.onTouchEvent(event);

        int viewWidth = getWidth();
        int viewHeight = getHeight();
        if (viewWidth <= 0 || viewHeight <= 0) return true;

        // Map view coordinates into the letterboxed frame rectangle, then into frame pixels.
        float eventX = event.getX();
        float eventY = event.getY();

        int frameWidth = display.getFrameWidth();
        int frameHeight = display.getFrameHeight();
        if (frameWidth > 0 && frameHeight > 0) {
            drawnDestination(mDestination);
            float scale = (float) mDestination.width() / frameWidth;
            if (scale <= 0f) return true;
            eventX = (eventX - mDestination.left) / scale;
            eventY = (eventY - mDestination.top) / scale;
        }

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_DOWN, eventX, eventY);
                return true;
            case MotionEvent.ACTION_MOVE:
                display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_MOVE, eventX, eventY);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                display.sendTouch(LomiriDesktopDisplay.TOUCH_ACTION_UP, eventX, eventY);
                return true;
            default:
                return true;
        }
    }
}
