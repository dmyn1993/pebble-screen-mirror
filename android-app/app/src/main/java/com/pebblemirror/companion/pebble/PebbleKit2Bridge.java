package com.pebblemirror.companion.pebble;

import java.util.Map;
import java.util.UUID;

import com.pebblemirror.companion.protocol.WatchValue;

/**
 * Small static bridge between the PebbleKit2 listener service (started by the
 * official Pebble app) and the active {@link PebbleKit2Link}. The listener
 * service runs in our process, so a static reference is enough.
 */
public final class PebbleKit2Bridge {
    private static volatile PebbleKit2Link link;

    private PebbleKit2Bridge() {
    }

    public static void register(PebbleKit2Link newLink) {
        link = newLink;
    }

    public static void unregister(PebbleKit2Link oldLink) {
        if (link == oldLink) {
            link = null;
        }
    }

    static void dispatchAppOpened(UUID watchappUuid) {
        PebbleKit2Link current = link;
        if (current != null) {
            current.onSessionOpened(watchappUuid);
        }
    }

    static void dispatchAppClosed(UUID watchappUuid) {
        PebbleKit2Link current = link;
        if (current != null) {
            current.onSessionClosed(watchappUuid);
        }
    }

    static void dispatchMessage(UUID watchappUuid, Map<Integer, WatchValue> message) {
        PebbleKit2Link current = link;
        if (current != null) {
            current.onSessionMessage(watchappUuid, message);
        }
    }
}
