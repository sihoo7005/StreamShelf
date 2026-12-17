package com.example.cafepocket;

import dev.streamshelf.app.R;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

public final class SaveKeepAliveService extends Service {
    private static final String CHANNEL = "article_save_progress";
    private static final int NOTIFICATION_ID = 42;
    static final String ACTION_PROGRESS = "com.example.cafepocket.SAVE_PROGRESS";

    @Override public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, "저장 진행률", NotificationManager.IMPORTANCE_DEFAULT);
            getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
        Notification notification = createNotification(this, "글 저장을 준비하는 중입니다.", 0, 0);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_PROGRESS.equals(intent.getAction())) {
            int done = intent.getIntExtra("done", 0);
            int total = intent.getIntExtra("total", 0);
            updateNotification(this, done, total);
        }
        return START_NOT_STICKY;
    }

    @Override public void onTimeout(int startId, int fgsType) {
        stopSelf();
    }

    static void updateNotification(android.content.Context context, int done, int total) {
        String detail = total > 0 ? "사진 " + done + "/" + total + "개 저장 중" : "글을 저장하는 중입니다.";
        updateStatus(context, detail, done, total);
    }

    static void updateStatus(android.content.Context context, String detail, int done, int total) {
        context.getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, createNotification(context, detail, done, total));
    }

    private static Notification createNotification(android.content.Context context, String detail, int done, int total) {
        return new Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("카페 글 저장 중")
                .setContentText(detail)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOnlyAlertOnce(true)
                .setProgress(total, done, total == 0)
                .setOngoing(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
