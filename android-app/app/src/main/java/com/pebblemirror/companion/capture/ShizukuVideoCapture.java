package com.pebblemirror.companion.capture;

import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;

import com.pebblemirror.companion.R;
import com.pebblemirror.companion.inject.ShizukuCompat;
import com.pebblemirror.companion.shizuku.ScreenCaptureMain;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Highest-frame-rate capture source: a shell helper process started
 * through Shizuku mirrors the physical display into a hardware H.264 encoder
 * (MediaCodec) and streams a raw Annex-B H.264 elementary stream on stdout.
 * This class reads that stream, decodes it with {@link H264VideoDecoder} and
 * delivers frames to the controller at the watch's target frame rate.
 *
 * <p>Compared to taking {@code screencap -p} screenshots this removes the
 * per-frame PNG encode/decode round-trip and the 1-3 fps screenshot cost, so
 * the phone can capture at display rate (typically 30-60 fps) and always hand
 * the freshest possible frame to the watch pipeline.</p>
 */
public final class ShizukuVideoCapture implements CaptureSource {
    private static final String TAG = "PebbleMirrorVideoCapture";
    private static final String HELPER_TAG = "PebbleMirrorVideoHelper";

    private static final int MAX_CAPTURE_WIDTH = 480;
    private static final int VIDEO_BIT_RATE = 2_500_000;
    private static final int ENCODER_FPS_HINT = 60;
    private static final long WATCHDOG_INTERVAL_MS = 2000;
    private static final long START_TIMEOUT_MS = 12000;
    private static final long STALL_TIMEOUT_MS = 12000;

    private final Context context;
    private final CaptureSource.Callback callback;

    private HandlerThread controlThread;
    private Handler control;
    private Thread helperThread;
    private Thread stderrThread;
    private volatile Process process;
    private H264AccessUnitParser parser;
    private H264VideoDecoder decoder;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;

    private volatile int watchWidth;
    private volatile int watchHeight;
    private volatile int mode;
    private volatile int targetFps = TARGET_FPS;
    private volatile long minFrameIntervalMs = 1000L / TARGET_FPS;
    private volatile int phoneWidth;
    private volatile int phoneHeight;

    private volatile boolean started;
    private volatile boolean stopped;
    private volatile boolean errorReported;
    private volatile boolean forceRerender;
    private volatile long startMs;
    private volatile long lastStreamMs;
    private volatile long lastFrameMs;
    private volatile long lastDeliverMs;
    private volatile int framesDelivered;
    private volatile int framesDecoded;
    private volatile String stderrTail = "";
    private int statsTicks;

    public ShizukuVideoCapture(Context context, CaptureSource.Callback callback,
                               int watchWidth, int watchHeight, int mode, int fps) {
        this.context = context.getApplicationContext();
        this.callback = callback;
        this.watchWidth = Math.max(1, watchWidth);
        this.watchHeight = Math.max(1, watchHeight);
        this.mode = mode;
        setTargetFps(fps);
        int[] size = CaptureFrames.readDisplaySize(this.context);
        phoneWidth = size[0];
        phoneHeight = size[1];
    }

    @Override
    public void start() {
        if (started) {
            return;
        }
        started = true;
        stopped = false;
        startMs = SystemClock.uptimeMillis();
        registerDisplayListener();

        controlThread = new HandlerThread("pebble-video-control");
        controlThread.start();
        control = new Handler(controlThread.getLooper());
        control.postDelayed(watchdog, WATCHDOG_INTERVAL_MS);

        helperThread = new Thread(this::runHelper, "pebble-video-helper");
        helperThread.start();
        Log.i(TAG, "video capture starting: maxWidth=" + MAX_CAPTURE_WIDTH
                + " bitRate=" + VIDEO_BIT_RATE + " fpsHint=" + ENCODER_FPS_HINT);
    }

    @Override
    public void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        closeProcess();
        if (decoder != null) {
            decoder.release();
            decoder = null;
        }
        unregisterDisplayListener();
        HandlerThread thread = controlThread;
        Handler handler = control;
        control = null;
        controlThread = null;
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        if (thread != null) {
            thread.quitSafely();
        }
        Thread helper = helperThread;
        helperThread = null;
        if (helper != null) {
            helper.interrupt();
        }
        Thread err = stderrThread;
        stderrThread = null;
        if (err != null) {
            err.interrupt();
        }
    }

    @Override
    public void setTargetFps(int fps) {
        int clamped = Math.max(1, Math.min(TARGET_FPS, fps));
        targetFps = clamped;
        minFrameIntervalMs = Math.max(1, 1000L / clamped);
        H264VideoDecoder currentDecoder = decoder;
        if (currentDecoder != null) {
            currentDecoder.setMinFrameIntervalMs(minFrameIntervalMs);
        }
    }

    @Override
    public void setWatchConfig(int width, int height, int newMode) {
        watchWidth = Math.max(1, width);
        watchHeight = Math.max(1, height);
        mode = newMode;
        forceRerender = true;
    }

    @Override
    public void requestRerender() {
        forceRerender = true;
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
        return KIND_SHIZUKU_VIDEO;
    }

    @Override
    public boolean isBlind() {
        return false;
    }

    // ------------------------------------------------------------------
    // Helper process
    // ------------------------------------------------------------------

    private void runHelper() {
        try {
            String command = buildHelperCommand();
            Log.i(TAG, "starting helper: " + command);
            Process p = ShizukuCompat.startProcess(new String[]{"sh", "-c", command});
            process = p;
            if (stopped) {
                p.destroy();
                return;
            }
            stderrThread = new Thread(() -> drainStderr(p), "pebble-video-stderr");
            stderrThread.setDaemon(true);
            stderrThread.start();

            parser = new H264AccessUnitParser(new H264AccessUnitParser.Sink() {
                @Override
                public void onCodecConfig(byte[] spsPps) {
                    lastStreamMs = SystemClock.uptimeMillis();
                    H264VideoDecoder current = decoder;
                    if (current != null) {
                        current.onCodecConfig(spsPps);
                    }
                }

                @Override
                public void onAccessUnit(byte[] accessUnit, boolean keyframe) {
                    lastStreamMs = SystemClock.uptimeMillis();
                    H264VideoDecoder current = decoder;
                    if (current != null) {
                        current.feedAccessUnit(accessUnit, keyframe);
                    }
                }
            });

            decoder = new H264VideoDecoder(context, new H264VideoDecoder.Listener() {
                @Override
                public void onFrame(int[] argb, int width, int height) {
                    onDecodedFrame(argb, width, height);
                }

                @Override
                public void onError(String message) {
                    reportError(message);
                }
            });
            decoder.setMinFrameIntervalMs(minFrameIntervalMs);

            InputStream input = p.getInputStream();
            byte[] buffer = new byte[64 * 1024];
            int read;
            while (!stopped && (read = input.read(buffer)) != -1) {
                lastStreamMs = SystemClock.uptimeMillis();
                H264AccessUnitParser currentParser = parser;
                if (currentParser != null) {
                    currentParser.feed(buffer, read);
                }
            }
            if (!stopped) {
                int exit = -1;
                try {
                    exit = p.waitFor();
                } catch (Throwable ignored) {
                }
                Log.w(TAG, "video helper exited: exit=" + exit
                        + " stderr=" + stderrTail);
                reportError(context.getString(R.string.video_capture_process_died));
            }
        } catch (Throwable t) {
            if (!stopped) {
                Log.w(TAG, "video helper failed", t);
                reportError(context.getString(R.string.video_capture_start_failed,
                        String.valueOf(t.getMessage())));
            }
        } finally {
            closeProcess();
        }
    }

    private String buildHelperCommand() {
        String pkg = context.getPackageName();
        return "app=$(pm path " + pkg + " | head -1 | cut -d: -f2); "
                + "CLASSPATH=$app /system/bin/app_process /system/bin "
                + ScreenCaptureMain.class.getName() + " "
                + MAX_CAPTURE_WIDTH + " " + VIDEO_BIT_RATE + " " + ENCODER_FPS_HINT;
    }

    private void drainStderr(Process p) {
        String last = "";
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                p.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                last = line;
                Log.i(TAG, "helper: " + line);
                String prefix = HELPER_TAG + ": ";
                String tail = line.startsWith(prefix) ? line.substring(prefix.length()) : line;
                stderrTail = tail.length() > 400 ? tail.substring(0, 400) : tail;
            }
        } catch (Throwable ignored) {
        }
        if (!last.isEmpty()) {
            Log.i(TAG, "helper stderr closed");
        }
    }

    private void closeProcess() {
        Process p = process;
        process = null;
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
    }

    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            if (stopped) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            Process p = process;
            boolean processDead;
            try {
                processDead = p == null || !p.isAlive();
            } catch (Throwable t) {
                processDead = p == null;
            }
            if (framesDecoded == 0 && now - startMs > START_TIMEOUT_MS) {
                reportError(context.getString(R.string.video_capture_no_frame));
                return;
            }
            if (lastFrameMs != 0 && now - lastFrameMs > STALL_TIMEOUT_MS) {
                reportError(context.getString(R.string.video_capture_stalled,
                        STALL_TIMEOUT_MS / 1000));
                return;
            }
            if (processDead && framesDecoded > 0) {
                reportError(context.getString(R.string.video_capture_process_died));
                return;
            }
            if ((++statsTicks % 5) == 0) {
                Log.i(TAG, "video stats: decoded=" + framesDecoded
                        + " delivered=" + framesDelivered + " fps=" + targetFps);
            }
            Handler handler = control;
            if (handler != null) {
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS);
            }
        }
    };

    // ------------------------------------------------------------------
    // Frame delivery
    // ------------------------------------------------------------------

    private void onDecodedFrame(int[] argb, int width, int height) {
        framesDecoded++;
        lastFrameMs = SystemClock.uptimeMillis();
        boolean due = forceRerender
                || lastDeliverMs == 0
                || lastFrameMs - lastDeliverMs >= minFrameIntervalMs;
        if (!due) {
            return;
        }
        forceRerender = false;
        lastDeliverMs = lastFrameMs;
        framesDelivered++;
        try {
            deliverFrame(argb, width, height);
        } catch (Throwable t) {
            Log.w(TAG, "frame delivery failed", t);
        }
    }

    private void deliverFrame(int[] argb, int width, int height) {
        int realPhoneWidth = Math.max(1, phoneWidth);
        int realPhoneHeight = Math.max(1, phoneHeight);
        ViewportMapper.Scale geometry = ViewportMapper.compute(
                realPhoneWidth, realPhoneHeight, watchWidth, watchHeight, mode);
        Bitmap source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            source.setPixels(argb, 0, width, 0, 0, width, height);
            Bitmap scaled = Bitmap.createScaledBitmap(
                    source, geometry.scaledWidth, geometry.scaledHeight, true);
            try {
                int[] pixels = new int[geometry.scaledWidth * geometry.scaledHeight];
                scaled.getPixels(pixels, 0, geometry.scaledWidth, 0, 0,
                        geometry.scaledWidth, geometry.scaledHeight);
                callback.onScaledFrame(pixels, geometry.scaledWidth,
                        geometry.scaledHeight, realPhoneWidth, realPhoneHeight);
            } finally {
                if (scaled != source) {
                    scaled.recycle();
                }
            }
        } finally {
            source.recycle();
        }
    }

    // ------------------------------------------------------------------
    // Display listener (app side): keep the phone geometry up to date
    // ------------------------------------------------------------------

    private void registerDisplayListener() {
        try {
            displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (displayManager == null) {
                return;
            }
            displayListener = new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId != Display.DEFAULT_DISPLAY) {
                        return;
                    }
                    int[] size = CaptureFrames.readDisplaySize(context);
                    if (size[0] != phoneWidth || size[1] != phoneHeight) {
                        phoneWidth = size[0];
                        phoneHeight = size[1];
                        forceRerender = true;
                        Log.i(TAG, "display size changed -> " + phoneWidth + "x" + phoneHeight);
                    }
                }
            };
            displayManager.registerDisplayListener(displayListener, null);
        } catch (Throwable t) {
            Log.w(TAG, "unable to register display listener", t);
        }
    }

    private void unregisterDisplayListener() {
        try {
            if (displayManager != null && displayListener != null) {
                displayManager.unregisterDisplayListener(displayListener);
            }
        } catch (Throwable ignored) {
        }
        displayManager = null;
        displayListener = null;
    }

    private void reportError(String message) {
        synchronized (this) {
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
}
