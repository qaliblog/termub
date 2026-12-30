package com.termux.app.desktop;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * Android side of the shared text clipboard with the TermUB desktop.
 *
 * <p>The guest helper ({@code termub-clipboard}) connects to the abstract AF_UNIX socket
 * {@value #SOCKET_NAME}. Frames are deliberately simple so they can carry file clipboard
 * data later:
 *
 * <pre>
 *   u8 type      1 = UTF-8 text
 *   u8 reserved[3]
 *   u32 length   little-endian payload length
 *   payload      UTF-8 bytes
 * </pre>
 *
 * <p>Only the newest clipboard value matters, so a value queued while the guest is not
 * connected replaces any older unsent value and is flushed when the helper connects.
 * This class does no clipboard reads of its own: the Activity reads Android's clipboard
 * only while it is resumed, which respects Android's foreground clipboard restrictions.
 */
public final class DesktopClipboardBridge {

    private static final String LOG_TAG = "DesktopClipboardBridge";

    public static final String SOCKET_NAME = "termub-desktop-clipboard";

    private static final int FRAME_HEADER = 8;
    private static final int TYPE_TEXT = 1;
    private static final int MAX_TEXT_BYTES = 4 * 1024 * 1024;

    /** Receives text copied in the desktop; always invoked on the main thread. */
    public interface Listener {
        void onTextReceived(String text);
    }

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final Object mWriteLock = new Object();

    @Nullable
    private volatile Listener mListener;
    /** Invoked on the main thread whenever a (re)connecting guest helper is accepted. */
    @Nullable
    private volatile Runnable mOnClientConnected;
    private volatile boolean mRunning;
    @Nullable
    private LocalServerSocket mServer;
    @Nullable
    private Thread mAcceptThread;

    @Nullable
    private volatile LocalSocket mClient;
    @Nullable
    private OutputStream mClientOut;
    @Nullable
    private byte[] mPendingFrame;

    public void setListener(@Nullable Listener listener) {
        mListener = listener;
    }

    public void setOnClientConnected(@Nullable Runnable callback) {
        mOnClientConnected = callback;
    }

    /** Start the abstract socket server and its background accept/read thread. */
    public synchronized void start() {
        if (mRunning) return;
        mRunning = true;
        mAcceptThread = new Thread(this::runServer, "termub-desktop-clipboard");
        mAcceptThread.setDaemon(true);
        mAcceptThread.start();
    }

    /**
     * Send text from Android to the desktop. The newest value replaces any unsent older
     * value, and is kept until the helper connects if it is not connected right now.
     */
    public void sendText(@Nullable String text) {
        byte[] payload = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        if (payload.length > MAX_TEXT_BYTES) {
            Log.w(LOG_TAG, "Dropping oversized clipboard text (" + payload.length + " bytes)");
            return;
        }
        byte[] frame = new byte[FRAME_HEADER + payload.length];
        ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        header.put((byte) TYPE_TEXT);
        header.put((byte) 0).put((byte) 0).put((byte) 0);
        header.putInt(payload.length);
        System.arraycopy(payload, 0, frame, FRAME_HEADER, payload.length);

        synchronized (mWriteLock) {
            OutputStream out = mClientOut;
            if (out == null) {
                mPendingFrame = frame;
                return;
            }
            try {
                out.write(frame);
                out.flush();
                mPendingFrame = null;
            } catch (IOException e) {
                Log.w(LOG_TAG, "Clipboard write failed: " + e.getMessage());
                mPendingFrame = frame;
                closeClientLocked();
            }
        }
    }

    /** Stop the server and drop the current guest connection; the helper reconnects later. */
    public synchronized void close() {
        if (!mRunning && mServer == null) return;
        mRunning = false;
        mListener = null;
        mOnClientConnected = null;
        if (mServer != null) {
            try {
                mServer.close();
            } catch (IOException ignored) {
            }
            mServer = null;
        }
        synchronized (mWriteLock) {
            closeClientLocked();
            mPendingFrame = null;
        }
        if (mAcceptThread != null) {
            mAcceptThread.interrupt();
            mAcceptThread = null;
        }
    }

    private void runServer() {
        LocalServerSocket server = null;
        // A previous Activity instance can still be closing the same abstract name for a
        // moment; retry instead of losing the clipboard bridge for the whole session.
        for (int attempt = 0; attempt < 20 && mRunning && server == null; attempt++) {
            try {
                server = new LocalServerSocket(SOCKET_NAME);
            } catch (IOException e) {
                if (attempt == 0) {
                    Log.i(LOG_TAG, "Waiting for clipboard socket " + SOCKET_NAME
                        + ": " + e.getMessage());
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        if (server == null) {
            Log.e(LOG_TAG, "Could not create clipboard socket " + SOCKET_NAME);
            return;
        }
        synchronized (this) {
            if (!mRunning) {
                try {
                    server.close();
                } catch (IOException ignored) {
                }
                return;
            }
            mServer = server;
        }
        Log.i(LOG_TAG, "Clipboard socket listening as " + SOCKET_NAME);

        while (mRunning) {
            try {
                LocalSocket client = server.accept();
                if (!mRunning) {
                    client.close();
                    break;
                }
                Log.i(LOG_TAG, "Guest clipboard helper connected");
                mClient = client;
                synchronized (mWriteLock) {
                    mClientOut = client.getOutputStream();
                    if (mPendingFrame != null) {
                        try {
                            mClientOut.write(mPendingFrame);
                            mClientOut.flush();
                            mPendingFrame = null;
                        } catch (IOException e) {
                            Log.w(LOG_TAG, "Could not send pending clipboard: " + e.getMessage());
                            closeClientLocked();
                            continue;
                        }
                    }
                }
                Runnable onConnected = mOnClientConnected;
                if (onConnected != null) mMainHandler.post(onConnected);
                readFrames(client);
            } catch (IOException e) {
                if (mRunning) Log.w(LOG_TAG, "Clipboard accept/read failed: " + e.getMessage());
            } finally {
                synchronized (mWriteLock) {
                    closeClientLocked();
                }
            }
        }
    }

    private void readFrames(LocalSocket client) {
        InputStream in;
        try {
            in = client.getInputStream();
        } catch (IOException e) {
            return;
        }
        byte[] header = new byte[FRAME_HEADER];
        while (mRunning) {
            if (!readFully(in, header)) return;
            int type = header[0] & 0xFF;
            int length = (header[4] & 0xFF)
                | ((header[5] & 0xFF) << 8)
                | ((header[6] & 0xFF) << 16)
                | ((header[7] & 0xFF) << 24);
            if (length < 0 || length > MAX_TEXT_BYTES) {
                Log.w(LOG_TAG, "Invalid clipboard frame length " + length + "; dropping client");
                return;
            }
            byte[] payload = new byte[length];
            if (length > 0 && !readFully(in, payload)) return;
            if (type != TYPE_TEXT) {
                // Reserved for future clipboard types (for example file lists).
                continue;
            }
            String text = new String(payload, StandardCharsets.UTF_8);
            Listener listener = mListener;
            if (listener != null) {
                mMainHandler.post(() -> {
                    Listener current = mListener;
                    if (current != null) current.onTextReceived(text);
                });
            }
        }
    }

    private static boolean readFully(InputStream in, byte[] buffer) {
        int offset = 0;
        while (offset < buffer.length) {
            try {
                int read = in.read(buffer, offset, buffer.length - offset);
                if (read < 0) return false;
                offset += read;
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    private void closeClientLocked() {
        mClientOut = null;
        LocalSocket client = mClient;
        mClient = null;
        if (client != null) {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }
}
