package com.pebblemirror.companion;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.pebblemirror.companion.capture.CaptureSource;
import com.pebblemirror.companion.capture.FrameEncoder;
import com.pebblemirror.companion.capture.ScreenCapture;
import com.pebblemirror.companion.capture.ViewportMapper;
import com.pebblemirror.companion.inject.GestureInjector;
import com.pebblemirror.companion.inject.InjectorFactory;
import com.pebblemirror.companion.inject.TouchGesture;
import com.pebblemirror.companion.pebble.WatchLink;
import com.pebblemirror.companion.protocol.WatchProtocol;
import com.pebblemirror.companion.protocol.WatchValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Single source of truth for the mirror session. The capture service and the
 * legacy PebbleKit bridge both talk to this object; UI code only reads status.
 */
public final class MirrorController {
    private static final String TAG = "PebbleMirrorController";
    public static final UUID WATCHAPP_UUID =
            UUID.fromString("be518248-51cb-4b4f-aa58-8c4718411da5");
    private static volatile MirrorController instance;

    public interface Listener {
        void onMirrorStateChanged();
    }

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Object pixelLock = new Object();

    private final FrameEncoder encoder = new FrameEncoder();
    private final TouchGesture touchGesture = new TouchGesture();

    private MirrorSettings settings;
    private WatchLink link;
    private CaptureSource capture;
    private int captureKind = -1;
    private int watchProtocolVersion = 1;
    private boolean watchColorCapable;

    private int[] latestPixels;
    private int latestScaledWidth;
    private int latestScaledHeight;
    private int latestPhoneWidth;
    private int latestPhoneHeight;
    private boolean frameDirty;

    private volatile int watchWidth = 200;
    private volatile int watchHeight = 228;
    private volatile int maxInbox = 8192;
    private volatile int phoneWidth;
    private volatile int phoneHeight;
    private volatile int maxOffset;
    private volatile int viewportOffset;
    private volatile int mode;

    private boolean mirroring;
    private boolean watchOpen;
    private boolean watchConfigured;
    private int watchSession = -1;
    private boolean forceKeyframe = true;
    private int sendsInFlight;
    /** Estimated AppMessage bytes currently in flight (colour frames only). */
    private int inFlightBytes;
    /** A colour frame that could not be sent yet because of the inbox budget. */
    private FrameEncoder.TileFrame pendingFrame;
    /** Estimate of the most recently sent frame, used to avoid encoding a frame
     *  that clearly cannot fit alongside the frames already in flight. */
    private int lastSentEstimateBytes;
    private long watchLastSeenMs;
    // Watch-facing status strings stay ASCII: the Pebble firmware fonts used by
    // the watchapp do not contain CJK glyphs, and the phone app is localized.
    private String statusText = "";
    private String watchStatus = "Start on phone";
    private Runnable captureErrorListener;
    private boolean firstFrameLogged;

    // Frame-rate / latency instrumentation (logged every heartbeat).
    private long statsWindowStartMs;
    private int statsFramesSent;
    private long statsAckTotalMs;
    private int statsAckCount;
    private int statsTilesSent;
    private int statsKeyframes;

    private final Runnable heartbeatRunnable = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            if (watchOpen && now - watchLastSeenMs > 12000) {
                watchOpen = false;
                watchConfigured = false;
                touchGesture.reset();
                notifyChanged();
            }
            WatchLink current = link;
            if (watchOpen && current != null && !current.isBusy()) {
                sendStatus();
            }
            logFrameStats(now);
            main.postDelayed(this, 5000);
        }
    };

    private void logFrameStats(long now) {
        if (!mirroring || !watchOpen) {
            statsWindowStartMs = 0;
            statsFramesSent = 0;
            statsAckTotalMs = 0;
            statsAckCount = 0;
            statsTilesSent = 0;
            statsKeyframes = 0;
            return;
        }
        if (statsWindowStartMs == 0) {
            statsWindowStartMs = now;
            statsFramesSent = 0;
            statsAckTotalMs = 0;
            statsAckCount = 0;
            statsTilesSent = 0;
            statsKeyframes = 0;
            return;
        }
        long elapsed = now - statsWindowStartMs;
        if (elapsed < 4000) {
            return;
        }
        float fps = statsFramesSent * 1000f / elapsed;
        float avgAck = statsAckCount == 0 ? -1f
                : (float) statsAckTotalMs / statsAckCount;
        float avgTiles = statsFramesSent == 0 ? 0f
                : (float) statsTilesSent / statsFramesSent;
        Log.i(TAG, "watch stats: fps=" + String.format(Locale.US, "%.2f", fps)
                + " frames=" + statsFramesSent + " avgTiles="
                + String.format(Locale.US, "%.1f", avgTiles)
                + " keyframes=" + statsKeyframes
                + " avgAckMs="
                + (avgAck < 0 ? "n/a" : String.format(Locale.US, "%.0f", avgAck))
                + " captureKind=" + captureKind);
        statsWindowStartMs = now;
        statsFramesSent = 0;
        statsAckTotalMs = 0;
        statsAckCount = 0;
        statsTilesSent = 0;
        statsKeyframes = 0;
    }

    private MirrorController(Context context) {
        this.appContext = context.getApplicationContext();
        this.settings = MirrorSettings.load(appContext);
        this.mode = settings.getMode();
        this.watchStatus = "Start on phone";
        main.postDelayed(heartbeatRunnable, 5000);
    }

    public static void init(Context context) {
        if (instance == null) {
            synchronized (MirrorController.class) {
                if (instance == null) {
                    instance = new MirrorController(context);
                }
            }
        }
    }

    public static MirrorController get() {
        MirrorController controller = instance;
        if (controller == null) {
            throw new IllegalStateException("MirrorController.init() was not called");
        }
        return controller;
    }

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    public void setCaptureErrorListener(Runnable listener) {
        captureErrorListener = listener;
    }

    public MirrorSettings getSettings() {
        return settings;
    }

    public void setSettings(MirrorSettings newSettings) {
        runOnMain(() -> {
            settings = newSettings;
            mode = settings.getMode();
            encoder.reset();
            watchConfigured = false;
            forceKeyframe = true;
            // Recompute the viewport bounds for the new mode BEFORE sending
            // CONFIG. Otherwise FIT -> VIEWPORT sends max_off=0, the watch
            // stores it, and Up/Down panning is ignored until a later CONFIG.
            updateMaxOffset();
            viewportOffset = ViewportMapper.clampOffset(viewportOffset, maxOffset);
            if (capture != null) {
                capture.setTargetFps(CaptureSource.TARGET_FPS);
                capture.setWatchConfig(watchWidth, watchHeight, mode);
            }
            if (hasLatestFrame()) {
                frameDirty = true;
            }
            sendConfig();
            trySendLatest();
            notifyChanged();
        });
    }

    public void attachLink(WatchLink newLink) {
        runOnMain(() -> {
            link = newLink;
            newLink.setIdleListener(this::trySendLatest);
            sendsInFlight = 0;
            inFlightBytes = 0;
            lastSentEstimateBytes = 0;
            pendingFrame = null;
            encoder.reset();
            watchConfigured = false;
            watchSession = -1;
            forceKeyframe = true;
            frameDirty = hasLatestFrame();
            notifyChanged();
        });
    }

    public void detachLink(WatchLink oldLink) {
        runOnMain(() -> {
            if (link == oldLink) {
                link = null;
                watchOpen = false;
                watchConfigured = false;
                watchSession = -1;
                sendsInFlight = 0;
                inFlightBytes = 0;
                lastSentEstimateBytes = 0;
                pendingFrame = null;
                encoder.reset();
                forceKeyframe = true;
                touchGesture.reset();
                notifyChanged();
            }
        });
    }

    public void attachCapture(CaptureSource newCapture) {
        attachCapture(newCapture, null);
    }

    /**
     * @param note optional localized status line explaining a capture fallback
     *             (for example "system capture failed, trying Shizuku capture").
     */
    public void attachCapture(CaptureSource newCapture, String note) {
        runOnMain(() -> {
            capture = newCapture;
            captureKind = newCapture != null ? newCapture.getKind() : -1;
            boolean blind = newCapture != null && newCapture.isBlind();
            mirroring = true;
            resetTouchTrail();
            statusText = note != null ? note : appContext.getString(
                    blind ? R.string.status_text_blind_running : R.string.status_text_running);
            watchStatus = blind ? "Blind mode" : "Mirroring";
            firstFrameLogged = false;
            Log.i(TAG, "capture attached kind=" + captureKind + " blind=" + blind);
            forceKeyframe = true;
            watchConfigured = false;
            phoneWidth = newCapture != null ? newCapture.getPhoneWidth() : 0;
            phoneHeight = newCapture != null ? newCapture.getPhoneHeight() : 0;
            if (newCapture != null) {
                newCapture.setTargetFps(CaptureSource.TARGET_FPS);
                newCapture.setWatchConfig(watchWidth, watchHeight, mode);
            }
            updateMaxOffset();
            sendConfig();
            sendStatus();
            NotificationHelper.cancelWatchOpened(appContext);
            if (hasLatestFrame()) {
                frameDirty = true;
            }
            trySendLatest();
            notifyChanged();
        });
    }

    public void detachCapture() {
        runOnMain(() -> {
            capture = null;
            captureKind = -1;
            mirroring = false;
            pendingFrame = null;
            encoder.reset();
            resetTouchTrail();
            frameDirty = false;
            forceKeyframe = true;
            statusText = appContext.getString(R.string.status_text_stopped);
            watchStatus = "Start on phone";
            sendStatus();
            notifyChanged();
        });
    }

    public void onCaptureError(String message) {
        runOnMain(() -> {
            Log.w(TAG, "capture error: " + message);
            capture = null;
            captureKind = -1;
            mirroring = false;
            pendingFrame = null;
            encoder.reset();
            resetTouchTrail();
            frameDirty = false;
            forceKeyframe = true;
            statusText = message;
            watchStatus = "Capture error";
            sendStatus();
            notifyChanged();
            Runnable listener = captureErrorListener;
            if (listener != null) {
                listener.run();
            }
        });
    }

    /** Update the status line from outside (for example a fallback message). */
    public void setStatusText(String text) {
        runOnMain(() -> {
            statusText = text == null ? "" : text;
            notifyChanged();
        });
    }

    public void onWatchAppOpened(String watchId) {
        runOnMain(() -> {
            watchOpen = true;
            watchConfigured = false;
            watchSession = -1;
            forceKeyframe = true;
            if (hasLatestFrame()) {
                frameDirty = true;
            }
            sendConfig();
            sendStatus();
            if (mirroring) {
                trySendLatest();
            } else {
                NotificationHelper.showWatchOpened(appContext);
            }
            notifyChanged();
        });
    }

    public void onWatchAppClosed() {
        runOnMain(() -> {
            watchOpen = false;
            touchGesture.reset();
            notifyChanged();
        });
    }

    public void onWatchMessage(Map<Integer, WatchValue> message) {
        runOnMain(() -> {
            watchLastSeenMs = SystemClock.uptimeMillis();
            int kind = WatchProtocol.intValue(message, WatchProtocol.KEY_KIND, -1);
            if (kind != WatchProtocol.KIND_HELLO && kind != WatchProtocol.KIND_DEBUG && kind >= 0) {
                watchOpen = true;
                watchConfigured = true;
            }
            switch (kind) {
                case WatchProtocol.KIND_HELLO: {
                    int width = WatchProtocol.intValue(message, WatchProtocol.KEY_WIDTH, watchWidth);
                    int height = WatchProtocol.intValue(message, WatchProtocol.KEY_HEIGHT, watchHeight);
                    int inbox = WatchProtocol.intValue(message, WatchProtocol.KEY_MAX_INBOX, maxInbox);
                    int session = WatchProtocol.intValue(message, WatchProtocol.KEY_SEQ, 0);
                    int version = WatchProtocol.intValue(
                            message, WatchProtocol.KEY_VERSION, 1);
                    int flags = WatchProtocol.intValue(
                            message, WatchProtocol.KEY_FLAGS, 0);
                    onWatchHello(width, height, inbox, session, version, flags);
                    break;
                }
                case WatchProtocol.KIND_TOUCH: {
                    int command = WatchProtocol.intValue(message, WatchProtocol.KEY_CMD, 0);
                    int x = WatchProtocol.intValue(message, WatchProtocol.KEY_X, 0);
                    int y = WatchProtocol.intValue(message, WatchProtocol.KEY_Y, 0);
                    int duration = WatchProtocol.intValue(
                            message, WatchProtocol.KEY_DURATION, -1);
                    handleWatchTouch(command, x, y, duration);
                    break;
                }
                case WatchProtocol.KIND_PAN: {
                    int offset = WatchProtocol.intValue(message, WatchProtocol.KEY_Y, viewportOffset);
                    handlePan(offset);
                    break;
                }
                case WatchProtocol.KIND_KEY: {
                    int key = WatchProtocol.intValue(message, WatchProtocol.KEY_CMD, 0);
                    injectKey(key);
                    break;
                }
                case WatchProtocol.KIND_PATH:
                    handleWatchPath(message);
                    break;
                case WatchProtocol.KIND_MODE:
                    handleWatchMode(WatchProtocol.intValue(
                            message, WatchProtocol.KEY_CMD, -1));
                    break;
                case WatchProtocol.KIND_PREVIEW:
                    handleWatchPreview(
                            WatchProtocol.intValue(message, WatchProtocol.KEY_CMD, 0),
                            WatchProtocol.intValue(message, WatchProtocol.KEY_X, 0),
                            WatchProtocol.intValue(message, WatchProtocol.KEY_Y, 0));
                    break;
                case WatchProtocol.KIND_REQUEST:
                    forceKeyframe = true;
                    if (hasLatestFrame()) {
                        frameDirty = true;
                    }
                    trySendLatest();
                    break;
                case WatchProtocol.KIND_DEBUG:
                    Log.i("PebbleMirrorWatch",
                            WatchProtocol.textValue(message, WatchProtocol.KEY_TEXT));
                    break;
                default:
                    break;
            }
        });
    }

    private void onWatchHello(int width, int height, int inbox, int session,
                              int protocolVersion, int helloFlags) {
        int newWidth = Math.max(1, Math.min(512, width));
        int newHeight = Math.max(1, Math.min(512, height));
        int newInbox = Math.max(124, Math.min(65535, inbox));
        boolean firstOpen = !watchOpen;
        boolean sessionChanged = session != watchSession;
        watchSession = session;
        int newProtocolVersion = Math.max(1, protocolVersion);
        boolean newColorCapable = (helloFlags & WatchProtocol.HELLO_FLAG_COLOR_4BIT) != 0;
        boolean capabilityChanged = newColorCapable != watchColorCapable;
        boolean versionChanged = newProtocolVersion != watchProtocolVersion;
        boolean changed = newWidth != watchWidth || newHeight != watchHeight
                || newInbox != maxInbox || sessionChanged || versionChanged
                || capabilityChanged;

        watchWidth = newWidth;
        watchHeight = newHeight;
        maxInbox = newInbox;
        watchProtocolVersion = newProtocolVersion;
        watchColorCapable = newColorCapable;
        watchOpen = true;
        watchLastSeenMs = SystemClock.uptimeMillis();
        if (sessionChanged) {
            watchConfigured = false;
        }

        if (changed) {
            encoder.reset();
            forceKeyframe = true;
            if (capture != null) {
                capture.setWatchConfig(watchWidth, watchHeight, mode);
            }
            updateMaxOffset();
        }

        if (firstOpen || changed || !watchConfigured) {
            sendConfig();
            sendStatus();
            if (firstOpen && !mirroring) {
                NotificationHelper.showWatchOpened(appContext);
            }
            if (hasLatestFrame()) {
                frameDirty = true;
            }
            trySendLatest();
            notifyChanged();
        }
    }

    public void onScaledFrame(int[] pixels, int scaledWidth, int scaledHeight,
                              int phoneWidth, int phoneHeight) {
        if (pixels == null || scaledWidth <= 0 || scaledHeight <= 0) {
            return;
        }
        if (!firstFrameLogged) {
            firstFrameLogged = true;
            Log.i(TAG, "first capture frame kind=" + captureKind
                    + " phone=" + phoneWidth + "x" + phoneHeight
                    + " scaled=" + scaledWidth + "x" + scaledHeight
                    + " watch=" + watchWidth + "x" + watchHeight);
        }
        boolean phoneChanged;
        synchronized (pixelLock) {
            phoneChanged = this.phoneWidth != phoneWidth || this.phoneHeight != phoneHeight;
            this.phoneWidth = phoneWidth;
            this.phoneHeight = phoneHeight;
            latestPixels = pixels;
            latestScaledWidth = scaledWidth;
            latestScaledHeight = scaledHeight;
            latestPhoneWidth = phoneWidth;
            latestPhoneHeight = phoneHeight;
            frameDirty = true;
        }
        updateMaxOffset();
        if (phoneChanged) {
            main.post(this::sendConfig);
        }
        main.post(this::trySendLatest);
    }

    private void updateMaxOffset() {
        int w = phoneWidth;
        int h = phoneHeight;
        if (w <= 0 || h <= 0) {
            maxOffset = 0;
            viewportOffset = 0;
            return;
        }
        if (isBlindCapture()) {
            // Blind mode maps the whole watch face to the whole phone screen,
            // so there is no viewport to pan.
            maxOffset = 0;
            viewportOffset = 0;
            return;
        }
        ViewportMapper.Scale geometry = ViewportMapper.compute(
                w, h, watchWidth, watchHeight, mode);
        maxOffset = geometry.maxOffset;
        viewportOffset = ViewportMapper.clampOffset(viewportOffset, maxOffset);
    }

    private boolean isBlindCapture() {
        CaptureSource current = capture;
        return current != null && current.isBlind();
    }

    private void handleWatchTouch(int command, int watchX, int watchY, int durationMs) {
        if (phoneWidth <= 0 || phoneHeight <= 0) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (command == WatchProtocol.TOUCH_DOWN) {
            int[] point = mapToPhone(watchX, watchY);
            touchGesture.down(point[0], point[1], now);
            TouchTrailOverlay.clear();
            TouchTrailOverlay.add(point[0], point[1]);
        } else if (command == WatchProtocol.TOUCH_MOVE) {
            int[] point = mapToPhone(watchX, watchY);
            touchGesture.move(point[0], point[1]);
            TouchTrailOverlay.add(point[0], point[1]);
        } else if (command == WatchProtocol.TOUCH_UP) {
            int[] point = mapToPhone(watchX, watchY);
            TouchGesture.Result result = touchGesture.up(
                    point[0], point[1], now, durationMs);
            TouchTrailOverlay.add(point[0], point[1]);
            injectGesture(result);
        } else if (command == WatchProtocol.TOUCH_TAP) {
            // A quick tap already sent TOUCH_DOWN; discard that pending
            // gesture before injecting the direct tap.
            touchGesture.reset();
            int[] point = mapToPhone(watchX, watchY);
            Log.i(TAG, "watch tap " + watchX + "," + watchY + " -> phone "
                    + point[0] + "," + point[1]);
            TouchTrailOverlay.clear();
            TouchTrailOverlay.add(point[0], point[1]);
            injectTap(point[0], point[1]);
        } else if (command == WatchProtocol.TOUCH_LONG) {
            touchGesture.reset();
            int[] point = mapToPhone(watchX, watchY);
            Log.i(TAG, "watch long " + watchX + "," + watchY + " -> phone "
                    + point[0] + "," + point[1]);
            TouchTrailOverlay.clear();
            TouchTrailOverlay.add(point[0], point[1]);
            injectLongPress(point[0], point[1]);
        }
    }

    private void resetTouchTrail() {
        TouchTrailOverlay.clear();
    }

    private void handleWatchPreview(int command, int watchX, int watchY) {
        if (phoneWidth <= 0 || phoneHeight <= 0) {
            return;
        }
        CaptureSource current = capture;
        if (current instanceof com.pebblemirror.companion.capture.BlindCapture) {
            ((com.pebblemirror.companion.capture.BlindCapture) current)
                    .onTouchPreview(command, watchX, watchY);
        }
        int[] point = mapToPhone(watchX, watchY);
        if (command == WatchProtocol.TOUCH_DOWN) {
            TouchTrailOverlay.clear();
        }
        TouchTrailOverlay.add(point[0], point[1]);
    }

    private void handleWatchMode(int requested) {
        if (requested != WatchProtocol.MODE_VIEWPORT
                && requested != WatchProtocol.MODE_FIT) {
            return;
        }
        if (isBlindCapture()) {
            // No viewport exists in blind mode; the synthetic image is
            // watch-sized and always fits.
            return;
        }
        if (settings.getMode() == requested) {
            return;
        }
        Log.i(TAG, "watch mode -> " + requested);
        settings.setMode(requested);
        settings.save(appContext);
        setSettings(settings);
        sendStatus();
    }

    private void handleWatchPath(Map<Integer, WatchValue> message) {
        if (phoneWidth <= 0 || phoneHeight <= 0) {
            return;
        }
        int count = WatchProtocol.intValue(
                message, WatchProtocol.KEY_POINT_COUNT, 0);
        int duration = WatchProtocol.intValue(
                message, WatchProtocol.KEY_DURATION, 300);
        byte[] data = WatchProtocol.bytesValue(message, WatchProtocol.KEY_DATA);
        if (count < 2 || count > 512 || data == null || data.length < count * 4) {
            return;
        }

        List<int[]> points = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int wx = (data[i * 4] & 0xff) | ((data[i * 4 + 1] & 0xff) << 8);
            int wy = (data[i * 4 + 2] & 0xff) | ((data[i * 4 + 3] & 0xff) << 8);
            int[] point = mapToPhone(wx, wy);
            if (points.isEmpty()
                    || points.get(points.size() - 1)[0] != point[0]
                    || points.get(points.size() - 1)[1] != point[1]) {
                points.add(point);
            }
        }
        if (points.size() < 2) {
            return;
        }

        TouchTrailOverlay.clear();
        for (int[] point : points) {
            TouchTrailOverlay.add(point[0], point[1]);
        }

        touchGesture.reset();
        GestureInjector injector = currentInjector();
        Log.i(TAG, "watch path " + points.size() + " points, "
                + duration + "ms via " + injector.describe());
        if (!injector.path(points, duration)) {
            reportNoInjector();
        }
    }

    private void handlePan(int newOffset) {
        int clamped = ViewportMapper.clampOffset(newOffset, maxOffset);
        if (clamped == viewportOffset) {
            return;
        }
        viewportOffset = clamped;
        forceKeyframe = true;
        if (hasLatestFrame()) {
            frameDirty = true;
        }
        trySendLatest();
    }

    private void injectGesture(TouchGesture.Result result) {
        if (result == null) {
            return;
        }
        GestureInjector injector = currentInjector();
        boolean ok;
        if (result.type == TouchGesture.TYPE_TAP) {
            ok = injector.tap(result.x1, result.y1);
        } else if (result.type == TouchGesture.TYPE_LONG_PRESS) {
            ok = injector.longPress(result.x1, result.y1);
        } else {
            ok = injector.swipe(result.x1, result.y1, result.x2, result.y2,
                    result.durationMs);
        }
        if (!ok) {
            reportNoInjector();
        }
    }

    private void injectTap(int x, int y) {
        GestureInjector injector = currentInjector();
        Log.i(TAG, "inject tap with " + injector.describe() + " at " + x + "," + y);
        if (!injector.tap(x, y)) {
            reportNoInjector();
        }
    }

    private void injectLongPress(int x, int y) {
        GestureInjector injector = currentInjector();
        Log.i(TAG, "inject long with " + injector.describe() + " at " + x + "," + y);
        if (!injector.longPress(x, y)) {
            reportNoInjector();
        }
    }

    private void injectKey(int key) {
        GestureInjector injector = currentInjector();
        if (!injector.key(key)) {
            reportNoInjector();
        }
    }

    private GestureInjector currentInjector() {
        return InjectorFactory.create(settings.getInjector());
    }

    private void reportNoInjector() {
        statusText = appContext.getString(R.string.status_text_no_injector);
        notifyChanged();
    }

    private int[] mapToPhone(int watchX, int watchY) {
        if (isBlindCapture()) {
            // Whole watch face -> whole phone screen. Blind mode has no
            // picture, so there is no aspect-correct framing to preserve.
            int w = Math.max(1, phoneWidth);
            int h = Math.max(1, phoneHeight);
            int x = (int) Math.round((double) watchX * (w - 1)
                    / Math.max(1, watchWidth - 1));
            int y = (int) Math.round((double) watchY * (h - 1)
                    / Math.max(1, watchHeight - 1));
            x = Math.max(0, Math.min(w - 1, x));
            y = Math.max(0, Math.min(h - 1, y));
            return new int[]{x, y};
        }
        ViewportMapper.Scale geometry = ViewportMapper.compute(
                Math.max(1, phoneWidth), Math.max(1, phoneHeight),
                watchWidth, watchHeight, mode);
        return ViewportMapper.mapToPhone(watchX, watchY, geometry, viewportOffset);
    }

    private int maxFramesInFlight(WatchLink currentLink) {
        // PebbleKit2 handles concurrent requests; the legacy broadcast path is
        // serialized inside the Pebble app. Colour frames are additionally
        // paced by an in-flight byte budget (see canSendFrame).
        return currentLink.supportsPipelining() ? 3 : 1;
    }

    private int estimateFrameBytes(FrameEncoder.TileFrame frame) {
        int dataBytes = WatchProtocol.encodedFrameBytes(frame, maxInbox);
        int chunks = WatchProtocol.frameMessageCount(frame, maxInbox);
        int overhead = 128 + (frame.colorMode ? FrameEncoder.COLOR_PALETTE_SIZE : 0);
        return dataBytes + chunks * overhead;
    }

    private boolean canSendFrame(FrameEncoder.TileFrame frame, WatchLink currentLink) {
        if (sendsInFlight >= maxFramesInFlight(currentLink)) {
            return false;
        }
        if (!frame.colorMode || !currentLink.supportsPipelining()) {
            return true;
        }
        // Keyframes rebuild the whole palette and are large; let them go alone.
        if (frame.keyframe) {
            return sendsInFlight == 0;
        }
        // Small/medium deltas can overlap (up to 3 frames) as long as the
        // estimated total stays below the watch's 8K AppMessage inbox with a
        // safety margin. This hides the per-message round trip without the
        // NACK/keyframe storm seen when several keyframes were pipelined.
        if (sendsInFlight == 0) {
            return true;
        }
        int budget = Math.max(1024, maxInbox - 500);
        return inFlightBytes + estimateFrameBytes(frame) <= budget;
    }

    private void trySendLatest() {
        WatchLink currentLink = link;
        if (!watchOpen || currentLink == null || !mirroring) {
            return;
        }
        if (!currentLink.supportsPipelining() && currentLink.isBusy()) {
            return;
        }
        // A forced keyframe (mode/pan/capture change, watch request) supersedes
        // any encoded delta waiting for budget. That delta already advanced the
        // encoder's diff base but was never sent, so reset the encoder too: the
        // upcoming keyframe is self-contained and resets the watch's base.
        // Never drop an encoded delta while keeping its base: that leaves stale
        // tiles (previous video frame) on the watch until the next keyframe.
        if (forceKeyframe && pendingFrame != null) {
            pendingFrame = null;
            encoder.reset();
        }
        if (pendingFrame != null) {
            if (canSendFrame(pendingFrame, currentLink)) {
                FrameEncoder.TileFrame frame = pendingFrame;
                pendingFrame = null;
                sendFrame(currentLink, frame);
            }
            // Otherwise keep waiting; newer captures coalesce in latestPixels and
            // are encoded only after this pending frame is delivered.
            return;
        }
        if (sendsInFlight >= maxFramesInFlight(currentLink)) {
            return;
        }
        if (colorEnabled() && sendsInFlight > 0) {
            if (forceKeyframe) {
                // Keyframes rebuild the palette and all tiles; send them alone so
                // a multi-chunk keyframe can never interleave with a delta.
                return;
            }
            int budget = Math.max(1024, maxInbox - 500);
            if (inFlightBytes + lastSentEstimateBytes > budget) {
                // The previous frame was already large; let this capture coalesce
                // instead of encoding a frame that likely cannot be in flight.
                return;
            }
        }

        final int[] pixels;
        final int scaledWidth;
        final int scaledHeight;
        final int phoneW;
        final int phoneH;
        synchronized (pixelLock) {
            if (!frameDirty || latestPixels == null) {
                return;
            }
            pixels = latestPixels;
            latestPixels = null;
            scaledWidth = latestScaledWidth;
            scaledHeight = latestScaledHeight;
            phoneW = latestPhoneWidth;
            phoneH = latestPhoneHeight;
            frameDirty = false;
        }

        final boolean blind = isBlindCapture();
        if (blind) {
            maxOffset = 0;
            viewportOffset = 0;
        } else {
            ViewportMapper.Scale geometry = ViewportMapper.compute(
                    Math.max(1, phoneW), Math.max(1, phoneH),
                    watchWidth, watchHeight, mode);
            maxOffset = geometry.maxOffset;
            viewportOffset = ViewportMapper.clampOffset(viewportOffset, maxOffset);
        }

        if (!blind && TouchOverlayController.isShowing()) {
            TouchTrailOverlay.eraseFromFrame(pixels, scaledWidth, scaledHeight,
                    phoneW, phoneH);
        }

        final FrameEncoder.TileFrame frame;
        try {
            frame = encoder.encode(pixels, scaledWidth, scaledHeight,
                    watchWidth, watchHeight, mode, viewportOffset, maxOffset,
                    forceKeyframe, settings.ditherMode(), colorEnabled());
        } catch (Throwable t) {
            Log.e(TAG, "frame encode failed", t);
            encoder.reset();
            forceKeyframe = true;
            frameDirty = true;
            statusText = appContext.getString(R.string.status_text_encode_failed);
            notifyChanged();
            return;
        }
        forceKeyframe = false;

        if (frame.tiles.isEmpty()) {
            if (hasLatestFrame()) {
                frameDirty = true;
            }
            return;
        }

        if (!canSendFrame(frame, currentLink)) {
            pendingFrame = frame;
            return;
        }
        sendFrame(currentLink, frame);
    }

    private void sendFrame(WatchLink currentLink, FrameEncoder.TileFrame frame) {
        final boolean blind = isBlindCapture();
        final int frameBytes = estimateFrameBytes(frame);
        sendsInFlight++;
        inFlightBytes += frameBytes;
        lastSentEstimateBytes = frameBytes;
        final long sendStartedMs = SystemClock.uptimeMillis();
        statsTilesSent += frame.tiles.size();
        if (frame.keyframe) {
            statsKeyframes++;
        }
        try {
            currentLink.sendFrame(frame, maxInbox, success -> main.post(() -> {
                sendsInFlight = Math.max(0, sendsInFlight - 1);
                inFlightBytes = Math.max(0, inFlightBytes - frameBytes);
                if (!success) {
                    pendingFrame = null;
                    encoder.reset();
                    forceKeyframe = true;
                    frameDirty = true;
                    statusText = appContext.getString(R.string.status_text_send_failed);
                    notifyChanged();
                } else {
                    statsFramesSent++;
                    statsAckCount++;
                    statsAckTotalMs += Math.max(0,
                            SystemClock.uptimeMillis() - sendStartedMs);
                    String runningText = appContext.getString(blind
                            ? R.string.status_text_blind_running
                            : R.string.status_text_running);
                    if (!runningText.equals(statusText)) {
                        statusText = runningText;
                        notifyChanged();
                    }
                }
                if (hasLatestFrame()) {
                    frameDirty = true;
                }
                trySendLatest();
            }));
        } catch (Throwable t) {
            sendsInFlight = Math.max(0, sendsInFlight - 1);
            inFlightBytes = Math.max(0, inFlightBytes - frameBytes);
            pendingFrame = null;
            encoder.reset();
            forceKeyframe = true;
            frameDirty = true;
            statusText = appContext.getString(R.string.status_text_send_failed);
            Log.e(TAG, "sendFrame failed", t);
            notifyChanged();
        }
    }

    private boolean hasLatestFrame() {
        synchronized (pixelLock) {
            return latestPixels != null;
        }
    }

    /**
     * Colour (protocol v3, 16-colour 4-bit palette) is only produced by the
     * Shizuku video source and a v3 PBW that reports the 4-bit capability.
     * Older PBWs keep the 1-bit path; old APKs never see the v3 capability bit
     * and stay mono with a new PBW.
     */
    private boolean colorEnabled() {
        return watchProtocolVersion >= WatchProtocol.PROTOCOL_VERSION
                && watchColorCapable
                && captureKind == CaptureSource.KIND_SHIZUKU_VIDEO;
    }

    /** True when the current streaming setup actually renders in colour. */
    public boolean isColorActive() {
        return colorEnabled();
    }

    private void sendConfig() {
        WatchLink current = link;
        if (current == null) {
            return;
        }
        current.send(WatchProtocol.config(watchWidth, watchHeight, maxOffset,
                mode, mirroring, colorEnabled(), watchStatus));
    }

    private void sendStatus() {
        WatchLink current = link;
        if (current != null && watchOpen) {
            current.send(WatchProtocol.status(mirroring, watchStatus));
        }
    }

    private void notifyChanged() {
        main.post(() -> {
            for (Listener listener : listeners) {
                try {
                    listener.onMirrorStateChanged();
                } catch (Throwable t) {
                    Log.w(TAG, "listener failed", t);
                }
            }
        });
    }

    private void runOnMain(Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run();
        } else {
            main.post(runnable);
        }
    }

    public boolean isMirroring() {
        return mirroring;
    }

    public boolean isWatchOpen() {
        return watchOpen;
    }

    public int getPhoneWidth() {
        return phoneWidth;
    }

    public int getPhoneHeight() {
        return phoneHeight;
    }

    public int getWatchWidth() {
        return watchWidth;
    }

    public int getWatchHeight() {
        return watchHeight;
    }

    public String getStatusText() {
        return statusText;
    }

    /** One of {@link CaptureSource#KIND_MEDIA_PROJECTION} etc., or -1. */
    public int getCaptureKind() {
        return captureKind;
    }

    public boolean isBlindMode() {
        return captureKind == CaptureSource.KIND_BLIND;
    }

    public String getInjectorDescription() {
        return InjectorFactory.describe(appContext, settings.getInjector());
    }
}


