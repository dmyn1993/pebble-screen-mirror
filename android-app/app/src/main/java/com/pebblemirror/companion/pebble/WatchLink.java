package com.pebblemirror.companion.pebble;

import com.pebblemirror.companion.capture.FrameEncoder;
import com.pebblemirror.companion.protocol.WatchValue;

import java.util.Map;

/**
 * Transport used to push AppMessages to the watch. Implemented by the legacy
 * PebbleKit Classic broadcast transport and by the PebbleKit2 client.
 */
public interface WatchLink extends AutoCloseable {
    interface FrameCallback {
        void onResult(boolean success);
    }

    void send(Map<Integer, WatchValue> message);

    void sendFrame(FrameEncoder.TileFrame frame, int maxInboxBytes, FrameCallback callback);

    /** True when the transport is still delivering a queued message. */
    boolean isBusy();

    void setIdleListener(Runnable listener);

    void clear();

    /**
     * True when several frames/messages may be in flight at the same time.
     * PebbleKit2 handles concurrent requests; the legacy broadcast transport
     * serializes them in the Pebble mobile app.
     */
    default boolean supportsPipelining() {
        return false;
    }

    @Override
    void close();
}
