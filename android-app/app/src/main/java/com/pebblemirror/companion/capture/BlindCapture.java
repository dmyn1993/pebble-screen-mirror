package com.pebblemirror.companion.capture;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Display;

import com.pebblemirror.companion.R;

import java.util.ArrayList;
import java.util.List;

/**
 * Blind fallback: no phone screen is captured. The watch receives a synthetic
 * 1-bit "touchpad" image (drawn here, sent through the normal frame pipeline)
 * and every watch touch is mapped to the whole phone screen. It is used when
 * both MediaProjection capture and Shizuku screenshot capture fail, so the
 * watch can still operate the phone without a live picture.
 */
public final class BlindCapture implements CaptureSource {
    private static final String TAG = "PebbleMirrorBlind";
    private static final int MAX_TRAIL_POINTS = 160;

    private final Context context;
    private final CaptureSource.Callback callback;
    private final Object stateLock = new Object();

    private int watchWidth;
    private int watchHeight;
    private volatile int mode;
    private volatile int phoneWidth;
    private volatile int phoneHeight;
    private volatile int fps = 2;

    private volatile boolean started;
    private volatile boolean stopped;
    private volatile boolean errorReported;

    private HandlerThread controlThread;
    private Handler control;
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;

    private long lastRenderMs;
    private long pendingRenderMs;
    private long minRenderIntervalMs = 100;
    private boolean firstFrameLogged;

    private final List<int[]> trail = new ArrayList<>();
    private int cursorX = -1;
    private int cursorY = -1;
    private String lastBuildError;

    public BlindCapture(Context context, CaptureSource.Callback callback,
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
        controlThread = new HandlerThread("pebble-blind-capture");
        controlThread.start();
        control = new Handler(controlThread.getLooper());
        displayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
            }

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    int[] size = CaptureFrames.readDisplaySize(context);
                    phoneWidth = size[0];
                    phoneHeight = size[1];
                    scheduleRender(true);
                }
            }
        };
        try {
            displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            displayManager.registerDisplayListener(displayListener, control);
        } catch (Throwable t) {
            displayManager = null;
        }
        control.post(() -> render(true));
    }

    @Override
    public void stop() {
        if (stopped) {
            return;
        }
        stopped = true;
        try {
            if (displayManager != null && displayListener != null) {
                displayManager.unregisterDisplayListener(displayListener);
            }
        } catch (Throwable ignored) {
        }
        displayManager = null;
        displayListener = null;
        Handler handler = control;
        HandlerThread thread = controlThread;
        control = null;
        controlThread = null;
        if (thread != null) {
            thread.quitSafely();
        }
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
    }

    @Override
    public void setTargetFps(int fps) {
        int clamped = Math.max(1, Math.min(TARGET_FPS, fps));
        this.fps = clamped;
        minRenderIntervalMs = Math.max(80L, 500L / clamped);
    }

    @Override
    public void setWatchConfig(int width, int height, int newMode) {
        int newWidth = Math.max(1, width);
        int newHeight = Math.max(1, height);
        boolean changed = newWidth != watchWidth || newHeight != watchHeight
                || newMode != mode;
        watchWidth = newWidth;
        watchHeight = newHeight;
        mode = newMode;
        if (changed) {
            scheduleRender(true);
        }
    }

    @Override
    public void requestRerender() {
        scheduleRender(true);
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
        return KIND_BLIND;
    }

    @Override
    public boolean isBlind() {
        return true;
    }

    /**
     * Visual-only watch touch sample (the watch sends these for every down /
     * move / up). They drive the cursor and trail of the synthetic touchpad
     * image; injection itself is handled by the controller as usual.
     */
    public void onTouchPreview(int command, int watchX, int watchY) {
        if (stopped) {
            return;
        }
        synchronized (stateLock) {
            if (command == com.pebblemirror.companion.protocol.WatchProtocol.TOUCH_DOWN) {
                trail.clear();
            }
            int x = Math.max(0, Math.min(watchWidth - 1, watchX));
            int y = Math.max(0, Math.min(watchHeight - 1, watchY));
            cursorX = x;
            cursorY = y;
            if (trail.size() >= MAX_TRAIL_POINTS) {
                trail.remove(0);
            }
            trail.add(new int[]{x, y});
        }
        scheduleRender(false);
    }

    private void scheduleRender(boolean force) {
        if (!started || stopped) {
            return;
        }
        Handler handler = control;
        if (handler == null) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (!force) {
            long wait = minRenderIntervalMs - (now - lastRenderMs);
            if (wait > 0) {
                if (pendingRenderMs == 0) {
                    pendingRenderMs = now + wait;
                    handler.postDelayed(() -> {
                        pendingRenderMs = 0;
                        render(true);
                    }, wait);
                }
                return;
            }
        }
        handler.post(() -> render(force));
    }

    private void render(boolean force) {
        if (stopped) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (!force && now - lastRenderMs < minRenderIntervalMs) {
            return;
        }
        int width = watchWidth;
        int height = watchHeight;
        String title;
        String hint;
        String touchHint;
        String buttonHint;
        int cx;
        int cy;
        List<int[]> points;
        synchronized (stateLock) {
            title = context.getString(R.string.blind_frame_title);
            hint = context.getString(R.string.blind_frame_hint);
            touchHint = context.getString(R.string.blind_frame_touch);
            buttonHint = context.getString(R.string.blind_frame_buttons);
            cx = cursorX;
            cy = cursorY;
            points = new ArrayList<>(trail);
        }

        Bitmap bitmap = null;
        try {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.BLACK);

            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            canvas.drawRect(0.5f, 0.5f, width - 1.5f, height - 1.5f, paint);

            // Faint thirds grid: the whole watch face maps to the phone screen.
            paint.setColor(Color.rgb(80, 80, 80));
            canvas.drawLine(width / 3f, 2f, width / 3f, height - 2f, paint);
            canvas.drawLine(2 * width / 3f, 2f, 2 * width / 3f, height - 2f, paint);
            canvas.drawLine(2f, height / 3f, width - 2f, height / 3f, paint);
            canvas.drawLine(2f, 2 * height / 3f, width - 2f, 2 * height / 3f, paint);

            paint.setStyle(Paint.Style.FILL);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            paint.setTextSize(Math.max(12f, width / 11f));
            canvas.drawText(title, width / 2f, paint.getTextSize() + 4f, paint);

            paint.setTypeface(Typeface.DEFAULT);
            paint.setTextSize(Math.max(9f, width / 20f));
            canvas.drawText(hint, width / 2f, paint.getTextSize() + 6f, paint);
            canvas.drawText(touchHint, width / 2f,
                    paint.getTextSize() + 6f + Math.max(9f, width / 20f) + 3f, paint);
            canvas.drawText(buttonHint, width / 2f,
                    height - 6f, paint);

            // Touch trail and current cursor.
            paint.setColor(Color.WHITE);
            for (int i = 0; i < points.size(); i++) {
                int[] point = points.get(i);
                float radius = i == points.size() - 1 ? 2.5f : 1.2f;
                canvas.drawCircle(point[0], point[1], radius, paint);
            }
            if (cx >= 0 && cy >= 0) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.5f);
                canvas.drawCircle(cx, cy, 7f, paint);
                canvas.drawLine(cx - 10f, cy, cx + 10f, cy, paint);
                canvas.drawLine(cx, cy - 10f, cx, cy + 10f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy, 2f, paint);
            }

            int[] pixels = new int[width * height];
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            lastRenderMs = now;
            phoneWidth = Math.max(1, phoneWidth);
            phoneHeight = Math.max(1, phoneHeight);
            if (!firstFrameLogged) {
                firstFrameLogged = true;
                android.util.Log.i("PebbleMirrorBlind",
                        "blind frame " + width + "x" + height + " phone="
                                + phoneWidth + "x" + phoneHeight);
            }
            callback.onScaledFrame(pixels, width, height, phoneWidth, phoneHeight);
        } catch (Throwable t) {
            if (!errorReported) {
                errorReported = true;
                lastBuildError = String.valueOf(t.getMessage());
                callback.onCaptureError(context.getString(
                        R.string.capture_error_blind_start));
            }
        } finally {
            if (bitmap != null) {
                bitmap.recycle();
            }
        }
    }
}
