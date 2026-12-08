package com.pebblemirror.companion.pebble;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import com.pebblemirror.companion.protocol.WatchValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.rebble.pebblekit2.common.SendDataCallback;
import io.rebble.pebblekit2.common.UniversalRequestResponse;

/**
 * Minimal Java implementation of the PebbleKit2 companion protocol.
 *
 * <p>PebbleKit2 is a Binder protocol between companion apps and the official
 * Pebble app. Unlike PebbleKit Classic, the official app handles every request
 * on its own coroutine, so several AppMessages may be in flight at once. The
 * wire format is a Bundle; the protocol is documented by the Apache-2.0
 * PebbleKitAndroid2 project (see THIRD_PARTY_NOTICES).</p>
 */
public final class PebbleKit2Client {
    private static final String TAG = "PebbleMirrorKit2Client";

    public static final String ACTION_SEND_DATA =
            "io.rebble.pebblekit2.SEND_DATA_TO_WATCH";
    public static final String ACTION_RECEIVE_DATA =
            "io.rebble.pebblekit2.RECEIVE_DATA_FROM_WATCH";
    public static final String OFFICIAL_APP_PACKAGE = "coredevices.coreapp";

    private static final String KEY_ACTION = "ACTION";
    private static final String KEY_WATCHAPP_UUID = "WATCHAPP_UUID";
    private static final String KEY_DATA_DICTIONARY = "DATA_DICTIONARY";
    private static final String KEY_WATCH_ID = "WATCH_ID";
    private static final String KEY_TRANSMISSION_RESULTS = "TRANSMISSION_RESULTS";
    private static final String KEY_TYPE = "TYPE";
    private static final String KEY_MESSAGE = "MESSAGE";

    private static final String ACTION_SEND_DATA_TO_WATCH = "SEND_DATA_TO_WATCH";
    private static final String ACTION_START_APP = "START_APP";
    private static final String ACTION_RECEIVE_DATA_FROM_WATCH = "ACTION_RECEIVE_DATA_FROM_WATCH";
    private static final String ACTION_APP_OPENED = "APP_OPENED";
    private static final String ACTION_APP_CLOSED = "APP_CLOSED";

    private static final long REQUEST_TIMEOUT_MS = 12000;

    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "pebblekit2");
        thread.setDaemon(true);
        return thread;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public interface ResultCallback {
        void onResult(boolean success, String detail);
    }

    public interface StartCallback {
        void onResult(boolean success);
    }

    private PebbleKit2Client() {
    }

    // ------------------------------------------------------------------
    // Binder connection to the official Pebble app
    // ------------------------------------------------------------------

    private interface BinderAction {
        void run(UniversalRequestResponse binder) throws RemoteException;
    }

    private static final Object LOCK = new Object();
    private static Context appContext;
    private static UniversalRequestResponse binder;
    private static boolean binding;
    private static String boundPackage;
    private static final List<BinderAction> pendingActions = new ArrayList<>();

    private static final ServiceConnection CONNECTION = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            List<BinderAction> actions;
            synchronized (LOCK) {
                binder = UniversalRequestResponse.Stub.asInterface(service);
                binding = false;
                actions = new ArrayList<>(pendingActions);
                pendingActions.clear();
                if (binder == null) {
                    actions.clear();
                }
                LOCK.notifyAll();
            }
            if (binder != null && binder.asBinder() != null) {
                try {
                    binder.asBinder().linkToDeath(() -> {
                        synchronized (LOCK) {
                            binder = null;
                        }
                    }, 0);
                } catch (RemoteException ignored) {
                }
            }
            for (BinderAction action : actions) {
                EXECUTOR.execute(() -> {
                    try {
                        action.run(binder);
                    } catch (Throwable t) {
                        Log.w(TAG, "PebbleKit2 action failed", t);
                    }
                });
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            synchronized (LOCK) {
                binder = null;
            }
        }

        @Override
        public void onBindingDied(ComponentName name) {
            synchronized (LOCK) {
                binder = null;
                binding = false;
                boundPackage = null;
            }
        }
    };

    /** @return package name of an installed official Pebble app, or null. */
    public static String findOfficialApp(Context context) {
        try {
            Intent intent = new Intent(ACTION_SEND_DATA);
            List<ResolveInfo> services = context.getPackageManager()
                    .queryIntentServices(intent, 0);
            for (ResolveInfo info : services) {
                if (info.serviceInfo != null && info.serviceInfo.packageName != null) {
                    return info.serviceInfo.packageName;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to query official Pebble app", t);
        }
        return null;
    }

    public static boolean isAvailable(Context context) {
        return findOfficialApp(context) != null;
    }

    private static void withBinder(Context context, BinderAction action) {
        String officialPackage = findOfficialApp(context);
        if (officialPackage == null) {
            throw new IllegalStateException("official Pebble app not installed");
        }
        synchronized (LOCK) {
            if (binder != null && binder.asBinder() != null && binder.asBinder().isBinderAlive()) {
                pendingActions.add(action);
            } else {
                pendingActions.add(action);
            }
            if (!binding) {
                if (appContext == null) {
                    appContext = context.getApplicationContext();
                }
                if (!officialPackage.equals(boundPackage) || binder == null) {
                    if (binding || binder != null) {
                        // Already connecting or briefly dead; reuse waiting list.
                        return;
                    }
                    boundPackage = officialPackage;
                    binding = true;
                    Intent intent = new Intent(ACTION_SEND_DATA).setPackage(officialPackage);
                    boolean started;
                    try {
                        started = appContext.bindService(intent, CONNECTION,
                                Context.BIND_AUTO_CREATE);
                    } catch (Throwable t) {
                        Log.w(TAG, "bindService failed", t);
                        started = false;
                    }
                    if (!started) {
                        binding = false;
                        pendingActions.clear();
                        throw new IllegalStateException("unable to bind official Pebble app");
                    }
                    return;
                }
            }
            List<BinderAction> actions = new ArrayList<>(pendingActions);
            pendingActions.clear();
            UniversalRequestResponse currentBinder = binder;
            for (BinderAction pending : actions) {
                EXECUTOR.execute(() -> {
                    try {
                        pending.run(currentBinder);
                    } catch (Throwable t) {
                        Log.w(TAG, "PebbleKit2 action failed", t);
                    }
                });
            }
        }
    }

    // ------------------------------------------------------------------
    // Public send API
    // ------------------------------------------------------------------

    public static void sendData(Context context, UUID watchappUuid,
                                Map<Integer, WatchValue> message,
                                ResultCallback callback) {
        Bundle request = new Bundle();
        request.putString(KEY_ACTION, ACTION_SEND_DATA_TO_WATCH);
        request.putString(KEY_WATCHAPP_UUID, watchappUuid.toString());
        request.putBundle(KEY_DATA_DICTIONARY, encodeDictionary(message));
        requestWithResult(context, request, callback);
    }

    public static void startApp(Context context, UUID watchappUuid,
                                StartCallback callback) {
        Bundle request = new Bundle();
        request.putString(KEY_ACTION, ACTION_START_APP);
        request.putString(KEY_WATCHAPP_UUID, watchappUuid.toString());
        try {
            requestBinder(context, request, bundle -> {
                if (callback != null) {
                    boolean ok = parseResults(bundle) != null;
                    MAIN.post(() -> callback.onResult(ok));
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "PebbleKit2 startApp failed", t);
            if (callback != null) {
                MAIN.post(() -> callback.onResult(false));
            }
        }
    }

    private static void requestWithResult(Context context, Bundle request,
                                          ResultCallback callback) {
        final ResultCallback resultCallback = callback != null ? callback
                : (success, detail) -> {
                };
        try {
            requestBinder(context, request, bundle -> {
                TransmissionSummary summary = parseResults(bundle);
                final boolean success = summary != null && summary.success;
                final String detail = summary == null ? "no response" : summary.detail;
                MAIN.post(() -> resultCallback.onResult(success, detail));
            });
        } catch (Throwable t) {
            Log.w(TAG, "PebbleKit2 request failed", t);
            final String message = String.valueOf(t.getMessage());
            MAIN.post(() -> resultCallback.onResult(false, message));
        }
    }

    private interface ResponseHandler {
        void onResponse(Bundle result);
    }

    private static void requestBinder(Context context, Bundle request,
                                      ResponseHandler handler) {
        withBinder(context, binder -> {
            final boolean[] done = {false};
            SendDataCallback callback = new SendDataCallback.Stub() {
                @Override
                public void onResult(Bundle result) {
                    synchronized (done) {
                        if (done[0]) {
                            return;
                        }
                        done[0] = true;
                    }
                    EXECUTOR.execute(() -> handler.onResponse(result));
                }
            };
            try {
                binder.request(request, callback);
            } catch (Throwable t) {
                throw new RemoteException("request failed: " + t.getMessage());
            }
            MAIN.postDelayed(() -> {
                synchronized (done) {
                    if (done[0]) {
                        return;
                    }
                    done[0] = true;
                }
                handler.onResponse(null);
            }, REQUEST_TIMEOUT_MS);
        });
    }

    private static final class TransmissionSummary {
        final boolean success;
        final String detail;

        TransmissionSummary(boolean success, String detail) {
            this.success = success;
            this.detail = detail;
        }
    }

    private static TransmissionSummary parseResults(Bundle response) {
        if (response == null) {
            return null;
        }
        Bundle results = response.getBundle(KEY_TRANSMISSION_RESULTS);
        if (results == null || results.isEmpty()) {
            return null;
        }
        boolean success = false;
        StringBuilder detail = new StringBuilder();
        for (String key : results.keySet()) {
            Bundle value = results.getBundle(key);
            String type = value == null ? null : value.getString(KEY_TYPE);
            if (detail.length() > 0) {
                detail.append(',');
            }
            detail.append(key).append('=').append(type == null ? "?" : type);
            if ("SUCCESS".equals(type)) {
                success = true;
            }
        }
        return new TransmissionSummary(success, detail.toString());
    }

    // ------------------------------------------------------------------
    // Listener service side (official app -> us)
    // ------------------------------------------------------------------

    /** Handles one request from the official Pebble app; returns the result Bundle. */
    public static Bundle handleListenerRequest(Bundle data, String callingPackage) {
        if (data == null) {
            return new Bundle();
        }
        String action = data.getString(KEY_ACTION);
        if (action == null) {
            return new Bundle();
        }
        UUID uuid = parseUuid(data.getString(KEY_WATCHAPP_UUID));
        String watchId = data.getString(KEY_WATCH_ID);
        switch (action) {
            case ACTION_RECEIVE_DATA_FROM_WATCH: {
                if (uuid == null) {
                    return new Bundle();
                }
                Map<Integer, WatchValue> message = decodeDictionary(
                        data.getBundle(KEY_DATA_DICTIONARY));
                PebbleKit2Bridge.dispatchMessage(uuid, message);
                return receiveResult(true);
            }
            case ACTION_APP_OPENED:
                if (uuid != null) {
                    PebbleKit2Bridge.dispatchAppOpened(uuid);
                }
                return new Bundle();
            case ACTION_APP_CLOSED:
                if (uuid != null) {
                    PebbleKit2Bridge.dispatchAppClosed(uuid);
                }
                return new Bundle();
            default:
                return new Bundle();
        }
    }

    private static Bundle receiveResult(boolean ack) {
        Bundle result = new Bundle();
        Bundle value = new Bundle();
        value.putString(KEY_TYPE, ack ? "ACK" : "NACK");
        result.putBundle(KEY_TRANSMISSION_RESULTS, value);
        return result;
    }

    private static UUID parseUuid(String text) {
        if (text == null) {
            return null;
        }
        try {
            return UUID.fromString(text);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Bundle dictionary encoding (matches PebbleKitAndroid2's Bundle format)
    // ------------------------------------------------------------------

    public static Bundle encodeDictionary(Map<Integer, WatchValue> message) {
        Bundle bundle = new Bundle();
        if (message == null) {
            return bundle;
        }
        for (Map.Entry<Integer, WatchValue> entry : message.entrySet()) {
            WatchValue value = entry.getValue();
            if (value == null) {
                continue;
            }
            String key = String.valueOf(entry.getKey());
            switch (value.type) {
                case WatchValue.TYPE_BYTES:
                    bundle.putString(key + "_TYPE", "ByteArray");
                    bundle.putByteArray(key + "_VALUE",
                            value.bytes == null ? new byte[0] : value.bytes);
                    break;
                case WatchValue.TYPE_STRING:
                    bundle.putString(key + "_TYPE", "String");
                    bundle.putString(key + "_VALUE",
                            value.text == null ? "" : value.text);
                    break;
                case WatchValue.TYPE_INT: {
                    int width = value.width <= 0 ? 4 : value.width;
                    bundle.putString(key + "_TYPE", width <= 1 ? "Int8"
                            : width <= 2 ? "Int16" : "Int32");
                    bundle.putLong(key + "_VALUE", value.number);
                    break;
                }
                case WatchValue.TYPE_UINT:
                default: {
                    int width = value.width <= 0 ? 4 : value.width;
                    bundle.putString(key + "_TYPE", width <= 1 ? "UInt8"
                            : width <= 2 ? "UInt16" : "UInt32");
                    bundle.putLong(key + "_VALUE", value.number);
                    break;
                }
            }
        }
        return bundle;
    }

    public static Map<Integer, WatchValue> decodeDictionary(Bundle bundle) {
        Map<Integer, WatchValue> out = new HashMap<>();
        if (bundle == null) {
            return out;
        }
        for (String typeKey : bundle.keySet()) {
            if (typeKey == null || !typeKey.endsWith("_TYPE")) {
                continue;
            }
            String keyPart = typeKey.substring(0, typeKey.length() - "_TYPE".length());
            int key;
            try {
                key = Integer.parseInt(keyPart);
            } catch (Throwable t) {
                continue;
            }
            String valueKey = keyPart + "_VALUE";
            String type = bundle.getString(typeKey);
            if (type == null) {
                continue;
            }
            switch (type) {
                case "ByteArray":
                    out.put(key, WatchValue.bytes(bundle.getByteArray(valueKey)));
                    break;
                case "String": {
                    String text = bundle.getString(valueKey);
                    out.put(key, WatchValue.text(text == null ? "" : text));
                    break;
                }
                case "Int8":
                    out.put(key, WatchValue.sint(1, bundle.getLong(valueKey)));
                    break;
                case "Int16":
                    out.put(key, WatchValue.sint(2, bundle.getLong(valueKey)));
                    break;
                case "Int32":
                    out.put(key, WatchValue.sint(4, bundle.getLong(valueKey)));
                    break;
                case "UInt8":
                    out.put(key, WatchValue.uint(1, bundle.getLong(valueKey)));
                    break;
                case "UInt16":
                    out.put(key, WatchValue.uint(2, bundle.getLong(valueKey)));
                    break;
                case "UInt32":
                    out.put(key, WatchValue.uint(4, bundle.getLong(valueKey)));
                    break;
                default:
                    break;
            }
        }
        return out;
    }
}
