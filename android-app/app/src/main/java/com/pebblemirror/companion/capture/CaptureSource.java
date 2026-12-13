package com.pebblemirror.companion.capture;

/**
 * A source of phone frames for the mirror session. Implementations are the
 * system MediaProjection capture, the Shizuku shell screenshot capture and the
 * blind (no-picture) fallback used when neither capture source works.
 *
 * <p>Callbacks are delivered on a capture worker thread; the controller posts
 * them to the main thread itself.</p>
 */
public interface CaptureSource {
    int KIND_MEDIA_PROJECTION = 1;
    int KIND_SHIZUKU = 2;
    int KIND_BLIND = 3;
    /** Shizuku H.264 video stream (VirtualDisplay + MediaCodec), highest fps. */
    int KIND_SHIZUKU_VIDEO = 4;

    /**
     * Capture/delivery target used by every source. It is intentionally not a
     * user setting: the pipeline always tries to keep the freshest frame and
     * relies on the latest-wins backpressure instead of a manual fps cap.
     */
    int TARGET_FPS = 30;

    interface Callback {
        void onScaledFrame(int[] pixels, int scaledWidth, int scaledHeight,
                           int phoneWidth, int phoneHeight);

        void onCaptureError(String message);
    }

    void start();

    void stop();

    void setTargetFps(int fps);

    void setWatchConfig(int width, int height, int mode);

    /** Re-render the latest frame, e.g. after a watch geometry change. */
    void requestRerender();

    int getPhoneWidth();

    int getPhoneHeight();

    /** One of the {@code KIND_*} constants. */
    int getKind();

    /** True for the blind fallback: no phone picture, only touch injection. */
    boolean isBlind();
}
