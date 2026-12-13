package com.pebblemirror.companion.pebble;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.pebblemirror.companion.capture.FrameEncoder;
import com.pebblemirror.companion.protocol.WatchProtocol;
import com.pebblemirror.companion.protocol.WatchValue;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * PebbleKit2 transport. The official Pebble app handles every PebbleKit2
 * request on its own coroutine, so several AppMessages may be in flight at
 * once (pipelining) instead of waiting a full BLE round trip for each message.
 *
 * <p>The session only exists when the installed PBW declares this app in its
 * {@code companionApp} metadata; with an older PBW this link stays inactive and
 * the legacy broadcast transport keeps working.</p>
 */
public final class PebbleKit2Link implements WatchLink {
    private static final String TAG = "PebbleMirrorKit2";

    private final Context context;
    private final UUID watchappUuid;
    private final LegacyPebbleLink.Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean closed;
    private volatile boolean sessionActive;
    private volatile Runnable sessionChanged;
    private volatile Runnable sessionEnded;
    private volatile Runnable idleListener;

    public PebbleKit2Link(Context context, UUID watchappUuid,
                          LegacyPebbleLink.Listener listener) {
        this.context = context.getApplicationContext();
        this.watchappUuid = watchappUuid;
        this.listener = listener;
        PebbleKit2Bridge.register(this);
    }

    /** Called when the Pebble app opens a PebbleKit2 session for our watchapp. */
    public void setSessionChangedListener(Runnable listener) {
        this.sessionChanged = listener;
    }

    public void setSessionEndedListener(Runnable listener) {
        this.sessionEnded = listener;
    }

    public boolean isSessionActive() {
        return sessionActive;
    }

    /** Ask the official app to start the watchapp (works without companion permission). */
    public void startWatchapp() {
        try {
            PebbleKit2Client.startApp(context, watchappUuid, success ->
                    Log.i(TAG, "PebbleKit2 startApp: success=" + success));
        } catch (Throwable t) {
            Log.w(TAG, "PebbleKit2 startApp failed", t);
        }
    }

    // ------------------------------------------------------------------
    // Session events from PebbleKit2Bridge (listener service)
    // ------------------------------------------------------------------

    void onSessionOpened(UUID uuid) {
        if (closed || uuid == null || !uuid.equals(watchappUuid)) {
            return;
        }
        if (sessionActive) {
            return;
        }
        sessionActive = true;
        Log.i(TAG, "PebbleKit2 session opened");
        main.post(() -> {
            Runnable changed = sessionChanged;
            if (changed != null) {
                changed.run();
            }
        });
    }

    void onSessionClosed(UUID uuid) {
        if (closed || uuid == null || !uuid.equals(watchappUuid)) {
            return;
        }
        sessionActive = false;
        Log.i(TAG, "PebbleKit2 session closed");
        main.post(() -> {
            Runnable ended = sessionEnded;
            if (ended != null) {
                ended.run();
            }
        });
    }

    void onSessionMessage(UUID uuid, Map<Integer, WatchValue> message) {
        if (closed || uuid == null || !uuid.equals(watchappUuid) || message == null) {
            return;
        }
        boolean wasActive = sessionActive;
        sessionActive = true;
        main.post(() -> {
            if (!wasActive) {
                Log.i(TAG, "PebbleKit2 session inferred from inbound message");
                Runnable changed = sessionChanged;
                if (changed != null) {
                    changed.run();
                }
            }
            if (listener != null) {
                listener.onMessage(message);
            }
        });
    }

    // ------------------------------------------------------------------
    // WatchLink
    // ------------------------------------------------------------------

    @Override
    public void send(Map<Integer, WatchValue> message) {
        sendMessage(message, null);
    }

    @Override
    public void sendFrame(FrameEncoder.TileFrame frame, int maxInboxBytes,
                          FrameCallback callback) {
        List<Map<Integer, WatchValue>> messages =
                WatchProtocol.frameMessages(frame, maxInboxBytes);
        if (!messages.isEmpty()) {
            Map<Integer, WatchValue> colors = WatchProtocol.colorUpdates(frame);
            if (colors != null) {
                messages.add(0, colors);
            }
        }
        if (messages.isEmpty()) {
            if (callback != null) {
                callback.onResult(true);
            }
            return;
        }
        sendFrameChunk(messages, 0, callback);
    }

    private void sendFrameChunk(List<Map<Integer, WatchValue>> messages, int index,
                                FrameCallback callback) {
        if (closed) {
            if (callback != null) {
                callback.onResult(false);
            }
            return;
        }
        if (index >= messages.size()) {
            if (callback != null) {
                callback.onResult(true);
            }
            return;
        }
        sendMessage(messages.get(index), success -> {
            if (!success) {
                Log.w(TAG, "frame chunk " + index + "/" + messages.size() + " failed");
                if (callback != null) {
                    callback.onResult(false);
                }
                return;
            }
            sendFrameChunk(messages, index + 1, callback);
        });
    }

    private void sendMessage(Map<Integer, WatchValue> message, FrameCallback callback) {
        if (closed) {
            if (callback != null) {
                callback.onResult(false);
            }
            return;
        }
        try {
            PebbleKit2Client.sendData(context, watchappUuid, message, (success, detail) -> {
                if (!success) {
                    sessionActive = false;
                    Log.w(TAG, "PebbleKit2 send failed: " + detail);
                }
                if (callback != null) {
                    callback.onResult(success);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "PebbleKit2 send threw", t);
            if (callback != null) {
                callback.onResult(false);
            }
        }
    }

    @Override
    public boolean isBusy() {
        return false;
    }

    @Override
    public void setIdleListener(Runnable listener) {
        this.idleListener = listener;
    }

    @Override
    public void clear() {
        // Individual sends cannot be cancelled; nothing queued locally.
    }

    @Override
    public boolean supportsPipelining() {
        return true;
    }

    @Override
    public void close() {
        closed = true;
        sessionActive = false;
        PebbleKit2Bridge.unregister(this);
    }
}
