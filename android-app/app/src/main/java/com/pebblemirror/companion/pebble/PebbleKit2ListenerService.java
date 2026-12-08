package com.pebblemirror.companion.pebble;

import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.rebble.pebblekit2.common.SendDataCallback;
import io.rebble.pebblekit2.common.UniversalRequestResponse;

/**
 * Listener side of the PebbleKit2 protocol: the official Pebble app binds to
 * this service and delivers app open/close events plus AppMessages sent by the
 * watchapp.
 */
public class PebbleKit2ListenerService extends Service {
    private static final String TAG = "PebbleMirrorKit2Listener";

    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread thread = new Thread(r, "pebblekit2-listener");
        thread.setDaemon(true);
        return thread;
    });

    private final IBinder binder = new UniversalRequestResponse.Stub() {
        @Override
        public void request(Bundle data, SendDataCallback callback) {
            final String callingPackage = callingPackage();
            executor.execute(() -> {
                Bundle result = new Bundle();
                try {
                    result = PebbleKit2Client.handleListenerRequest(data, callingPackage);
                } catch (Throwable t) {
                    Log.w(TAG, "PebbleKit2 listener request failed", t);
                }
                if (callback != null) {
                    try {
                        callback.onResult(result);
                    } catch (RemoteException ignored) {
                    }
                }
            });
        }
    };

    private String callingPackage() {
        try {
            int uid = Binder.getCallingUid();
            PackageManager manager = getPackageManager();
            String[] packages = manager.getPackagesForUid(uid);
            if (packages != null) {
                String official = PebbleKit2Client.findOfficialApp(this);
                for (String name : packages) {
                    if (name != null && (official == null || name.equals(official))) {
                        return name;
                    }
                }
                if (packages.length > 0) {
                    return packages[0];
                }
            }
            return manager.getNameForUid(uid);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }
}
