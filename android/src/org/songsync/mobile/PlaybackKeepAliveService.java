package org.songsync.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Keeps background microphone sync and audio playback alive when leaving the app. */
public final class PlaybackKeepAliveService extends Service {
    private static final String CHANNEL_ID = "song_sync_playback";
    private static final int NOTIFICATION_ID = 1001;
    private static final String ACTION_START = "org.songsync.mobile.action.START_KEEP_ALIVE";
    private static final String ACTION_UPDATE = "org.songsync.mobile.action.UPDATE_KEEP_ALIVE";
    private static final String ACTION_STOP_PLAYBACK = "org.songsync.mobile.action.STOP_PLAYBACK";
    private static final String EXTRA_TITLE = "title";
    private static final String EXTRA_STATUS = "status";

    private static volatile Runnable stopCallback;
    private PowerManager.WakeLock wakeLock;

    static void setStopCallback(Runnable callback) {
        stopCallback = callback;
    }

    static void clearStopCallback(Runnable callback) {
        if (stopCallback == callback) stopCallback = null;
    }

    static void startOrUpdate(Context context, String title, String statusText) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, PlaybackKeepAliveService.class);
        intent.setAction(ACTION_START);
        intent.putExtra(EXTRA_TITLE, title == null ? "" : title);
        intent.putExtra(EXTRA_STATUS, statusText == null ? "" : statusText);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(intent);
            } else {
                app.startService(intent);
            }
        } catch (RuntimeException ignored) {
        }
    }

    static void updateNotification(Context context, String title, String statusText) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, PlaybackKeepAliveService.class);
        intent.setAction(ACTION_UPDATE);
        intent.putExtra(EXTRA_TITLE, title == null ? "" : title);
        intent.putExtra(EXTRA_STATUS, statusText == null ? "" : statusText);
        try {
            app.startService(intent);
        } catch (RuntimeException ignored) {
        }
    }

    static void stopService(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        try {
            app.stopService(new Intent(app, PlaybackKeepAliveService.class));
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP_PLAYBACK.equals(action)) {
            Runnable cb = stopCallback;
            if (cb != null) cb.run();
            stopSelfForeground();
            return START_NOT_STICKY;
        }
        acquireWakeLock();
        String title = intent != null ? intent.getStringExtra(EXTRA_TITLE) : "";
        String statusText = intent != null ? intent.getStringExtra(EXTRA_STATUS) : "";
        Notification notif = buildNotification(title, statusText);
        if (ACTION_UPDATE.equals(action)) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, notif);
                return START_NOT_STICKY;
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                int types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                    types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIFICATION_ID, notif, types);
            } else {
                startForeground(NOTIFICATION_ID, notif);
            }
        } catch (RuntimeException error) {
            try {
                startForeground(NOTIFICATION_ID, notif);
            } catch (RuntimeException ignored) {
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopSelfForeground();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void stopSelfForeground() {
        releaseWakeLock();
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (RuntimeException ignored) {
        }
        stopSelf();
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "songsync:playback");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(4 * 60 * 60 * 1000L);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Song Sync Playback", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Keeps synced playback active when you switch apps.");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String title, String statusText) {
        String safeTitle = (title == null || title.trim().isEmpty()) ? "Song Sync" : title.trim();
        String safeStatus = (statusText == null || statusText.trim().isEmpty())
            ? "Synced playback active" : statusText.trim();

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
            | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Intent stopIntent = new Intent(this, PlaybackKeepAliveService.class);
        stopIntent.setAction(ACTION_STOP_PLAYBACK);
        PendingIntent stopPending = PendingIntent.getService(this, 1, stopIntent, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);
        int iconRes = getResources().getIdentifier("ic_song_sync", "drawable", getPackageName());
        if (iconRes == 0) iconRes = android.R.drawable.ic_media_play;
        builder.setSmallIcon(iconRes)
            .setContentTitle(safeTitle)
            .setContentText(safeStatus)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .addAction(new Notification.Action.Builder(0, "Stop", stopPending).build());
        return builder.build();
    }
}
