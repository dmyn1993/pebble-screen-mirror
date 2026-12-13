package com.pebblemirror.companion;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.pebblemirror.companion.capture.BlindCapture;
import com.pebblemirror.companion.capture.CaptureSource;
import com.pebblemirror.companion.capture.ScreenCapture;
import com.pebblemirror.companion.capture.ShizukuScreenCapture;
import com.pebblemirror.companion.capture.ShizukuVideoCapture;
import com.pebblemirror.companion.inject.ShizukuCompat;
import com.pebblemirror.companion.pebble.LegacyPebbleLink;
import com.pebblemirror.companion.pebble.PebbleKit2Link;

/**
 * Foreground service that owns the mirror session: the capture source (system
 * MediaProjection, Shizuku screenshots, or the blind fallback), the PebbleKit
 * bridge and the fallback chain between them.
 *
 * <p>Fallback order: the requested source first; on failure AUTO tries Shizuku
 * after the system capture, and if "blind fallback" is enabled the service then
 * switches to blind control (touch injection only, no picture).</p>
 */
public final class MirrorService extends Service {
    private static final String TAG = "PebbleMirrorService";
    public static final String ACTION_START = "com.pebblemirror.companion.START";
    public static final String ACTION_STOP = "com.pebblemirror.companion.STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_REQUESTED_CAPTURE = "requested_capture";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private CaptureSource capture;
    private LegacyPebbleLink link;
    private PebbleKit2Link pebbleKit2Link;
    private MirrorController controller;
    private MediaProjection projection;
    private int requestedCapture = MirrorSettings.CAPTURE_AUTO;
    private int activeKind = -1;
    private int foregroundKind = -1;
    private boolean fallbackInProgress;
    private boolean destroyed;
    private static volatile boolean running;

    public static boolean isRunning() {
        return running;
    }

    public static void startProjection(Context context, int resultCode, Intent data,
                                       int requestedCapture) {
        Intent intent = new Intent(context, MirrorService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
                .putExtra(EXTRA_REQUESTED_CAPTURE, requestedCapture);
        ContextCompat.startForegroundService(context, intent);
    }

    /** Start Shizuku capture or blind control; no projection consent needed. */
    public static void startCapture(Context context, int requestedCapture) {
        Intent intent = new Intent(context, MirrorService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_REQUESTED_CAPTURE, requestedCapture);
        ContextCompat.startForegroundService(context, intent);
    }

    public static void stop(Context context) {
        context.stopService(new Intent(context, MirrorService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ScreenTimeoutManager.begin(this);
        TouchOverlayController.start(this);
        NotificationHelper.ensureChannel(this);
        MirrorController.init(this);
        controller = MirrorController.get();
        link = new LegacyPebbleLink(this, MirrorController.WATCHAPP_UUID,
                controller::onWatchMessage);
        controller.attachLink(link);
        // Newer PBWs declare this app as their PebbleKit2 companion. The
        // official app then opens a PebbleKit2 session on the watchapp launch;
        // when that happens we switch from the legacy broadcast transport to
        // the pipelined PebbleKit2 transport.
        pebbleKit2Link = new PebbleKit2Link(this, MirrorController.WATCHAPP_UUID,
                controller::onWatchMessage);
        pebbleKit2Link.setSessionChangedListener(
                () -> controller.attachLink(pebbleKit2Link));
        pebbleKit2Link.setSessionEndedListener(controller::onWatchAppClosed);
        running = true;
        MirrorTileService.requestRefresh(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(intent.getAction())) {
            return START_NOT_STICKY;
        }

        MirrorSettings settings = controller.getSettings();
        requestedCapture = intent.getIntExtra(
                EXTRA_REQUESTED_CAPTURE, settings.getCapture());

        int firstKind;
        if (requestedCapture == MirrorSettings.CAPTURE_BLIND) {
            firstKind = CaptureSource.KIND_BLIND;
        } else if (requestedCapture == MirrorSettings.CAPTURE_SHIZUKU) {
            // Shizuku now means the high frame rate H.264 video pipeline; if it
            // fails the service falls back to the screenshot path and then to
            // blind control.
            firstKind = CaptureSource.KIND_SHIZUKU_VIDEO;
        } else if (requestedCapture == MirrorSettings.CAPTURE_AUTO
                && ShizukuCompat.isAvailable()) {
            // AUTO prefers the highest frame rate source when Shizuku is
            // available; the fallback chain then goes video -> screenshot ->
            // blind instead of showing the MediaProjection consent dialog.
            firstKind = CaptureSource.KIND_SHIZUKU_VIDEO;
        } else {
            // PROJECTION (and AUTO without Shizuku) use the system capture.
            firstKind = CaptureSource.KIND_MEDIA_PROJECTION;
        }
        Log.i(TAG, "mirror start requested=" + requestedCapture + " firstKind=" + firstKind);
        if (!enterForeground(firstKind)) {
            return START_NOT_STICKY;
        }
        activeKind = firstKind;

        // Best effort: open the watchapp so the user does not have to find it
        // in the launcher after granting screen capture.
        LegacyPebbleLink.launchWatchapp(this, MirrorController.WATCHAPP_UUID);
        PebbleKit2Link kit2 = pebbleKit2Link;
        if (kit2 != null) {
            kit2.startWatchapp();
        }

        if (firstKind == CaptureSource.KIND_MEDIA_PROJECTION) {
            startProjectionCapture(intent);
        } else if (firstKind == CaptureSource.KIND_SHIZUKU_VIDEO) {
            startShizukuVideoCapture(null);
        } else if (firstKind == CaptureSource.KIND_SHIZUKU) {
            startShizukuCapture(null);
        } else {
            startBlindCapture(null);
        }
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------------
    // Capture source startup
    // ------------------------------------------------------------------

    private void startProjectionCapture(Intent intent) {
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
        Intent resultData;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
        } else {
            //noinspection deprecation
            resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        }
        if (resultData == null) {
            Log.e(TAG, "Missing MediaProjection result data");
            handleSourceFailure(CaptureSource.KIND_MEDIA_PROJECTION,
                    getString(R.string.capture_error_virtual_display));
            return;
        }
        // Stop the previous source before consuming the one-shot projection
        // token. Creating the new projection and then stopping it (the old
        // startSource() behaviour) made the second startForeground() call fail
        // with "requires android:project_media".
        stopCurrentCapture();
        MediaProjection created = null;
        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            created = manager.getMediaProjection(resultCode, resultData);
        } catch (Throwable t) {
            Log.e(TAG, "getMediaProjection failed", t);
        }
        if (created == null) {
            Log.e(TAG, "getMediaProjection returned null");
            handleSourceFailure(CaptureSource.KIND_MEDIA_PROJECTION,
                    getString(R.string.capture_error_virtual_display));
            return;
        }
        projection = created;
        MirrorSettings settings = controller.getSettings();
        ScreenCapture source = new ScreenCapture(this, created,
                callback(CaptureSource.KIND_MEDIA_PROJECTION),
                controller.getWatchWidth(), controller.getWatchHeight(),
                settings.getMode(), CaptureSource.TARGET_FPS);
        startSource(source, CaptureSource.KIND_MEDIA_PROJECTION, null);
    }

    private void startShizukuVideoCapture(@Nullable String note) {
        if (!ShizukuCompat.isAvailable()) {
            handleSourceFailure(CaptureSource.KIND_SHIZUKU_VIDEO,
                    getString(R.string.capture_error_shizuku_not_authorized));
            return;
        }
        stopCurrentCapture();
        MirrorSettings settings = controller.getSettings();
        ShizukuVideoCapture source = new ShizukuVideoCapture(this,
                callback(CaptureSource.KIND_SHIZUKU_VIDEO),
                controller.getWatchWidth(), controller.getWatchHeight(),
                settings.getMode(), CaptureSource.TARGET_FPS);
        startSource(source, CaptureSource.KIND_SHIZUKU_VIDEO, note);
    }

    private void startShizukuCapture(@Nullable String note) {
        if (!ShizukuCompat.isAvailable()) {
            handleSourceFailure(CaptureSource.KIND_SHIZUKU,
                    getString(R.string.capture_error_shizuku_not_authorized));
            return;
        }
        stopCurrentCapture();
        MirrorSettings settings = controller.getSettings();
        ShizukuScreenCapture source = new ShizukuScreenCapture(this,
                callback(CaptureSource.KIND_SHIZUKU),
                controller.getWatchWidth(), controller.getWatchHeight(),
                settings.getMode(), CaptureSource.TARGET_FPS);
        startSource(source, CaptureSource.KIND_SHIZUKU, note);
    }

    private void startBlindCapture(@Nullable String note) {
        stopCurrentCapture();
        MirrorSettings settings = controller.getSettings();
        BlindCapture source = new BlindCapture(this,
                callback(CaptureSource.KIND_BLIND),
                controller.getWatchWidth(), controller.getWatchHeight(),
                settings.getMode(), CaptureSource.TARGET_FPS);
        startSource(source, CaptureSource.KIND_BLIND, note);
    }

    private void startSource(CaptureSource source, int kind, @Nullable String note) {
        if (destroyed) {
            return;
        }
        activeKind = kind;
        Log.i(TAG, "starting capture source kind=" + kind + " note=" + note);
        if (!enterForeground(kind)) {
            return;
        }
        capture = source;
        try {
            source.start();
        } catch (Throwable t) {
            Log.e(TAG, "Unable to start capture source " + kind, t);
            handleSourceFailure(kind, getString(R.string.capture_error_create,
                    String.valueOf(t.getMessage())));
            return;
        }
        controller.attachCapture(source, note);
    }

    private CaptureSource.Callback callback(int kind) {
        return new CaptureSource.Callback() {
            @Override
            public void onScaledFrame(int[] pixels, int scaledWidth, int scaledHeight,
                                      int phoneWidth, int phoneHeight) {
                MirrorController current = controller;
                if (current != null && activeKind == kind) {
                    current.onScaledFrame(pixels, scaledWidth, scaledHeight,
                            phoneWidth, phoneHeight);
                }
            }

            @Override
            public void onCaptureError(String message) {
                MirrorController current = controller;
                if (current != null && activeKind == kind) {
                    current.onCaptureError(message);
                }
                handleSourceFailure(kind, message);
            }
        };
    }

    // ------------------------------------------------------------------
    // Fallback chain
    // ------------------------------------------------------------------

    /**
     * Called when the active source reports a fatal capture error. Chooses the
     * next source to try (or stops the session when none is left).
     */
    private void handleSourceFailure(int kind, String message) {
        mainHandler.post(() -> {
            if (destroyed || activeKind != kind || fallbackInProgress) {
                return;
            }
            fallbackInProgress = true;
            int nextKind = chooseFallback(kind);
            if (nextKind < 0) {
                Log.w(TAG, "no fallback after " + kind + " failure: " + message);
                fallbackInProgress = false;
                stopSelf();
                return;
            }
            String note;
            if (nextKind == CaptureSource.KIND_BLIND) {
                note = getString(R.string.fallback_to_blind);
            } else if (nextKind == CaptureSource.KIND_SHIZUKU) {
                note = getString(R.string.fallback_video_to_screenshot);
            } else {
                note = getString(R.string.fallback_to_shizuku_video);
            }
            Log.i(TAG, "capture fallback " + kind + " -> " + nextKind);
            fallbackInProgress = false;
            if (nextKind == CaptureSource.KIND_SHIZUKU_VIDEO) {
                startShizukuVideoCapture(note);
            } else if (nextKind == CaptureSource.KIND_SHIZUKU) {
                startShizukuCapture(note);
            } else {
                startBlindCapture(note);
            }
        });
    }

    private int chooseFallback(int failedKind) {
        boolean blindFallback = controller.getSettings().isBlindFallback();
        if (failedKind == CaptureSource.KIND_MEDIA_PROJECTION) {
            if (requestedCapture == MirrorSettings.CAPTURE_AUTO
                    && ShizukuCompat.isAvailable()) {
                return CaptureSource.KIND_SHIZUKU_VIDEO;
            }
            if (blindFallback) {
                return CaptureSource.KIND_BLIND;
            }
            return -1;
        }
        if (failedKind == CaptureSource.KIND_SHIZUKU_VIDEO) {
            // The high frame rate video pipeline may fail on ROMs that block
            // virtual displays or hardware encoders; the screenshot path is a
            // reliable second choice before dropping to blind control.
            if (ShizukuCompat.isAvailable()) {
                return CaptureSource.KIND_SHIZUKU;
            }
            if (blindFallback) {
                return CaptureSource.KIND_BLIND;
            }
            return -1;
        }
        if (failedKind == CaptureSource.KIND_SHIZUKU) {
            if (blindFallback) {
                return CaptureSource.KIND_BLIND;
            }
            return -1;
        }
        return -1;
    }

    // ------------------------------------------------------------------
    // Foreground service / lifecycle
    // ------------------------------------------------------------------

    /** @return true when the foreground service could be (re)started/updated. */
    private boolean enterForeground(int kind) {
        if (foregroundKind == kind) {
            return true;
        }
        Notification notification = NotificationHelper.buildServiceNotification(this, kind);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                int type = kind == CaptureSource.KIND_MEDIA_PROJECTION
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                startForeground(NotificationHelper.SERVICE_NOTIFICATION_ID, notification, type);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && kind == CaptureSource.KIND_MEDIA_PROJECTION) {
                startForeground(NotificationHelper.SERVICE_NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NotificationHelper.SERVICE_NOTIFICATION_ID, notification);
            }
            foregroundKind = kind;
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "startForeground failed for kind " + kind, t);
            stopSelf();
            return false;
        }
    }

    private void stopCurrentCapture() {
        CaptureSource current = capture;
        capture = null;
        if (current != null) {
            try {
                current.stop();
            } catch (Throwable t) {
                Log.w(TAG, "capture stop failed", t);
            }
        }
        if (projection != null) {
            try {
                projection.stop();
            } catch (Throwable ignored) {
            }
            projection = null;
        }
        if (controller != null) {
            controller.detachCapture();
        }
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        foregroundKind = -1;
        running = false;
        MirrorTileService.requestRefresh(this);
        ScreenTimeoutManager.end(this);
        TouchOverlayController.stop();
        // Tell the watch immediately; the normal queued status would be dropped
        // when LegacyPebbleLink.close() clears its queue below.
        LegacyPebbleLink.sendStatusNow(this, MirrorController.WATCHAPP_UUID,
                false, "Start on phone");
        PebbleKit2Link kit2 = pebbleKit2Link;
        if (kit2 != null && kit2.isSessionActive()) {
            kit2.send(com.pebblemirror.companion.protocol.WatchProtocol.status(
                    false, "Start on phone"));
        }
        if (capture != null) {
            capture.stop();
            capture = null;
        }
        if (projection != null) {
            try {
                projection.stop();
            } catch (Throwable ignored) {
            }
            projection = null;
        }
        if (controller != null) {
            controller.detachCapture();
            controller.detachLink(link);
            controller.detachLink(kit2);
        }
        if (link != null) {
            link.close();
            link = null;
        }
        if (pebbleKit2Link != null) {
            pebbleKit2Link.close();
            pebbleKit2Link = null;
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
