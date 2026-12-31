package app.elevenreader.extension;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.app.PendingIntent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;

import androidx.work.Data;
import androidx.work.ForegroundInfo;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.io.File;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Durable foreground worker for the independent normal-playback M4B exporter. */
public final class PlaybackExportWorker extends Worker {
    public static final String KEY_REQUEST_PATH = "request_path";
    public static final String KEY_WORK_NAME = "work_name";
    private static final String CHANNEL_ID = "elevenreader_m4b_export";
    private static final int NOTIFICATION_ID = 0x0e11;
    private volatile AtomicBoolean cancelSignal;
    private long etaStartedAtMs;
    private int etaBaseCompleted;
    private long rangeStartedAtMs;
    private long rangeBaseCaptured;
    private long rangeTotal;
    private long lastRangeCaptured;

    public PlaybackExportWorker(Context context, WorkerParameters parameters) {
        super(context, parameters);
    }

    @Override
    public Result doWork() {
        String path = getInputData().getString(KEY_REQUEST_PATH);
        String workName = getInputData().getString(KEY_WORK_NAME);
        if (path == null || path.trim().isEmpty()) {
            return Result.failure(new Data.Builder().putString("error", "Missing export request path.").build());
        }
        AtomicBoolean cancelled = new AtomicBoolean(false);
        cancelSignal = cancelled;
        try {
            if (isStopped() || cancelled.get()) return Result.failure();
            if (!OfflineAudioExportBridge.ensurePlaybackServiceAvailable(getApplicationContext())) {
                return isStopped() || cancelled.get() ? Result.failure() : Result.retry();
            }
            try {
                setForegroundAsync(foregroundInfo("Starting playback capture", 0, 0)).get(20, TimeUnit.SECONDS);
                CrashLogProvider.recordEvent("export_foreground_service_started");
            } catch (Throwable notificationFailure) {
                Throwable cause = notificationFailure instanceof java.util.concurrent.ExecutionException
                        && notificationFailure.getCause() != null
                        ? notificationFailure.getCause() : notificationFailure;
                CrashLogProvider.recordEvent("export_foreground_service_start_failed="
                        + cause.getClass().getSimpleName());
                CrashLogProvider.recordException("Could not start foreground audiobook export", cause);
                throw new java.io.IOException(
                        "Could not start the required foreground export service: "
                                + (cause.getMessage() == null
                                ? cause.getClass().getSimpleName() : cause.getMessage()), cause);
            }
            Uri output = OfflineAudioExportBridge.runExportRequest(
                    getApplicationContext(), new File(path), new OfflineAudioExportBridge.ExportProgressListener() {
                        @Override public void onProgress(int completed, int total) {
                            updateChapterProgress(completed, total);
                        }
                        @Override public void onStage(String stage) {
                            updateForeground(stage, 0, 0);
                        }
                        @Override public void onRangeStarted(long total) {
                            rangeStartedAtMs = System.currentTimeMillis();
                            rangeBaseCaptured = 0L;
                            rangeTotal = total;
                            lastRangeCaptured = 0L;
                            updateForeground("Generating playback audio 0%", 0, 100);
                        }
                        @Override public void onRangeProgress(long captured, long total) {
                            updateRangeProgress(captured, total);
                        }
                        @Override public void onAssemblyProgress(int percent) {
                            updateForeground("Assembling M4B " + percent + "%", percent, 100);
                        }
                        @Override public void onCopyProgress(long copied, long total) {
                            if (total > 0) {
                                int percent = (int) Math.min(100L, copied * 100L / total);
                                updateForeground("Saving M4B " + percent + "%", percent, 100);
                            }
                        }
                    }, cancelled);
            postCompletionNotification(output);
            return Result.success(new Data.Builder().putString("output_uri", output == null ? "" : output.toString())
                    .putString(KEY_WORK_NAME, workName == null ? "" : workName).build());
        } catch (Throwable failure) {
            if (isStopped() || cancelled.get()) return Result.failure();
            String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            if (message.contains("not initialized") || message.contains("not available yet")) {
                return Result.retry();
            }
            if (failure instanceof java.io.IOException && !isPermanentFailure(message)) {
                return Result.retry();
            }
            OfflineAudioExportBridge.markExportPaused(getApplicationContext(), new File(path),
                    getInputData().getString("read_id"), getInputData().getString("voice_id"));
            return Result.failure(new Data.Builder().putString("error", message).build());
        } finally {
            cancelSignal = null;
        }
    }

    @Override
    public void onStopped() {
        AtomicBoolean current = cancelSignal;
        if (current != null) current.set(true);
        super.onStopped();
    }

    private static boolean isPermanentFailure(String message) {
        String value = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        return value.contains("drm") || value.contains("invalid") || value.contains("required")
                || value.contains("select at least") || value.contains("could not create")
                || value.contains("missing export request") || value.contains("not contiguous")
                || value.contains("could not save it to downloads") || value.contains("no space left")
                || value.contains("permission denied") || value.contains("ffmpeg") || value.contains("m4b assembly")
                || value.contains("overlap") || value.contains("request is missing")
                || value.contains("exceeds safety limit") || value.contains("not enough free storage");
    }

    private void postCompletionNotification(Uri output) {
        try {
        if (output == null) return;
        Context context = getApplicationContext();
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "Audiobook export", NotificationManager.IMPORTANCE_LOW));
        }
        Intent open = new Intent(Intent.ACTION_VIEW);
        open.setDataAndType(output, "audio/mp4");
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        PendingIntent pending = PendingIntent.getActivity(context, NOTIFICATION_ID + 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_ID) : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("M4B audiobook saved")
                .setContentText("Tap to open the audiobook from Downloads.")
                .setContentIntent(pending)
                .setAutoCancel(true);
        manager.notify(NOTIFICATION_ID + 1, builder.build());
        } catch (Throwable failure) {
            CrashLogProvider.recordEvent("export_completion_notification_failed="
                    + failure.getClass().getSimpleName());
            CrashLogProvider.recordException("Audiobook export completed but notification failed", failure);
        }
    }

    private void updateRangeProgress(long captured, long total) {
        long now = System.currentTimeMillis();
        if (rangeStartedAtMs == 0L || total != rangeTotal || captured < lastRangeCaptured) {
            rangeStartedAtMs = now;
            rangeBaseCaptured = captured;
            rangeTotal = total;
        }
        long newlyCaptured = Math.max(0L, captured - rangeBaseCaptured);
        String eta = "";
        if (newlyCaptured > 0L && captured < total) {
            long elapsed = Math.max(1L, now - rangeStartedAtMs);
            long remaining = (elapsed / newlyCaptured) * (total - captured);
            eta = " · ETA " + formatDuration(remaining);
        }
        int percent = total <= 0L ? 0 : (int) Math.min(100L, captured * 100L / total);
        updateForeground("Generating playback audio " + percent + "%" + eta, percent, 100);
        lastRangeCaptured = captured;
    }

    private void updateChapterProgress(int completed, int total) {
        long now = System.currentTimeMillis();
        if (etaStartedAtMs == 0L) { etaStartedAtMs = now; etaBaseCompleted = completed; }
        int newlyCompleted = completed - etaBaseCompleted;
        String eta = "";
        if (newlyCompleted > 0 && completed < total) {
            long elapsed = Math.max(1L, now - etaStartedAtMs);
            long remaining = (elapsed / newlyCompleted) * (long) (total - completed);
            eta = " · ETA " + formatDuration(remaining);
        }
        updateForeground("Capturing chapters " + completed + " / " + total + eta, completed, total);
    }

    private static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        long hours = seconds / 3600L;
        long minutes = (seconds % 3600L) / 60L;
        if (hours > 0) return hours + "h " + minutes + "m";
        if (minutes > 0) return minutes + "m " + (seconds % 60L) + "s";
        return seconds + "s";
    }

    private void updateForeground(String text, int progress, int total) {
        try {
            setProgressAsync(new Data.Builder().putString("stage", text)
                    .putInt("completed", progress).putInt("total", total).build());
            setForegroundAsync(foregroundInfo(text, progress, total));
        } catch (Throwable ignored) {
            // WorkManager still owns the durable job if notification updates are unavailable.
        }
    }

    private ForegroundInfo foregroundInfo(String text, int progress, int total) {
        Context context = getApplicationContext();
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && manager != null) {
            manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "Audiobook export", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(context, CHANNEL_ID) : new Notification.Builder(context);
        builder.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Creating M4B audiobook")
                .setContentText(text == null ? "Working…" : text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS);
        if (total > 0) builder.setProgress(total, Math.max(0, Math.min(progress, total)), false);
        else builder.setProgress(0, 0, true);
        if (Build.VERSION.SDK_INT >= 29) {
            return new ForegroundInfo(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        }
        return new ForegroundInfo(NOTIFICATION_ID, builder.build());
    }
}
