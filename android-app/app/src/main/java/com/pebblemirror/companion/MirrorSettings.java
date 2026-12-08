package com.pebblemirror.companion;

import android.content.Context;
import android.content.SharedPreferences;

import com.pebblemirror.companion.capture.FrameEncoder;
import com.pebblemirror.companion.protocol.WatchProtocol;

/** Persisted display/control preferences. */
public final class MirrorSettings {
    private static final String PREFS = "mirror_settings";
    private static final String KEY_MODE = "mode";
    private static final String KEY_DITHER = "dither";
    private static final String KEY_FPS = "fps";
    private static final String KEY_INJECTOR = "injector";
    private static final String KEY_CAPTURE = "capture";
    private static final String KEY_BLIND_FALLBACK = "blind_fallback";

    public static final int INJECTOR_AUTO = 0;
    public static final int INJECTOR_ACCESSIBILITY = 1;
    public static final int INJECTOR_SHIZUKU = 2;
    public static final int INJECTOR_ROOT = 3;

    /**
     * Where the watch picture comes from. AUTO means "try the system
     * MediaProjection capture first, then Shizuku screenshot capture if that
     * fails"; it is the default so a modified/OEM-crippled system capture can
     * still fall through to the Shizuku path without extra taps.
     */
    public static final int CAPTURE_AUTO = 0;
    public static final int CAPTURE_PROJECTION = 1;
    public static final int CAPTURE_SHIZUKU = 2;
    public static final int CAPTURE_BLIND = 3;

    private int mode = WatchProtocol.MODE_VIEWPORT;
    private int dither = 1;
    private int fps = 2;
    private int injector = INJECTOR_AUTO;
    private int capture = CAPTURE_AUTO;
    private boolean blindFallback = true;

    public static MirrorSettings load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        MirrorSettings settings = new MirrorSettings();
        settings.mode = prefs.getInt(KEY_MODE, WatchProtocol.MODE_VIEWPORT);
        settings.dither = prefs.getInt(KEY_DITHER, 1);
        settings.fps = Math.max(1, Math.min(15, prefs.getInt(KEY_FPS, 2)));
        settings.injector = prefs.getInt(KEY_INJECTOR, INJECTOR_AUTO);
        settings.capture = prefs.getInt(KEY_CAPTURE, CAPTURE_AUTO);
        settings.blindFallback = prefs.getBoolean(KEY_BLIND_FALLBACK, true);
        settings.sanitize();
        return settings;
    }

    public void save(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_MODE, mode)
                .putInt(KEY_DITHER, dither)
                .putInt(KEY_FPS, fps)
                .putInt(KEY_INJECTOR, injector)
                .putInt(KEY_CAPTURE, capture)
                .putBoolean(KEY_BLIND_FALLBACK, blindFallback)
                .apply();
    }

    private void sanitize() {
        setMode(mode);
        setDither(dither);
        setFps(fps);
        setInjector(injector);
        setCapture(capture);
    }

    public int getMode() {
        return mode;
    }

    public void setMode(int mode) {
        this.mode = mode == WatchProtocol.MODE_FIT
                ? WatchProtocol.MODE_FIT : WatchProtocol.MODE_VIEWPORT;
    }

    public int getDither() {
        return dither;
    }

    public void setDither(int dither) {
        this.dither = dither == 1 ? 1 : 0;
    }

    public FrameEncoder.Dither ditherMode() {
        return dither == 1 ? FrameEncoder.Dither.THRESHOLD : FrameEncoder.Dither.ATKINSON;
    }

    public int getFps() {
        return fps;
    }

    public void setFps(int fps) {
        this.fps = Math.max(1, Math.min(15, fps));
    }

    public int getInjector() {
        return injector;
    }

    public void setInjector(int injector) {
        this.injector = Math.max(0, Math.min(3, injector));
    }

    public int getCapture() {
        return capture;
    }

    public void setCapture(int capture) {
        this.capture = Math.max(0, Math.min(CAPTURE_BLIND, capture));
    }

    public boolean isBlindFallback() {
        return blindFallback;
    }

    public void setBlindFallback(boolean blindFallback) {
        this.blindFallback = blindFallback;
    }
}
