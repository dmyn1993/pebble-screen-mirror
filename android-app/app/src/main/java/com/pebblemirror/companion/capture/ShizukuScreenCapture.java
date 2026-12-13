package com.pebblemirror.companion.capture;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import com.pebblemirror.companion.R;
import com.pebblemirror.companion.inject.ShizukuCompat;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Screen capture through Shizuku (shell permission), without MediaProjection.
 *
 * <p>The primary strategy runs one long-lived shell loop as the Shizuku shell
 * user:</p>
 *
 * <pre>
 * while true; do screencap -p | base64; echo __FRAME_END__; sleep N; done
 * </pre>
 *
 * <p>The PNG is base64-encoded so the stream stays a sequence of text lines;
 * the app decodes it back to a PNG and scales it to the watch. If the shell
 * loop cannot run (base64/screencap missing, process dies, or no frame arrives)
 * it falls back to pulling one {@code screencap -p} binary per frame, and only
 * reports a capture error when both strategies fail. That error lets the
 * service switch to the blind fallback.</p>
 */
public final class ShizukuScreenCapture implements CaptureSource {
    private static final String TAG = "PebbleMirrorShizuku";
    private static final String FRAME_END = "__PEBBLE_FRAME_END__";
    private static final String SCREENCAP_COMMAND = "/system/bin/screencap -p 2>/dev/null";

    private static final long FIRST_FRAME_TIMEOUT_MS = 8000;
    private static final long STALL_TIMEOUT_MS = 12000;
    private static final long WATCHDOG_INTERVAL_MS = 3000;
    private static final int MAX_BASE64_CHARS = 48 * 1024 * 1024;
    private static final int MAX_PNG_BYTES = 32 * 1024 * 1024;
    private static final int MAX_CONSECUTIVE_PULL_FAILURES = 3;
    private static final int MAX_BAD_FRAMES = 5;

    private final Context context;
    private final CaptureSource.Callback callback;
    private final Object errorLock = new Object();
    private final ExecutorService pullExecutor = Executors.newSingleThreadExecutor(
            runnable -> {
                Thread thread = new Thread(runnable, "pebble-shizuku-pull");
                thread.setDaemon(true);
                return thread;
            });

    private HandlerThread controlThread;
    private Handler control;
    private Thread readerThread;
    private Process streamProcess;
    private volatile Process pullProcess;

    private volatile int watchWidth = 200;
    private volatile int watchHeight = 228;
    private volatile int mode;
    private volatile int fps = 2;
    private volatile int minFrameIntervalMs = 500;
    private volatile int phoneWidth;
    private volatile int phoneHeight;

    private volatile boolean started;
    private volatile boolean stopped;
    private volatile boolean errorReported;
    private volatile String strategy = "none";
    private volatile long startMs;
    private volatile long lastFrameMs;
    private volatile long lastDeliveryMs;
    private volatile int consecutivePullFailures;
    private volatile int badFrames;
    private volatile int emptyFrames;
    private volatile boolean pullInFlight;
    private volatile long lastPullMs;
    private volatile boolean firstFrameLogged;

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (stopped) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if ("stream".equals(strategy)) {
                long elapsed = now - startMs;
                if (lastFrameMs == 0 && elapsed > FIRST_FRAME_TIMEOUT_MS) {
                    Log.w(TAG, "stream produced no frame in " + elapsed + "ms; using pull mode");
                    switchToPull("no first frame");
                } else if (lastFrameMs != 0 && now - lastFrameMs > STALL_TIMEOUT_MS) {
                    reportError(context.getString(R.string.capture_error_shizuku_died));
                    return;
                }
            } else if ("pull".equals(strategy)) {
                if (lastFrameMs == 0 && now - startMs > FIRST_FRAME_TIMEOUT_MS * 2) {
                    reportError(context.getString(R.string.capture_error_shizuku_timeout));
                    return;
                }
                if (lastFrameMs != 0 && now - lastFrameMs > STALL_TIMEOUT_MS) {
                    reportError(context.getString(R.string.capture_error_shizuku_died));
                    return;
                }
            }
            Handler handler = control;
            if (handler != null) {
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS);
            }
        }
    };

    private final Runnable pullRunnable = new Runnable() {
        @Override
        public void run() {
            if (stopped || !"pull".equals(strategy) || pullInFlight) {
                return;
            }
            pullInFlight = true;
            final long startedAt = SystemClock.uptimeMillis();
            pullExecutor.execute(() -> {
                byte[] png;
                try {
                    png = pullScreencapOnce();
                } catch (Throwable t) {
                    Log.w(TAG, "pull screencap failed", t);
                    Handler handler = control;
                    if (handler != null) {
                        handler.post(() -> onPullFailed(t));
                    }
                    return;
                }
                Handler handler = control;
                if (handler != null) {
                    handler.post(() -> onPullSucceeded(png, startedAt));
                }
            });
        }
    };

    public ShizukuScreenCapture(Context context, CaptureSource.Callback callback,
                                int watchWidth, int watchHeight, int mode, int fps) {
        this.context = context.getApplicationContext();
        this.callback = callback;
        this.watchWidth = watchWidth;
        this.watchHeight = watchHeight;
        this.mode = mode;
        setTargetFps(fps);
    }

    @Override
    public void start() {
        if (started) {
            return;
        }
        started = true;
        stopped = false;
        startMs = SystemClock.uptimeMillis();
        controlThread = new HandlerThread("pebble-shizuku-capture");
        controlThread.start();
        control = new Handler(controlThread.getLooper());
        control.post(() -> {
            if (stopped) {
                return;
            }
            if (!ShizukuCompat.isAvailable()) {
                reportError(context.getString(R.string.capture_error_shizuku_not_authorized));
                return;
            }
            startStreaming();
        });
        control.postDelayed(watchdog, WATCHDOG_INTERVAL_MS);
    }

    @Override
    public void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        Handler handler = control;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
            handler.post(this::cleanupStreaming);
        } else {
            cleanupStreaming();
        }
        HandlerThread thread = controlThread;
        controlThread = null;
        control = null;
        if (thread != null) {
            thread.quitSafely();
        }
        pullExecutor.shutdownNow();
    }

    @Override
    public void setTargetFps(int fps) {
        int clamped = Math.max(1, Math.min(TARGET_FPS, fps));
        boolean changed = clamped != this.fps;
        this.fps = clamped;
        this.minFrameIntervalMs = (int) (1000L / clamped);
        if (changed && started && !stopped) {
            Handler handler = control;
            if (handler != null) {
                handler.post(() -> {
                    if (!stopped && "stream".equals(strategy)) {
                        // The shell loop's sleep interval depends on the fps.
                        cleanupStreaming();
                        startStreaming();
                    }
                });
            }
        }
    }

    @Override
    public void setWatchConfig(int width, int height, int newMode) {
        watchWidth = Math.max(1, width);
        watchHeight = Math.max(1, height);
        mode = newMode;
        // The continuous stream delivers the next frame with the new geometry
        // shortly; nothing else to do here.
    }

    @Override
    public void requestRerender() {
        if (!started || stopped || lastFrameMs == 0) {
            return;
        }
        Handler handler = control;
        if (handler != null && "pull".equals(strategy)) {
            handler.post(pullRunnable);
        }
    }

    @Override
    public int getPhoneWidth() {
        return phoneWidth;
    }

    @Override
    public int getPhoneHeight() {
        return phoneHeight;
    }

    @Override
    public int getKind() {
        return KIND_SHIZUKU;
    }

    @Override
    public boolean isBlind() {
        return false;
    }

    // ------------------------------------------------------------------
    // Streaming (persistent shell loop)
    // ------------------------------------------------------------------

    private void startStreaming() {
        if (stopped) {
            return;
        }
        cleanupStreaming();
        strategy = "stream";
        lastFrameMs = 0;
        emptyFrames = 0;
        startMs = SystemClock.uptimeMillis();

        final String script = buildStreamScript();
        try {
            streamProcess = ShizukuCompat.startProcess(
                    new String[]{"sh", "-c", script});
        } catch (Throwable t) {
            Log.w(TAG, "Unable to start screencap stream, using pull mode", t);
            switchToPull("spawn failed");
            return;
        }
        Log.i(TAG, "streaming capture started (fps=" + fps + ")");
        final Process process = streamProcess;
        Thread thread = new Thread(() -> readStream(process),
                "pebble-shizuku-stream");
        readerThread = thread;
        thread.start();
    }

    private String buildStreamScript() {
        long intervalMs = Math.max(50L, 1000L / fps - 120L);
        String sleepSeconds = String.format(Locale.US, "%.3f", intervalMs / 1000.0);
        return "while true; do " + SCREENCAP_COMMAND
                + " | /system/bin/base64; echo " + FRAME_END
                + "; /system/bin/sleep " + sleepSeconds + "; done";
    }

    private void readStream(Process process) {
        if (process == null) {
            return;
        }
        StringBuilder base64 = new StringBuilder(1 << 20);
        try (InputStream input = process.getInputStream();
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(input, StandardCharsets.UTF_8), 1 << 16)) {
            String line;
            while (!stopped && (line = reader.readLine()) != null) {
                if (FRAME_END.equals(line)) {
                    long now = SystemClock.uptimeMillis();
                    if (base64.length() == 0) {
                        emptyFrames++;
                        if (emptyFrames >= 2) {
                            throw new IllegalStateException("empty screencap frames");
                        }
                    } else {
                        byte[] png = decodeBase64(base64.toString());
                        base64.setLength(0);
                        if (png == null || !hasPngSignature(png)) {
                            onBadFrame("invalid base64/png");
                        } else {
                            emptyFrames = 0;
                            onFrameBytes(png, now);
                        }
                    }
                    continue;
                }
                if (base64.length() + line.length() > MAX_BASE64_CHARS) {
                    throw new IllegalStateException("frame stream too large");
                }
                base64.append(line);
            }
            if (!stopped) {
                Log.w(TAG, "screencap stream ended");
                Handler handler = control;
                if (handler != null) {
                    handler.post(() -> switchToPull("stream ended"));
                }
            }
        } catch (Throwable t) {
            if (!stopped) {
                Log.w(TAG, "screencap stream failed", t);
                Handler handler = control;
                if (handler != null) {
                    handler.post(() -> switchToPull(String.valueOf(t.getMessage())));
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Pull fallback (one process per frame)
    // ------------------------------------------------------------------

    private void switchToPull(String reason) {
        if (stopped || "pull".equals(strategy)) {
            return;
        }
        Log.i(TAG, "switching Shizuku capture to pull mode: " + reason);
        cleanupStreaming();
        strategy = "pull";
        lastFrameMs = 0;
        consecutivePullFailures = 0;
        startMs = SystemClock.uptimeMillis();
        Handler handler = control;
        if (handler != null) {
            handler.post(pullRunnable);
        }
    }

    private void onPullSucceeded(byte[] png, long startedAt) {
        pullInFlight = false;
        if (stopped) {
            return;
        }
        consecutivePullFailures = 0;
        long now = SystemClock.uptimeMillis();
        if (hasPngSignature(png)) {
            onFrameBytes(png, now);
        } else {
            onBadFrame("invalid pull png");
        }
        long cost = now - startedAt;
        long delay = Math.max(50L, 1000L / fps - cost);
        Handler handler = control;
        if (handler != null) {
            handler.postDelayed(pullRunnable, delay);
        }
    }

    private void onPullFailed(Throwable t) {
        pullInFlight = false;
        if (stopped) {
            return;
        }
        consecutivePullFailures++;
        Log.w(TAG, "pull screencap failure " + consecutivePullFailures, t);
        if (consecutivePullFailures >= MAX_CONSECUTIVE_PULL_FAILURES) {
            reportError(context.getString(R.string.capture_error_shizuku_died));
            return;
        }
        Handler handler = control;
        if (handler != null) {
            handler.postDelayed(pullRunnable, 800);
        }
    }

    // ------------------------------------------------------------------
    // Shared frame handling
    // ------------------------------------------------------------------

    private void onFrameBytes(byte[] png, long arrivedAt) {
        lastFrameMs = arrivedAt;
        if (stopped) {
            return;
        }
        if (arrivedAt - lastDeliveryMs < minFrameIntervalMs) {
            return;
        }
        Bitmap bitmap;
        try {
            bitmap = BitmapFactory.decodeByteArray(png, 0, png.length);
        } catch (Throwable t) {
            bitmap = null;
        }
        if (bitmap == null) {
            onBadFrame("decode failed");
            return;
        }
        if (bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0) {
            bitmap.recycle();
            onBadFrame("empty bitmap");
            return;
        }
        lastDeliveryMs = arrivedAt;
        phoneWidth = bitmap.getWidth();
        phoneHeight = bitmap.getHeight();
        if (!firstFrameLogged) {
            firstFrameLogged = true;
            Log.i(TAG, "first Shizuku frame " + phoneWidth + "x" + phoneHeight
                    + " strategy=" + strategy + " watch="
                    + watchWidth + "x" + watchHeight);
        }
        try {
            CaptureFrames.deliverScaled(bitmap, watchWidth, watchHeight, mode, callback);
        } finally {
            bitmap.recycle();
        }
    }

    private void onBadFrame(String reason) {
        badFrames++;
        Log.w(TAG, "bad frame: " + reason + " (" + badFrames + ")");
        if (badFrames >= MAX_BAD_FRAMES) {
            reportError(context.getString(R.string.capture_error_shizuku_bad_frame));
        }
    }

    private void cleanupStreaming() {
        Process process = streamProcess;
        streamProcess = null;
        if (process != null) {
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
        }
        Thread thread = readerThread;
        readerThread = null;
        if (thread != null) {
            try {
                thread.interrupt();
            } catch (Throwable ignored) {
            }
        }
        Process pull = pullProcess;
        pullProcess = null;
        if (pull != null) {
            try {
                pull.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Pull one raw {@code screencap -p} PNG. The process reference is kept so
     * {@link #stop()} can destroy it; this also unblocks a stuck read.
     */
    private byte[] pullScreencapOnce() throws Exception {
        Process process = ShizukuCompat.startProcess(
                new String[]{"sh", "-c", SCREENCAP_COMMAND});
        pullProcess = process;
        try {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(1 << 20);
            byte[] chunk = new byte[64 * 1024];
            int total = 0;
            try (InputStream input = process.getInputStream()) {
                int read;
                while ((read = input.read(chunk)) != -1) {
                    total += read;
                    if (total > MAX_PNG_BYTES) {
                        throw new IllegalStateException("screencap output too large");
                    }
                    buffer.write(chunk, 0, read);
                }
            }
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
                // Screencap may exit while the pipe is still being drained.
            }
            return buffer.toByteArray();
        } finally {
            pullProcess = null;
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    private void reportError(String message) {
        synchronized (errorLock) {
            if (errorReported || stopped) {
                return;
            }
            errorReported = true;
        }
        Log.w(TAG, "capture error: " + message);
        if (callback != null) {
            callback.onCaptureError(message);
        }
    }

    private static byte[] decodeBase64(String value) {
        try {
            return Base64.decode(value, Base64.DEFAULT);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean hasPngSignature(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return false;
        }
        return (bytes[0] & 0xff) == 0x89
                && bytes[1] == 0x50 // P
                && bytes[2] == 0x4e // N
                && bytes[3] == 0x47 // G
                && bytes[4] == 0x0d
                && bytes[5] == 0x0a
                && bytes[6] == 0x1a
                && bytes[7] == 0x0a;
    }
}
