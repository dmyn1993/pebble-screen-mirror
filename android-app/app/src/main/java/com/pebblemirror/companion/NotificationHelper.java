package com.pebblemirror.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import androidx.core.app.NotificationCompat;

import com.pebblemirror.companion.capture.CaptureSource;

/** Notification channel and the two notifications this app posts. */
public final class NotificationHelper {
    public static final String CHANNEL_ID = "mirror_status";
    public static final int SERVICE_NOTIFICATION_ID = 1001;
    public static final int WATCH_OPENED_NOTIFICATION_ID = 1002;

    private NotificationHelper() {
    }

    public static void ensureChannel(Context context) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(context.getString(R.string.notification_text));
        manager.createNotificationChannel(channel);
    }

    /**
     * @param captureKind one of the {@link CaptureSource#KIND_MEDIA_PROJECTION}
     *                    constants; the active source after a fallback is passed
     *                    as its own kind so the notification explains what is
     *                    running.
     */
    public static Notification buildServiceNotification(Context context, int captureKind) {
        int titleRes = R.string.notification_title;
        int textRes = R.string.notification_text;
        if (captureKind == CaptureSource.KIND_SHIZUKU_VIDEO) {
            titleRes = R.string.notification_title_shizuku_video;
        } else if (captureKind == CaptureSource.KIND_SHIZUKU) {
            titleRes = R.string.notification_title_shizuku;
        } else if (captureKind == CaptureSource.KIND_BLIND) {
            titleRes = R.string.notification_title_blind;
            textRes = R.string.notification_text_blind;
        }

        Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(
                context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(context, MirrorService.class)
                .setAction(MirrorService.ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(
                context, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle(context.getString(titleRes))
                .setContentText(context.getString(textRes))
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                        context.getString(R.string.notification_stop), stopIntent)
                .build();
    }

    /** Map a {@link CaptureSource} kind to the matching capture setting mode. */
    public static int kindToCaptureMode(int captureKind) {
        switch (captureKind) {
            case CaptureSource.KIND_SHIZUKU_VIDEO:
            case CaptureSource.KIND_SHIZUKU:
                return MirrorSettings.CAPTURE_SHIZUKU;
            case CaptureSource.KIND_BLIND:
                return MirrorSettings.CAPTURE_BLIND;
            case CaptureSource.KIND_MEDIA_PROJECTION:
                return MirrorSettings.CAPTURE_PROJECTION;
            default:
                return MirrorSettings.CAPTURE_AUTO;
        }
    }

    public static void showWatchOpened(Context context) {
        ensureChannel(context);
        Intent open = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openIntent = PendingIntent.getActivity(
                context, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle(context.getString(R.string.app_name))
                .setContentText(context.getString(R.string.status_hint))
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build();

        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.notify(WATCH_OPENED_NOTIFICATION_ID, notification);
    }

    public static void cancelWatchOpened(Context context) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        manager.cancel(WATCH_OPENED_NOTIFICATION_ID);
    }
}
