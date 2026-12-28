package com.henry.dalapp.mobile;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Only a wake hint. No schedule state, assistant selection or run cursor lives in WorkManager. */
public final class MobileWakeJob extends Worker {
    private static final String WORK = "dalapp.mobile.wake";
    private static final String CHANNEL = "dalapp.mobile.updates";
    private static final int NOTICE = 1;

    public MobileWakeJob(Context app, WorkerParameters parameters) { super(app, parameters); }

    static void enable(Context context) throws Exception {
        PeriodicWorkRequest work = new PeriodicWorkRequest.Builder(MobileWakeJob.class,
                PeriodicWorkRequest.MIN_PERIODIC_INTERVAL_MILLIS, TimeUnit.MILLISECONDS).build();
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, work)
                .getResult().get(5, TimeUnit.SECONDS);
    }

    static void disable(Context context) throws Exception {
        WorkManager.getInstance(context).cancelUniqueWork(WORK).getResult().get(5, TimeUnit.SECONDS);
    }

    static boolean registered(Context context, UUID expected) throws Exception {
        for (WorkInfo info : WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK).get(3, TimeUnit.SECONDS)) {
            if (!info.getState().isFinished() && (expected == null || expected.equals(info.getId()))) return true;
        }
        return false;
    }

    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();
    boolean live() { return running.get() && !isStopped(); }

    @Override public Result doWork() {
        running.set(true);
        MobileApplication app = (MobileApplication) getApplicationContext();
        try {
            app.systemWake(getId(), this::live).get(20, TimeUnit.SECONDS);
            return Result.success();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.failure();
        } catch (Exception e) {
            Log.w("DalappMobile", "wake_failed:" + e.getClass().getSimpleName());
            return Result.failure(); // No immediate retry or implicit resubmission.
        } finally {
            running.set(false);
        }
    }

    static boolean canNotify(Context context) {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return false;
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return false;
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                context.getText(R.string.mobile_notice_channel), NotificationManager.IMPORTANCE_DEFAULT));
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return channel != null && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    static Notification.Builder notification(Context context) {
        android.app.PendingIntent open = android.app.PendingIntent.getActivity(context, 0,
                new android.content.Intent(context, PanelActivity.class).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context, CHANNEL).setContentIntent(open)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(context.getText(R.string.mobile_notice_title))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true);
    }

    static void post(Context context, Notification.Builder builder) {
        context.getSystemService(NotificationManager.class).notify(NOTICE, builder.build());
    }

    static boolean active(Context context, String key, String token) {
        for (android.service.notification.StatusBarNotification entry :
                context.getSystemService(NotificationManager.class).getActiveNotifications()) {
            if (entry.getId() == NOTICE && entry.getTag() == null
                    && token.equals(entry.getNotification().extras.getString(key))) return true;
        }
        return false;
    }

    static void clearNotification(Context context) {
        context.getSystemService(NotificationManager.class).cancel(NOTICE);
    }
}
