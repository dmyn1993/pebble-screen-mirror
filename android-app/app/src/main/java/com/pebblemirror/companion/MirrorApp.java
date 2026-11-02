package com.pebblemirror.companion;

import android.app.Application;

public final class MirrorApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        ScreenTimeoutManager.restoreIfStale(this);
        NotificationHelper.ensureChannel(this);
    }
}
