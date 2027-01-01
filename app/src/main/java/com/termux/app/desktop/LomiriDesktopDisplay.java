package com.termux.app.desktop;

import android.graphics.Bitmap;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayDeque;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Client side of the TermUB desktop display bridge.
 *
 * <p>The Lomiri/Mir compositor runs inside the packaged Ubuntu 26.04 LTS guest. A small
 * guest program ({@code termub-mir-bridge}) captures the compositor output with the
 * Wayland {@code wlr-screencopy} protocol and writes raw frames into a shared memory
 * mapped file in the app data directory (which proot bind-mounts into the guest).
 * This class maps that same file from the Android side and hands frames to the
 * {@link LomiriDesktopView} for presentation on the app surface.
 *
 * <p>Input travels the other way over an abstract {@code AF_UNIX} socket owned by this
 * class; the guest bridge connects and injects the events into Mir using the Wayland
 * virtual keyboard/pointer protocols.
 *
 * <p>This is deliberately <b>not</b> VNC or any other remote-desktop protocol: frames
 * are exchanged through local shared memory and input through a local socket, with no
 * network transport and no frame encoding.
 *
 * <p>Shared framebuffer file layout (little-endian, 48-byte header):
 * <pre>
 *   uint32 magic    = 0x42464454 ("TDFB")
 *   uint32 version  = 2
 *   uint32 width    frame width  (px)
 *   uint32 height   frame height (px)
 *   uint32 stride   bytes per row
 *   uint32 format   = 1 (ARGB_8888, Android Bitmap word order)
 *   uint32 seq      incremented by the guest on every completed frame
 *   uint32 flags    bit 0 = producer ready, bit 1 = producer stalled
 *                   (compositor not answering capture requests), bit 2 = producer failed
 *   uint32 dirty_x  bounding box of pixels changed by this frame
 *   uint32 dirty_y
 *   uint32 dirty_w
 *   uint32 dirty_h
 * </pre>
 * followed by {@code height * stride} pixel bytes.
 */
public final class LomiriDesktopDisplay {

    private static final String LOG_TAG = "LomiriDesktopDisplay";

    public static final String FB_FILE_NAME = "fb.buf";
    /** Abstract AF_UNIX socket the guest bridge connects to for injected input. */
    public static final String INPUT_SOCKET_NAME = "termub-desktop-input";

    public static final int MAGIC = 0x42464454;
    public static final int VERSION = 2;
    public static final int FORMAT_ARGB_8888 = 1;
    public static final int HEADER_SIZE = 48;

    // Header offsets (little-endian).
    private static final int OFF_MAGIC = 0;
    private static final int OFF_VERSION = 4;
    private static final int OFF_WIDTH = 8;
    private static final int OFF_HEIGHT = 12;
    private static final int OFF_STRIDE = 16;
    private static final int OFF_FORMAT = 20;
    private static final int OFF_SEQ = 24;
    private static final int OFF_FLAGS = 28;
    private static final int OFF_DIRTY_X = 32;
    private static final int OFF_DIRTY_Y = 36;
    private static final int OFF_DIRTY_W = 40;
    private static final int OFF_DIRTY_H = 44;

    public static final int FLAG_PRODUCER_READY = 0x1;
    /** The producer is running but the compositor is not producing frames. */
    public static final int FLAG_PRODUCER_STALLED = 0x2;
    /** The producer gave up; {@link #getProducerReason()} says why. */
    public static final int FLAG_PRODUCER_ERROR = 0x4;

    /**
     * How recently the guest producer must have written the framebuffer for the header it
     * left there to be trusted. A running producer publishes a frame many times a second.
     */
    private static final long PRODUCER_FRESHNESS_MS = 30_000L;

    /** Producer states, as reported through the shared header. */
    public static final int STATE_STARTING = 0;
    public static final int STATE_STREAMING = 1;
    public static final int STATE_STALLED = 2;
    public static final int STATE_ERROR = 3;

    // Input record layout (little-endian, 24 bytes). Mirrored in termub-mir-bridge.c.
    public static final int INPUT_TYPE_TOUCH = 1;
    public static final int INPUT_TYPE_KEY = 2;
    public static final int INPUT_TYPE_TEXT = 3;
    public static final int INPUT_TYPE_SCROLL = 4;
    /** Ask the bridge to capture a frame now without injecting any input (host-side UI changes). */
    public static final int INPUT_TYPE_WAKE = 5;

    public static final int TOUCH_ACTION_DOWN = 0;
    public static final int TOUCH_ACTION_MOVE = 1;
    public static final int TOUCH_ACTION_UP = 2;

    /** Linux input (evdev) button codes for pointer clicks, carried in a touch record's code. */
    public static final int POINTER_BUTTON_LEFT = 0x110;
    public static final int POINTER_BUTTON_RIGHT = 0x111;
    public static final int POINTER_BUTTON_MIDDLE = 0x112;

    public static final int INPUT_RECORD_SIZE = 24;

    private final File mFramebufferFile;
    private final int mMaxWidth;
    private final int mMaxHeight;

    /**
     * The geometry published in the header - the size the guest renders at.
     *
     * <p>Deliberately separate from {@link #mMaxWidth}/{@link #mMaxHeight}: those only bound
     * what the mapping can hold, and the mapping has to cover every size the window can take
     * (both orientations of the screen, in one mapping that survives a rotation). The desktop
     * itself always renders at exactly the size it is shown in, so that it fills the window
     * edge to edge instead of being letterboxed into it as a small centred card.
     */
    private int mGeometryWidth;
    private int mGeometryHeight;

    private RandomAccessFile mRandomAccessFile;
    private FileChannel mChannel;
    private MappedByteBuffer mMap;
    private ByteBuffer mHeader;
    private ByteBuffer mPixels;
    /** Direct view of the mapped pixels used by the GPU presenter (no Bitmap copy). */
    @Nullable
    private ByteBuffer mGlPixels;

    /**
     * Two bitmaps alternate as the published frame.
     *
     * <p>The view draws the returned bitmap directly (no second full-size copy); alternating
     * means the bitmap handed to the view is never the one being filled for the next frame, so a
     * hardware-accelerated draw that uploads it asynchronously still sees complete pixels.
     */
    private Bitmap mFrame;
    private Bitmap mFrameBack;
    private int mFrameWidth;
    private int mFrameHeight;
    private int mLastSeq = -1;
    /** Polls seen since the producer's sequence number last moved. */
    private int mUnchangedPolls;
    @Nullable
    private String mLastRejectReason;

    /**
     * Set when a guest session is (re)started at a new geometry: until the new session's
     * first real frame arrives, the caller is showing the frame of the session that was
     * replaced - at a geometry that no longer matches the surface. The view uses this to
     * scale that frame to fill the new surface instead of letterboxing it into a strip in
     * the middle of the screen, which is what a rotation used to look like.
     */
    private volatile boolean mNewSessionPending;

    /** How many consecutive all-black frames were skipped while waiting for the new session. */
    private int mSkippedBlankFrames;

    /** Reused descriptor handed to the GPU presenter; valid until its next poll. */
    public static final class GlFrame {
        public int width;
        public int height;
        public int stride;
        public int x;
        public int y;
        public int w;
        public int h;
        public boolean fullFrame;
        public ByteBuffer pixels;
    }

    private final GlFrame mGlFrame = new GlFrame();

    /** Elapsed-realtime origin for lightweight startup-stage milestone logs. */
    private final long mStartupT0 = SystemClock.elapsedRealtime();
    private LocalServerSocket mInputServer;
    private volatile LocalSocket mInputClient;
    private volatile OutputStream mInputOut;
    /**
     * Called after an input record is written to the guest. The view uses this to wake its
     * frame-poll loop right away instead of waiting out an idle poll interval, so slowing
     * the poll loop down while the desktop is idle does not add input latency.
     */
    private volatile Runnable mInputListener;
    /** Whether the "no bridge connected" warning has been logged for the current outage. */
    private boolean mLoggedMissingInput;
    private Thread mInputAcceptThread;

    public LomiriDesktopDisplay(File runtimeDir, int maxWidth, int maxHeight) {
        mFramebufferFile = new File(runtimeDir, FB_FILE_NAME);
        mMaxWidth = maxWidth;
        mMaxHeight = maxHeight;
        // Provisional: replaced by the real window size (setGeometry) before a session starts.
        mGeometryWidth = maxWidth;
        mGeometryHeight = maxHeight;
    }

    public static File runtimeDir(File appFilesDir) {
        return new File(appFilesDir, "termub-desktop");
    }

    /** Elapsed-realtime timestamp when the desktop display bridge was created. */
    public long getStartupT0() {
        return mStartupT0;
    }

    // ---------------------------------------------------------------------------------------------
    // Framebuffer
    // ---------------------------------------------------------------------------------------------

    /**
     * Create/truncate the shared framebuffer file, publish an initial header describing the
     * geometry limits for the guest producer, and map it read/write.
     */
    public synchronized void open() throws IOException {
        if (mMap != null) return;

        File parent = mFramebufferFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory())
            throw new IOException("Could not create desktop runtime dir: " + parent);

        long length = (long) HEADER_SIZE + (long) mMaxWidth * mMaxHeight * 4;
        mRandomAccessFile = new RandomAccessFile(mFramebufferFile, "rw");
        if (mRandomAccessFile.length() != length) mRandomAccessFile.setLength(length);
        mChannel = mRandomAccessFile.getChannel();
        mMap = mChannel.map(FileChannel.MapMode.READ_WRITE, 0, length);
        mMap.order(ByteOrder.LITTLE_ENDIAN);

        mHeader = mMap.duplicate();
        mHeader.order(ByteOrder.LITTLE_ENDIAN);
        mPixels = mMap.duplicate();
        mPixels.order(ByteOrder.nativeOrder());
        mGlPixels = mMap.duplicate();

        // A guest session may already be running (this Activity can be recreated at
        // any time: a configuration change, or the user coming back from the
        // terminal). Its header is live state - the geometry it started with, the
        // frame counter and the producer flags - so it is left untouched. Zeroing it
        // here would drop the producer's "ready" flag and the view would never present
        // another frame. The header is (re)initialised when a new guest session is started
        // (setGeometry() before the first one, beginNewSession() for every restart).
        // guest session is actually being started.
        boolean producerHeader = mHeader.getInt(0) == MAGIC && mHeader.getInt(4) == VERSION;
        if (producerHeader) {
            // A live producer's header is kept, but only while the geometry it describes
            // actually fits this mapping: an Activity re-created with different display
            // metrics would otherwise map a file smaller than the frame it is asked to
            // read, and every frame would be rejected as out of range.
            int width = mHeader.getInt(8);
            int height = mHeader.getInt(12);
            int stride = mHeader.getInt(16);
            long needed = (long) HEADER_SIZE + (long) height * stride;
            // The mapping is a flat byte array that covers both orientations of the screen.
            // A frame is stored contiguously (height rows of stride bytes), so the only real
            // constraint is that its byte size fits the mapping - not that each dimension is
            // individually within the max. A portrait geometry whose height exceeds mMaxHeight
            // is fine when its area does, because mMaxWidth*mMaxHeight is the capacity of the
            // larger*smaller landscape mapping, and a portrait frame's area can be smaller.
            if (width <= 0 || height <= 0 || stride < width * 4 || needed > length) {
                Log.w(LOG_TAG, "Discarding a producer header that does not fit this mapping: "
                    + width + "x" + height + " stride=" + stride);
                producerHeader = false;
            } else {
                // The geometry the running session started with: adopting it lets the Activity
                // compare it against the current window size and restart the desktop when the
                // window has changed (rotation) while it was away.
                mGeometryWidth = width;
                mGeometryHeight = height;
            }
        }
        // A header left behind by a session that has since died describes pixels nobody will
        // ever update again. Presenting them - and the last frame of a session that died
        // while the compositor was serving black is itself black - paints an unexplained
        // black screen over a guest that has not even started, which is exactly what makes a
        // broken desktop indistinguishable from one that is still coming up.
        if (producerHeader && !producerWasWritingRecently()) {
            Log.i(LOG_TAG, "Discarding a stale producer header: the framebuffer has not been "
                + "written for more than " + (PRODUCER_FRESHNESS_MS / 1000) + "s");
            producerHeader = false;
        }

        if (!producerHeader) publishHeader();

        Log.i(LOG_TAG, "Framebuffer mapped: " + mFramebufferFile + " (" + length + " bytes)"
            + (producerHeader ? ", keeping the running producer's header" : ""));
    }

    /**
     * Whether the guest producer has written the framebuffer recently enough for its header
     * to describe a session that is still alive. A live producer re-captures and re-publishes
     * a frame many times a second, so the file's modification time follows it closely; a
     * producer that has stopped leaves it frozen at the moment it died.
     */
    private boolean producerWasWritingRecently() {
        long lastWrite = mFramebufferFile.lastModified();
        return lastWrite > 0 && System.currentTimeMillis() - lastWrite <= PRODUCER_FRESHNESS_MS;
    }

    /**
     * Publish the initial header (geometry, zero frame counter, no flags) so the guest
     * bridge can pick a matching output size. Called for a brand new framebuffer and by
     * {@link #beginNewSession(int, int)} (or before the very first session is started).
     */
    private void publishHeader() {
        if (mHeader == null) return;
        mHeader.putInt(OFF_MAGIC, MAGIC);
        // The header carries the geometry the guest should render at (not the mapping's
        // capacity): the desktop is rendered at the size it is shown in, and the frame is
        // then a 1:1 copy of that area rather than a card letterboxed into the window.
        mHeader.putInt(OFF_VERSION, VERSION);
        mHeader.putInt(OFF_WIDTH, mGeometryWidth);
        mHeader.putInt(OFF_HEIGHT, mGeometryHeight);
        mHeader.putInt(OFF_STRIDE, mGeometryWidth * 4);
        mHeader.putInt(OFF_FORMAT, FORMAT_ARGB_8888);
        mHeader.putInt(OFF_SEQ, 0);
        mHeader.putInt(OFF_FLAGS, 0);
        mHeader.putInt(OFF_DIRTY_X, 0);
        mHeader.putInt(OFF_DIRTY_Y, 0);
        mHeader.putInt(OFF_DIRTY_W, mGeometryWidth);
        mHeader.putInt(OFF_DIRTY_H, mGeometryHeight);
    }

    /**
     * Publish the size the guest session should render at - the size of the area the desktop
     * is shown in, so that the desktop fills it 1:1 instead of being letterboxed into it.
     *
     * <p>Only valid <b>before</b> a guest session is started: the compositor fixes its output
     * size once, while it starts, from the geometry published here. Like
     * {@link #setGeometry(int, int)} this rewrites the whole header (the guest re-publishes its own
     * frame counter and flags as it comes up), so it must not be called under a live producer.
     *
     * @return whether the geometry was accepted (it has to fit this mapping).
     */
    public synchronized boolean setGeometry(int width, int height) {
        if (width <= 0 || height <= 0) {
            Log.w(LOG_TAG, "Ignoring unusable desktop geometry " + width + "x" + height);
            return false;
        }
        // The mapping is a flat byte array (header + maxWidth*maxHeight*4 pixel bytes),
        // and a frame is stored contiguously (height rows of width*4 bytes). A frame fits
        // as long as its pixel count does not exceed the mapping's pixel capacity, so a
        // portrait geometry whose height exceeds mMaxHeight is still fine when its area
        // fits. This lets the desktop render in the current orientation instead of being
        // locked to the max*min landscape geometry that the mapping was sized for.
        long framePixels = (long) width * height;
        long mapPixels = (long) mMaxWidth * mMaxHeight;
        if (framePixels > mapPixels) {
            Log.w(LOG_TAG, "Desktop geometry " + width + "x" + height
                + " does not fit the mapping (max " + mMaxWidth + "x" + mMaxHeight + ")");
            return false;
        }
        if (width == mGeometryWidth && height == mGeometryHeight) return true;
        mGeometryWidth = width;
        mGeometryHeight = height;
        if (mHeader != null) publishHeader();
        Log.i(LOG_TAG, "Desktop geometry set to " + width + "x" + height);
        return true;
    }

    /** The geometry a guest session renders at (as published in the header). */
    public synchronized int getGeometryWidth() {
        return mGeometryWidth;
    }

    /** The geometry a guest session renders at (as published in the header). */
    public synchronized int getGeometryHeight() {
        return mGeometryHeight;
    }

    /**
     * Ask the guest's outer Mir server to resize its virtual output in place, without
     * restarting the desktop session. The patched virtual display platform (`mir-virtual-resize`)
     * watches this runtime directory and applies `resize WxH` as a live display configuration
     * change; the nested Lomiri shell and the bridge follow the new output size. The request is
     * written to a temporary file and renamed into place so the watcher never reads a partial
     * request.
     *
     * @return whether the request was written (the caller waits for the frame size to change).
     */
    public boolean requestOutputResize(int width, int height) {
        File parent = mFramebufferFile.getParentFile();
        if (parent == null || width <= 0 || height <= 0) return false;
        File tmp = new File(parent, "display-resize.tmp");
        File dst = new File(parent, "display-resize");
        byte[] request = ("resize " + width + "x" + height + "\n")
            .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        try {
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(request);
                out.flush();
            }
            if (tmp.renameTo(dst)) return true;
            // Rename can fail on a filesystem that does not replace an existing destination:
            // removing the old request first is still atomic enough for the watcher.
            if (dst.exists() && !dst.delete()) {
                Log.w(LOG_TAG, "Could not replace the live resize request " + dst);
            }
            return tmp.renameTo(dst);
        } catch (IOException e) {
            Log.w(LOG_TAG, "Could not write the live resize request", e);
            return false;
        }
    }

    /**
     * Whether the focused desktop application currently has an active text input.
     *
     * <p>The guest's text-input focus helper (installed as /usr/bin/maliit6-server and
     * started by the session script) binds the nested Lomiri compositor's input-method
     * protocol and writes a one-byte state file in the shared runtime directory: "1"
     * when a terminal or a text field has focus, "0" for the wallpaper, launcher, app
     * icons and non-text controls. Treat a missing or unreadable file as inactive.
     */
    public boolean isTextInputActive() {
        File parent = mFramebufferFile.getParentFile();
        if (parent == null) return false;
        File stateFile = new File(parent, "text-input");
        try (BufferedReader reader = new BufferedReader(new FileReader(stateFile))) {
            String line = reader.readLine();
            return line != null && line.trim().startsWith("1");
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * Whether the guest pointer position lies inside the focused application's client area.
     *
     * <p>The patched Lomiri Stage publishes the focused app window's client rectangle to
     * {@code focus.ini} in the shared runtime directory. Combining this with
     * {@link #isTextInputActive()} lets the host open the keyboard only when a tap lands on a
     * real text-input component inside a focused app window, and not when it lands on the
     * wallpaper, launcher strip, panel or an icon (even if a background app still has an
     * active text input).
     */
    public boolean isPointInFocusedWindow(int x, int y) {
        File parent = mFramebufferFile.getParentFile();
        if (parent == null) return false;
        File focusFile = new File(parent, "focus.ini");
        boolean valid = false;
        float appX = 0f, appY = 0f, appWidth = 0f, appHeight = 0f;
        try (BufferedReader reader = new BufferedReader(new FileReader(focusFile))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String key = line.substring(0, eq).trim();
                String value = line.substring(eq + 1).trim();
                switch (key) {
                    case "valid":
                        valid = value.equals("true") || value.equals("1");
                        break;
                    case "appX":
                        appX = Float.parseFloat(value);
                        break;
                    case "appY":
                        appY = Float.parseFloat(value);
                        break;
                    case "appWidth":
                        appWidth = Float.parseFloat(value);
                        break;
                    case "appHeight":
                        appHeight = Float.parseFloat(value);
                        break;
                    default:
                        break;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        if (!valid || appWidth <= 0f || appHeight <= 0f) return false;
        return x >= appX && x < appX + appWidth && y >= appY && y < appY + appHeight;
    }

    /**
     * Whether a new guest session is being started and the surface still shows the previous
     * session's frame (see {@link #mNewSessionPending}).
     */
    public boolean isNewSessionPending() {
        return mNewSessionPending;
    }

    /**
     * Whether a frame of this size fits the shared framebuffer this display maps.
     *
     * <p>The mapping is a flat byte array ({@code header + maxWidth*maxHeight*4} pixel bytes) and
     * a frame is stored contiguously, so a portrait frame whose height exceeds maxHeight is still
     * fine as long as its pixel count does not exceed the mapping's capacity.
     */
    public synchronized boolean fitsGeometry(int width, int height) {
        return width > 0 && height > 0 && (long) width * height <= (long) mMaxWidth * mMaxHeight;
    }

    /**
     * Start a new guest session on a <b>brand new</b> framebuffer file.
     *
     * <p>Replacing the file rather than reusing it is what makes a restart (a rotation) safe. A
     * session that is being replaced may still have its bridge running for a while - a process the
     * app could not kill, or a kill that lost a race - and that bridge holds the old file mapped
     * and keeps publishing frames into it, laid out with the OLD geometry's row length. Writing
     * into a file nobody reads any more is harmless. Reusing the file put those stale frames into
     * the very bytes the NEW geometry describes, and the app then read them as
     * {@code height * newStride} bytes: it showed the left-hand part of each of the old rows, i.e.
     * a desktop occupying a fraction of the screen, which is exactly what a rotation used to look
     * like.
     *
     * <p>Only for the moment a new session is launched: the guest resolves the path when its bridge
     * starts, so the new session maps the new file, and its own header is published here first.
     *
     * @return whether the new framebuffer was created (the geometry has to fit this mapping).
     */
    public synchronized boolean beginNewSession(int width, int height) {
        if (!fitsGeometry(width, height)) {
            Log.w(LOG_TAG, "Not replacing the framebuffer: geometry " + width + "x" + height
                + " does not fit the mapping (max " + mMaxWidth + "x" + mMaxHeight + ")");
            return false;
        }
        closeFramebuffer();
        if (mFramebufferFile.exists() && !mFramebufferFile.delete())
            Log.w(LOG_TAG, "Could not remove the previous framebuffer " + mFramebufferFile
                + "; it is reused, so a producer that outlived its session can still be seen");
        mNewSessionPending = true;
        mSkippedBlankFrames = 0;
        mGeometryWidth = width;
        mGeometryHeight = height;
        try {
            open();
        } catch (IOException e) {
            Log.e(LOG_TAG, "Could not create the framebuffer for the new session", e);
            return false;
        }
        Log.i(LOG_TAG, "New framebuffer for a new guest session: " + width + "x" + height);
        return mMap != null;
    }

    public synchronized boolean isProducerReady() {
        return mHeader != null && (mHeader.getInt(28) & FLAG_PRODUCER_READY) != 0;
    }

    /**
     * What the guest producer is doing right now. A desktop that stays black is either
     * still starting, stalled, or failed; the states are published in the header so the
     * view can say which one it is instead of showing an unexplained black screen.
     */
    public synchronized int getProducerState() {
        if (mHeader == null) return STATE_STARTING;
        int flags = mHeader.getInt(28);
        if ((flags & FLAG_PRODUCER_ERROR) != 0) return STATE_ERROR;
        /* The producer's own frame counter, not ours: "streaming" means the guest is
           delivering frames, whether or not this side managed to present them. */
        if (mHeader.getInt(24) > 0) return STATE_STREAMING;
        if ((flags & FLAG_PRODUCER_STALLED) != 0) return STATE_STALLED;
        return STATE_STARTING;
    }

    /**
     * Why the guest producer is not delivering frames: the most relevant lines of the
     * producer's own log ({@code runtime/bridge.log}, written inside the guest), or
     * {@code null} when there is nothing to report yet.
     */
    @Nullable
    public String getProducerReason() {
        File runtimeDir = new File(mFramebufferFile.getParentFile(), "runtime");
        File log = new File(runtimeDir, "bridge.log");
        try {
            return tailOf(log, 3, 300);
        } catch (IOException e) {
            return null;
        }
    }

    /** Last {@code lines} non-empty lines of a log file, at most {@code maxChars} long. */
    @Nullable
    private static String tailOf(File file, int lines, int maxChars) throws IOException {
        if (!file.isFile()) return null;
        ArrayDeque<String> tail = new ArrayDeque<>();
        try (BufferedReader reader = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                tail.addLast(line);
                if (tail.size() > lines) tail.removeFirst();
            }
        }
        if (tail.isEmpty()) return null;
        StringBuilder out = new StringBuilder();
        for (String line : tail) {
            if (out.length() > 0) out.append('\n');
            out.append(line);
        }
        String text = out.toString();
        return text.length() > maxChars ? text.substring(text.length() - maxChars) : text;
    }

    /**
     * If the guest produced a new frame since the last call, copy it into a reused
     * {@link Bitmap} and return it, otherwise return {@code null}.
     */
    public synchronized int getFrameWidth() {
        return mFrameWidth;
    }

    public synchronized int getFrameHeight() {
        return mFrameHeight;
    }

    /**
     * The width the guest is rendering at, for input mapping.
     *
     * <p>Falls back to the geometry in the published header when no frame has been polled yet.
     * Input used to be dropped entirely until the first frame arrived (the frame size was 0), which
     * is why a tap during the come-up did nothing at all; the compositor already knows the size it
     * was started with, so the pointer can be positioned from the very first touch.
     */
    public synchronized int getInputWidth() {
        return mFrameWidth > 0 ? mFrameWidth : mGeometryWidth;
    }

    /** @see #getInputWidth() */
    public synchronized int getInputHeight() {
        return mFrameHeight > 0 ? mFrameHeight : mGeometryHeight;
    }

    /**
     * Forget which frame was last presented, so the next poll returns a full frame.
     * Used when the consumer changes (GPU presenter start, or fallback to the Bitmap path),
     * because a partial dirty-rect upload is only valid against the previous frame of the
     * same consumer.
     */
    public synchronized void resetPresentationCursor() {
        mLastSeq = -1;
        mUnchangedPolls = 0;
    }

    /**
     * Fetch the next frame for the GPU presenter without copying it into a Bitmap.
     *
     * <p>{@link GlFrame#pixels} is a direct view of the shared mapping positioned over the
     * pixels to upload: the whole frame on the first frame, after a geometry change, or
     * whenever sequence numbers were skipped (so changes from missed frames cannot be lost);
     * otherwise just the dirty rectangle published in the v2 header. Valid until the next call.
     */
    @Nullable
    public synchronized GlFrame pollFrameForGl() {
        if (mMap == null || mHeader == null || mGlPixels == null) {
            reject("the framebuffer is not mapped");
            return null;
        }
        if (mHeader.getInt(OFF_MAGIC) != MAGIC || mHeader.getInt(OFF_VERSION) != VERSION) {
            reject("the header is not a published framebuffer (magic 0x"
                + Integer.toHexString(mHeader.getInt(OFF_MAGIC))
                + ", version " + mHeader.getInt(OFF_VERSION) + ")");
            return null;
        }
        int seq = mHeader.getInt(OFF_SEQ);
        if (seq <= 0) {
            reject("the producer has not published a frame yet (seq " + seq + ")");
            return null;
        }
        if (seq == mLastSeq) {
            mUnchangedPolls++;
            if (mUnchangedPolls == 3000) {
                Log.i(LOG_TAG, "No new frame to present: producer sequence number is still "
                    + seq + " after " + mUnchangedPolls + " polls");
            }
            return null;
        }
        mUnchangedPolls = 0;

        int width = mHeader.getInt(OFF_WIDTH);
        int height = mHeader.getInt(OFF_HEIGHT);
        int stride = mHeader.getInt(OFF_STRIDE);
        int format = mHeader.getInt(OFF_FORMAT);
        if (format != FORMAT_ARGB_8888 || width <= 0 || height <= 0) {
            reject("the frame description is unusable (" + width + "x" + height
                + " format=" + format + ")");
            return null;
        }
        long frameBytes = (long) height * stride;
        long mapCapacity = (long) HEADER_SIZE + (long) mMaxWidth * mMaxHeight * 4;
        if (stride < (long) width * 4 || HEADER_SIZE + frameBytes > mapCapacity) {
            reject("the frame does not fit this mapping (" + width + "x" + height
                + " stride=" + stride + ", mapping " + mapCapacity + " bytes)");
            return null;
        }

        boolean dimsChanged = mFrameWidth != width || mFrameHeight != height;
        if (dimsChanged) {
            mFrameWidth = width;
            mFrameHeight = height;
            mGeometryWidth = width;
            mGeometryHeight = height;
            Log.i(LOG_TAG, "Frame surface: " + width + "x" + height);
        }

        if (mNewSessionPending && frameLooksBlankMapped(width, height, stride)) {
            mSkippedBlankFrames++;
            if (mSkippedBlankFrames == 1 || mSkippedBlankFrames == 900) {
                Log.i(LOG_TAG, "Not presenting an all-black frame from the starting guest "
                    + "(" + mSkippedBlankFrames + " so far); the previous desktop stays on screen");
            }
            return null;
        }
        mNewSessionPending = false;

        boolean full = mLastSeq < 0 || dimsChanged || seq != mLastSeq + 1;
        int dx = 0, dy = 0, dw = width, dh = height;
        if (!full) {
            dx = mHeader.getInt(OFF_DIRTY_X);
            dy = mHeader.getInt(OFF_DIRTY_Y);
            dw = mHeader.getInt(OFF_DIRTY_W);
            dh = mHeader.getInt(OFF_DIRTY_H);
            if (dx < 0 || dy < 0 || dw <= 0 || dh <= 0
                    || (long) dx + dw > width || (long) dy + dh > height) {
                full = true;
            }
        }
        if (full) {
            dx = 0;
            dy = 0;
            dw = width;
            dh = height;
        }

        int offset = HEADER_SIZE + dy * stride + dx * 4;
        int end = offset + (dh - 1) * stride + dw * 4;
        if (offset < HEADER_SIZE || end <= offset || end > mapCapacity
                || end > mGlPixels.capacity()) {
            reject("the dirty rectangle does not fit the mapping (" + dw + "x" + dh
                + " at " + dx + "," + dy + ")");
            return null;
        }
        mGlPixels.clear();
        mGlPixels.position(offset);
        mGlPixels.limit(end);

        GlFrame frame = mGlFrame;
        frame.width = width;
        frame.height = height;
        frame.stride = stride;
        frame.x = dx;
        frame.y = dy;
        frame.w = dw;
        frame.h = dh;
        frame.fullFrame = full;
        frame.pixels = mGlPixels;
        mLastSeq = seq;
        return frame;
    }

    /** Blank-frame check directly on the mapped pixels (no Bitmap allocation). */
    private boolean frameLooksBlankMapped(int width, int height, int stride) {
        for (int row = 0; row < 3; row++) {
            int y = Math.min(height - 1, (int) ((row + 0.5f) * height / 3f));
            for (int column = 0; column < 3; column++) {
                int x = Math.min(width - 1, (int) ((column + 0.5f) * width / 3f));
                int offset = HEADER_SIZE + y * stride + x * 4;
                if ((mMap.getInt(offset) & 0x00FFFFFF) != 0) return false;
            }
        }
        return true;
    }

    @Nullable
    public synchronized Bitmap pollFrame() {
        if (mMap == null) {
            reject("the framebuffer is not mapped");
            return null;
        }
        if (mHeader.getInt(0) != MAGIC || mHeader.getInt(4) != VERSION) {
            reject("the header is not a published framebuffer (magic 0x" + Integer.toHexString(mHeader.getInt(0))
                + ", version " + mHeader.getInt(4) + ")");
            return null;
        }

        // A frame is identified by its sequence number, not by the producer's "ready"
        // flag. That flag is published once, when the bridge opens the framebuffer, and
        // the app clears the header before starting a session (beginNewSession): any
        // producer that was already running then keeps writing frames that carry no
        // flag at all, and requiring the flag made the view ignore every one of them - a
        // black screen over a guest that was rendering perfectly well. The sequence
        // number is what really proves a frame is there: the producer publishes it only
        // after the pixels are complete.
        int seq = mHeader.getInt(24);
        /* The producer publishes seq == 0 with an untouched (all zero) framebuffer.
           Presenting that would paint a black desktop over the previous frame and
           make a starting or broken guest look like a black screen. */
        if (seq <= 0) {
            reject("the producer has not published a frame yet (seq " + seq + ")");
            return null;
        }
        if (seq == mLastSeq) {
            /* The header publishes a new sequence number on every completed frame, so a
               sequence number that never advances means this side is not seeing the
               producer's writes at all - not that the desktop is idle. Saying so is the
               difference between "waiting for the guest" and "presenting a frozen file".

               This side polls far faster than the guest publishes (the guest is a software
               compositor on llvmpipe), so an unchanged sequence number is the normal case for
               most polls: report it only at the first poll and then rarely, instead of once per
               poll, which used to write hundreds of lines a second. */
            mUnchangedPolls++;
            if (mUnchangedPolls == 3000) {
                Log.i(LOG_TAG, "No new frame to present: producer sequence number is still "
                    + seq + " after " + mUnchangedPolls + " polls");
            }
            return null;
        }
        mUnchangedPolls = 0;

        int width = mHeader.getInt(8);
        int height = mHeader.getInt(12);
        int stride = mHeader.getInt(16);
        int format = mHeader.getInt(20);
        if (format != FORMAT_ARGB_8888 || width <= 0 || height <= 0) {
            reject("the frame description is unusable (" + width + "x" + height
                + " format=" + format + ")");
            return null;
        }

        long frameBytes = (long) height * stride;
        long mapCapacity = (long) HEADER_SIZE + (long) mMaxWidth * mMaxHeight * 4;
        if (stride < (long) width * 4 || HEADER_SIZE + frameBytes > mapCapacity) {
            reject("the frame does not fit this mapping (" + width + "x" + height
                + " stride=" + stride + ", mapping " + mapCapacity + " bytes)");
            return null;
        }

        if (mFrame == null || mFrameWidth != width || mFrameHeight != height) {
            mFrame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            mFrameBack = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            mFrameWidth = width;
            mFrameHeight = height;
            // A live output resize changes the geometry the producer publishes in place, so
            // keep the geometry accessors (and the input coordinate bounds) in step with it.
            mGeometryWidth = width;
            mGeometryHeight = height;
            Log.i(LOG_TAG, "Frame surface: " + width + "x" + height);
        }

        // Fill the spare bitmap, then publish it: the one the view is drawing stays untouched.
        Bitmap target = mFrameBack != null ? mFrameBack : mFrame;
        mPixels.clear();
        mPixels.position(HEADER_SIZE);
        mPixels.limit((int) (HEADER_SIZE + frameBytes));
        try {
            target.copyPixelsFromBuffer(mPixels);
        } catch (RuntimeException e) {
            Log.w(LOG_TAG, "copyPixelsFromBuffer failed", e);
            return null;
        }

        /* A session that has just been restarted publishes black frames before its shell has
           drawn anything: the compositor, the bridge and the shell all start at once, and the
           first captures are of an empty scene. Presenting those would replace the desktop the
           user was looking at with a black screen for the whole come-up (measured on the
           device: this is what made a rotation flash black before the desktop reappeared).
           While a fresh session is pending, a frame that is entirely black is therefore
           skipped, and the previous session's frame stays on screen until the new desktop has
           actually drawn something. */
        if (mNewSessionPending && frameLooksBlank(target)) {
            mSkippedBlankFrames++;
            if (mSkippedBlankFrames == 1 || mSkippedBlankFrames == 900) {
                Log.i(LOG_TAG, "Not presenting an all-black frame from the starting guest "
                    + "(" + mSkippedBlankFrames + " so far); the previous desktop stays on screen");
            }
            return null;
        }
        mNewSessionPending = false;

        // Publish the freshly filled bitmap and keep the previously published one as the next
        // fill target. The view may still be drawing it, and it is not touched until the frame
        // after this one, which is long enough for the draw to have completed.
        Bitmap previous = mFrame;
        mFrame = target;
        mFrameBack = previous;

        mLastSeq = seq;
        return mFrame;
    }

    /**
     * Whether a copied frame is entirely black, sampled on a coarse grid.
     *
     * <p>Only used to decide whether a session that is still starting has drawn anything yet;
     * a grid is enough for that, and it is far cheaper than walking a multi-megabyte frame.
     */
    private static boolean frameLooksBlank(@Nullable Bitmap frame) {
        if (frame == null) return true;
        int width = frame.getWidth();
        int height = frame.getHeight();
        if (width <= 0 || height <= 0) return true;
        // Coarse 3x3 grid: enough to tell a blank frame from one with content, and far
        // cheaper than the 5x5 grid used before (9 vs 25 getPixel calls per frame).
        for (int row = 0; row < 3; row++) {
            int y = Math.min(height - 1, (int) ((row + 0.5f) * height / 3f));
            for (int column = 0; column < 3; column++) {
                int x = Math.min(width - 1, (int) ((column + 0.5f) * width / 3f));
                if ((frame.getPixel(x, y) & 0x00FFFFFF) != 0) return false;
            }
        }
        return true;
    }

    /**
     * Note why a poll produced no frame, once per distinct reason.
     *
     * <p>A view that never gets a frame is otherwise indistinguishable from one whose
     * frames are being rejected, and "the desktop is black" covers both waiting for a
     * guest that is still starting and presenting a file the producer stopped updating.
     */
    private void reject(String reason) {
        if (reason.equals(mLastRejectReason)) return;
        mLastRejectReason = reason;
        Log.w(LOG_TAG, "No frame to present: " + reason);
    }

    // ---------------------------------------------------------------------------------------------
    // Input
    // ---------------------------------------------------------------------------------------------

    /** Start the abstract AF_UNIX server the guest bridge connects to for input injection. */
    public synchronized void startInputServer() {
        if (mInputServer != null) return;
        /* An Activity that is being recreated (a rotation on some devices, split screen,
           ...) can race its predecessor's close(): the abstract name only becomes free
           once the old socket has actually been closed, and a bridge that cannot connect
           means no touch and no keyboard for the whole session. Retry briefly instead of
           giving up on the first collision. */
        for (int attempt = 0; attempt < 5 && mInputServer == null; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            try {
                mInputServer = new LocalServerSocket(INPUT_SOCKET_NAME);
            } catch (IOException e) {
                Log.w(LOG_TAG, "Could not create input socket " + INPUT_SOCKET_NAME
                    + " (attempt " + (attempt + 1) + "): " + e.getMessage());
            }
        }
        if (mInputServer == null) {
            Log.e(LOG_TAG, "Giving up on the input socket " + INPUT_SOCKET_NAME
                + "; the desktop will not receive touch or keyboard input");
            return;
        }

        mInputAcceptThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    LocalSocket client = mInputServer.accept();
                    mInputOut = client.getOutputStream();
                    mInputClient = client;
                    mLoggedMissingInput = false;
                    Log.i(LOG_TAG, "Guest input bridge connected");
                } catch (IOException e) {
                    if (!Thread.currentThread().isInterrupted())
                        Log.w(LOG_TAG, "Input accept failed", e);
                    return;
                }
            }
        }, "termub-desktop-input");
        mInputAcceptThread.setDaemon(true);
        mInputAcceptThread.start();
    }

    public synchronized boolean hasInputClient() {
        return mInputOut != null;
    }

    /** Set (or clear, with null) the callback run after input is sent to the guest. */
    public void setInputListener(@Nullable Runnable listener) {
        mInputListener = listener;
    }

    /** Send a touch event; coordinates are in frame pixels. Clicks with the left button. */
    public void sendTouch(int action, float x, float y) {
        sendTouch(action, x, y, POINTER_BUTTON_LEFT);
    }

    /**
     * Send a touch event using a specific pointer button.
     *
     * <p>The button is carried in the record's code field: the guest bridge presses and releases
     * exactly that evdev button, which is what makes a long press a real right-click instead of a
     * second left-click. Coordinates are in frame pixels.
     */
    public void sendTouch(int action, float x, float y, int button) {
        /* Clamped to the frame that is actually being produced, not to the mapping: the
           mapping covers both orientations of the screen, and a coordinate beyond the
           frame would put the guest's pointer outside its output. */
        int maxX = (mFrameWidth > 0 ? mFrameWidth : mGeometryWidth) - 1;
        int maxY = (mFrameHeight > 0 ? mFrameHeight : mGeometryHeight) - 1;
        if (maxX < 0) maxX = 0;
        if (maxY < 0) maxY = 0;
        int px = Math.max(0, Math.min(maxX, Math.round(x)));
        int py = Math.max(0, Math.min(maxY, Math.round(y)));
        sendRecord(INPUT_TYPE_TOUCH, action, px, py, button, 0);
    }

    /** Send a key press/release using a Linux input (evdev) key code. */
    public void sendKey(boolean press, int evdevCode, int modifiers) {
        sendRecord(INPUT_TYPE_KEY, press ? 0 : 1, 0, 0, evdevCode, modifiers);
    }

    /** Send a Unicode code point as text input. */
    public void sendText(int codePoint) {
        sendRecord(INPUT_TYPE_TEXT, 0, 0, 0, codePoint, 0);
    }

    /** Send a scroll wheel / two-finger scroll delta to the compositor pointer. */
    public void sendScroll(int dx, int dy) {
        if (dx == 0 && dy == 0) return;
        sendRecord(INPUT_TYPE_SCROLL, 0, dx, dy, 0, 0);
    }

    /** Ask the bridge to capture promptly after a host-side change it did not receive as input. */
    public void wakeFrameCapture() {
        sendRecord(INPUT_TYPE_WAKE, 0, 0, 0, 0, 0);
    }

    /** Read the current guest startup stage written by termub-desktop-session, or empty string. */
    public String getStartupStage() {
        File parent = mFramebufferFile.getParentFile();
        if (parent == null) return "";
        File stageFile = new File(parent, "stage");
        if (!stageFile.isFile()) return "";
        try (BufferedReader reader = new BufferedReader(new FileReader(stageFile))) {
            String line = reader.readLine();
            return line == null ? "" : line.trim();
        } catch (IOException ignored) {
            return "";
        }
    }

    private synchronized void sendRecord(int type, int action, int x, int y, int code, int modifiers) {
        OutputStream out = mInputOut;
        if (out == null) {
            // Once per outage: input that is written into nothing is otherwise invisible, and
            // "the desktop ignores every tap" looks exactly like a compositor that rejects
            // the events.
            if (!mLoggedMissingInput) {
                mLoggedMissingInput = true;
                Log.w(LOG_TAG, "Dropping input: the guest bridge is not connected to "
                    + INPUT_SOCKET_NAME);
            }
            return;
        }

        ByteBuffer record = ByteBuffer.allocate(INPUT_RECORD_SIZE).order(ByteOrder.LITTLE_ENDIAN);
        record.put((byte) type);
        record.put((byte) action);
        record.putShort((short) 0);
        record.putInt(x);
        record.putInt(y);
        record.putInt(code);
        record.putInt(modifiers);

        try {
            out.write(record.array());
            out.flush();
        } catch (IOException e) {
            Log.w(LOG_TAG, "Input write failed, dropping client", e);
            closeInputClient();
            return;
        }
        Runnable listener = mInputListener;
        if (listener != null) listener.run();
    }

    private synchronized void closeInputClient() {
        LocalSocket client = mInputClient;
        mInputClient = null;
        mInputOut = null;
        if (client != null) {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle
    // ---------------------------------------------------------------------------------------------

    public synchronized void close() {
        if (mInputServer != null) {
            try {
                mInputServer.close();
            } catch (IOException ignored) {
            }
            mInputServer = null;
        }
        if (mInputAcceptThread != null) {
            mInputAcceptThread.interrupt();
            mInputAcceptThread = null;
        }
        closeInputClient();
        closeFramebuffer();
    }

    /** Unmap and close the shared framebuffer; the input socket is left alone. */
    private synchronized void closeFramebuffer() {
        mFrame = null;
        mFrameBack = null;
        mFrameWidth = 0;
        mFrameHeight = 0;
        mLastSeq = -1;
        mUnchangedPolls = 0;
        mSkippedBlankFrames = 0;
        mHeader = null;
        mPixels = null;
        mGlPixels = null;
        mMap = null;
        try {
            if (mChannel != null) mChannel.close();
            if (mRandomAccessFile != null) mRandomAccessFile.close();
        } catch (IOException ignored) {
        }
        mChannel = null;
        mRandomAccessFile = null;
    }
}
