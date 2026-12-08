package com.pebblemirror.companion.capture;

import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

/** Shared helpers for the capture sources. */
public final class CaptureFrames {
    private static final String TAG = "PebbleMirrorFrames";

    private CaptureFrames() {
    }

    /** Real (physical) display size in pixels, including any nav bar area. */
    public static int[] readDisplaySize(Context context) {
        try {
            DisplayManager displayManager =
                    (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            DisplayMetrics metrics = new DisplayMetrics();
            display.getRealMetrics(metrics);
            return new int[]{
                    Math.max(1, metrics.widthPixels),
                    Math.max(1, metrics.heightPixels)
            };
        } catch (Throwable t) {
            Log.w(TAG, "DisplayManager size lookup failed", t);
            WindowManager wm =
                    (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics metrics = new DisplayMetrics();
            //noinspection deprecation
            wm.getDefaultDisplay().getRealMetrics(metrics);
            return new int[]{
                    Math.max(1, metrics.widthPixels),
                    Math.max(1, metrics.heightPixels)
            };
        }
    }

    /**
     * Scale a full-screen bitmap (whose size equals the phone screen size) to
     * the watch geometry and hand the ARGB pixels to the capture callback.
     */
    public static void deliverScaled(Bitmap source, int watchWidth, int watchHeight,
                                     int mode, CaptureSource.Callback callback) {
        if (source == null || source.isRecycled() || callback == null) {
            return;
        }
        int phoneWidth = Math.max(1, source.getWidth());
        int phoneHeight = Math.max(1, source.getHeight());
        ViewportMapper.Scale geometry = ViewportMapper.compute(
                phoneWidth, phoneHeight, watchWidth, watchHeight, mode);
        Bitmap scaled = Bitmap.createScaledBitmap(
                source, geometry.scaledWidth, geometry.scaledHeight, true);
        int[] pixels = new int[geometry.scaledWidth * geometry.scaledHeight];
        scaled.getPixels(pixels, 0, geometry.scaledWidth, 0, 0,
                geometry.scaledWidth, geometry.scaledHeight);
        if (scaled != source) {
            scaled.recycle();
        }
        callback.onScaledFrame(pixels, geometry.scaledWidth, geometry.scaledHeight,
                phoneWidth, phoneHeight);
    }
}
