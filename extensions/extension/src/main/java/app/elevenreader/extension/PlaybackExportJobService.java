package app.elevenreader.extension;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Android 14+ user-initiated data-transfer execution path.
 *
 * The audio is obtained from ElevenReader's normal network playback stream. UIDT
 * jobs are started by the visible user action, require network connectivity, and
 * avoid the long-running WorkManager/job quotas that can interrupt huge books.
 */
public final class PlaybackExportJobService extends JobService {
    private static final String PREFS = "elevenreader_audiobook_export";
    private static final String PREF_JOB_ID = "uidt_job_id";
    private static final String PREF_STATE = "uidt_state";
    private static final String PREF_STAGE = "uidt_stage";
    private static final String PREF_ERROR = "uidt_error";
    private static final String PREF_RUNNING = "uidt_running";
    private static final String PREF_HEARTBEAT = "uidt_heartbeat";
    private static final String PREF_PROCESS_ID = "uidt_process_id";
    private static final String PREF_CANCEL_REQUESTED = "uidt_cancel_requested";
    private static final String KEY_REQUEST_PATH = "request_path";
    private static final int NOTIFICATION_ID = 0xE117;
    private static final int COMPLETION_NOTIFICATION_ID = 0xE118;
    private static final String CHANNEL_ID = "elevenreader_uidt_export";
    private static final ExecutorService EXECUTOR = Executors.newCachedThreadPool();
    private static final ScheduledExecutorService HEARTBEAT_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "ElevenReader-UIDT-Heartbeat");
                thread.setDaemon(true);
                return thread;
            });
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ConcurrentHashMap<Integer, ActiveJob> activeJobs = new ConcurrentHashMap<>();

    private static final class ActiveJob {
        final JobParameters parameters;
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final AtomicBoolean stopped = new AtomicBoolean(false);
        volatile ScheduledFuture<?> heartbeat;
        ActiveJob(JobParameters parameters) { this.parameters = parameters; }
    }

    @Override
    public boolean onStartJob(JobParameters parameters) {
        ExportLogStore.initialize(this);
        ExportLogStore.recordEvent("uidt_export_job_start id=" + parameters.getJobId());
        PersistableBundle extras = parameters.getExtras();
        String requestPath = extras == null ? null : extras.getString(KEY_REQUEST_PATH);
        SharedPreferences preferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int currentJobId = preferences.getInt(PREF_JOB_ID, -1);
        if (parameters.getJobId() != currentJobId) {
            ExportLogStore.recordEvent("uidt_export_job_rejected_stale_job_id");
            return false;
        }
        if (preferences.getBoolean(PREF_CANCEL_REQUESTED, false)) {
            preferences.edit().putBoolean(PREF_RUNNING, false)
                    .putLong(PREF_HEARTBEAT, 0L).putInt(PREF_PROCESS_ID, -1)
                    .putString(PREF_STATE, "PAUSED")
                    .putString(PREF_STAGE, "Export paused; verified chapters are kept.").commit();
            return false;
        }
        if (requestPath == null || requestPath.trim().isEmpty() || !new File(requestPath).isFile()) {
            preferences.edit().putBoolean(PREF_RUNNING, false)
                    .putLong(PREF_HEARTBEAT, 0L).putInt(PREF_PROCESS_ID, -1)
                    .putString(PREF_STATE, "FAILED")
                    .putString(PREF_ERROR, "The saved export request is missing.").commit();
            ExportLogStore.recordEvent("uidt_export_job_rejected_missing_request");
            return false;
        }
        int attempt = preferences.getInt("uidt_attempt", 0) + 1;
        if (attempt > 3) {
            OfflineAudioExportBridge.markExportFailed(this,
                    "Android interrupted this export too many times. Resume it manually.");
            ExportLogStore.recordEvent("uidt_export_retry_limit_reached");
            return false;
        }
        preferences.edit().putInt("uidt_attempt", attempt).commit();
        ActiveJob active = new ActiveJob(parameters);
        activeJobs.put(parameters.getJobId(), active);
        preferences.edit().putBoolean(PREF_RUNNING, true)
                .putLong(PREF_HEARTBEAT, System.currentTimeMillis())
                .putInt(PREF_PROCESS_ID, android.os.Process.myPid())
                .putString(PREF_STATE, "RUNNING")
                .putString(PREF_STAGE, "Starting playback capture")
                .remove(PREF_ERROR).commit();
        active.heartbeat = HEARTBEAT_EXECUTOR.scheduleAtFixedRate(() -> {
            if (!active.stopped.get()) {
                preferences.edit().putLong(PREF_HEARTBEAT, System.currentTimeMillis()).apply();
            }
        }, 15L, 15L, TimeUnit.SECONDS);
        try {
            ExportLogStore.recordEvent("uidt_export_worker_started request=" + requestPath
                    + " attempt=" + attempt);
            ensureChannel();
            setJobNotification(parameters, notification("Creating M4B audiobook",
                    "Starting playback capture", 0, 0), false);
        } catch (Throwable failure) {
            active.stopped.set(true);
            active.cancelled.set(true);
            stopHeartbeat(active);
            preferences.edit().putBoolean(PREF_RUNNING, false)
                    .putLong(PREF_HEARTBEAT, 0L).putInt(PREF_PROCESS_ID, -1)
                    .putString(PREF_STATE, "FAILED")
                    .putString(PREF_ERROR, failure.getMessage() == null
                            ? failure.getClass().getSimpleName() : failure.getMessage()).commit();
            activeJobs.remove(parameters.getJobId(), active);
            ExportLogStore.recordException("Could not start user-initiated audiobook job notification", failure);
            return false;
        }
        EXECUTOR.execute(() -> execute(active, requestPath));
        return true;
    }

    private void execute(ActiveJob active, String requestPath) {
        JobParameters parameters = active.parameters;
        int jobId = parameters.getJobId();
        SharedPreferences preferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String terminalState = "COMPLETED";
        String terminalStage = "M4B saved to Downloads";
        boolean retryScheduled = false;
        try {
            if (active.cancelled.get()) throw new IOException("Export cancelled.");
            if (!OfflineAudioExportBridge.ensurePlaybackServiceAvailable(getApplicationContext())) {
                throw new IOException("ElevenReader playback service is not available yet; retrying.");
            }
            JSONObject request = new JSONObject(readRequest(requestPath));
            final long[] lastProgressTenths = {-1L};
            Uri output = OfflineAudioExportBridge.runExportRequest(
                    getApplicationContext(), new File(requestPath), new OfflineAudioExportBridge.ExportProgressListener() {
                        @Override public void onProgress(int completed, int total) {
                            updateStage(active, "Capturing chapters " + completed + " / " + total, completed, total);
                        }
                        @Override public void onStage(String stage) {
                            updateStage(active, stage, 0, 0);
                        }
                        @Override public void onRangeStarted(long total) {
                            updateStage(active, "Generating playback audio", 0, 0);
                        }
                        @Override public void onRangeProgress(long captured, long total) {
                            // Keep sub-one-percent movement visible on very large books
                            // instead of rounding a real capture advance down to 0%.
                            long tenthsPercent = total <= 0 ? 0L
                                    : Math.min(1000L, captured * 1000L / total);
                            String percentage = (tenthsPercent / 10L) + "."
                                    + (tenthsPercent % 10L) + "%";
                            if (lastProgressTenths[0] != tenthsPercent) {
                                lastProgressTenths[0] = tenthsPercent;
                                ExportLogStore.recordEvent("playback_capture_progress captured="
                                        + captured + " total=" + total + " percent=" + percentage);
                            }
                            updateStage(active, "Generating playback audio " + percentage,
                                    (int) tenthsPercent, 1000);
                        }
                        @Override public void onAssemblyProgress(int percent) {
                            updateStage(active, "Assembling M4B " + percent + "%", percent, 100);
                        }
                        @Override public void onCopyProgress(long copied, long total) {
                            int percent = total <= 0 ? 0 : (int) Math.min(100L, copied * 100L / total);
                            updateStage(active, "Saving M4B " + percent + "%", percent, 100);
                        }
                    }, active.cancelled);
            if (output == null) throw new IOException("Export completed without a published Downloads file.");
            postCompletionNotification(output);
        } catch (Throwable failure) {
            String message = mostSpecificFailureMessage(failure);
            if (active.stopped.get()) {
                // onStopJob already recorded whether Android will reschedule this job.
                // Do not overwrite a system-retry state with a user-cancel state.
            } else if (active.cancelled.get() || "Export cancelled.".equals(message)) {
                terminalState = "PAUSED";
                terminalStage = "Export paused; verified chapters are kept.";
                preferences.edit().putBoolean(PREF_CANCEL_REQUESTED, true).commit();
                OfflineAudioExportBridge.markExportPaused(getApplicationContext(), null, null);
            } else {
                String failedAtStage = preferences.getString(PREF_STAGE, "Unknown export step");
                int attempt = preferences.getInt("uidt_attempt", 1);
                if (attempt < 3 && isRetryableExportFailure(failure)) {
                    retryScheduled = true;
                    terminalState = "RETRYING";
                    terminalStage = "Temporary failure during " + failedAtStage
                            + "; Android will retry (" + attempt + "/3). Verified chapters are kept.";
                    preferences.edit().putString(PREF_STATE, terminalState)
                            .putString(PREF_STAGE, terminalStage)
                            .putString(PREF_ERROR, message).commit();
                    ExportLogStore.recordEvent("export_auto_retry_scheduled attempt=" + attempt
                            + " maxAttempts=3 failedAtStage=" + failedAtStage
                            + " delay=JobScheduler-backoff verifiedCheckpointsPreserved=true");
                    ExportLogStore.recordException("Retryable audiobook export failure", failure);
                } else {
                    terminalState = "FAILED";
                    terminalStage = "Failed during " + failedAtStage
                            + "; automatic retries exhausted or failure is not transient. Verified checkpoints are kept.";
                    ExportLogStore.recordEvent("export_failed_at_stage " + failedAtStage
                            + " attempt=" + attempt + " retryable=" + isRetryableExportFailure(failure));
                    OfflineAudioExportBridge.markExportFailed(getApplicationContext(), message);
                    ExportLogStore.recordException("User-initiated audiobook export failed permanently", failure);
                }
            }
        } finally {
            activeJobs.remove(jobId, active);
            stopHeartbeat(active);
            if (!active.stopped.get()) {
                preferences.edit().putBoolean(PREF_RUNNING, false)
                        .putLong(PREF_HEARTBEAT, 0L).putInt(PREF_PROCESS_ID, -1)
                        .putString(PREF_STATE, terminalState)
                        .putString(PREF_STAGE, terminalStage).commit();
                jobFinished(parameters, retryScheduled);
            }
        }
    }

    @Override
    public boolean onStopJob(JobParameters parameters) {
        int jobId = parameters.getJobId();
        ActiveJob active = activeJobs.get(jobId);
        if (active != null) {
            active.stopped.set(true);
            active.cancelled.set(true);
        }
        if (active != null) stopHeartbeat(active);
        SharedPreferences preferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean replacedByNewRequest = preferences.getInt(PREF_JOB_ID, -1) != jobId;
        if (replacedByNewRequest) {
            ExportLogStore.recordEvent("uidt_export_job_stopped_replaced id=" + jobId
                    + " WARNING=request_identity_changed_while_worker_active");
            return false;
        }
        boolean appCancelled = preferences.getBoolean(PREF_CANCEL_REQUESTED, false);
        boolean userStopped = Build.VERSION.SDK_INT >= 31 && Api31.stopReasonIsUser(parameters);
        boolean reschedule = !appCancelled && !userStopped;
        SharedPreferences.Editor stoppedState = preferences.edit()
                .putBoolean(PREF_RUNNING, false)
                .putLong(PREF_HEARTBEAT, 0L).putInt(PREF_PROCESS_ID, -1)
                .putString(PREF_STATE, reschedule ? "RETRYING" : "PAUSED")
                .putString(PREF_STAGE, reschedule
                        ? "System interrupted export; resuming from verified chapters."
                        : "Export paused; verified chapters are kept.");
        if (reschedule) stoppedState.putBoolean(PREF_CANCEL_REQUESTED, false);
        else stoppedState.putBoolean(PREF_CANCEL_REQUESTED, true);
        stoppedState.commit();
        if (!reschedule) OfflineAudioExportBridge.markExportPaused(getApplicationContext(), null, null);
        ExportLogStore.recordEvent("uidt_export_job_stopped id=" + jobId
                + " reschedule=" + reschedule + " userStopped=" + userStopped);
        return reschedule;
    }

    private static boolean isRetryableExportFailure(Throwable failure) {
        // Walk the complete cause chain. ElevenReader wraps inactive-app hCaptcha
        // denials in IOException, so classify by exception type as well as message.
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String type = cause.getClass().getName().toLowerCase(java.util.Locale.ROOT);
            String message = cause.getMessage();
            String lower = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
            if (type.contains("inactiveappcaptchaexception")
                    || lower.contains("inactiveappcaptchaexception")
                    || lower.contains("hcaptcha token unavailable")
                    || lower.contains("unusual activity detected")
                    || lower.contains("free tier access has been disabled")
                    || lower.contains("not enough hours to play")
                    || lower.contains("export cancelled")
                    || lower.contains("not enough free storage")
                    || lower.contains("invalid export request")
                    || lower.contains("missing or invalid")
                    || lower.contains("unsupported audio")
                    || lower.contains("invalid character timing")
                    || lower.contains("does not have complete aligned audio")) {
                ExportLogStore.recordEvent("export_failure_classified_permanent type="
                        + cause.getClass().getName() + " reason="
                        + (message == null ? "no-message" : message.replace('\\n', ' ').replace('\\r', ' ')));
                return false;
            }
        }
        // Only transient transport/stream failures should consume retry attempts.
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketException
                    || cause instanceof java.net.SocketTimeoutException
                    || cause instanceof java.net.UnknownHostException
                    || cause instanceof java.io.EOFException
                    || cause instanceof java.io.InterruptedIOException) return true;
            String message = cause.getMessage();
            if (message == null) continue;
            String lower = message.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("playback stream")
                    || lower.contains("playback audio chunk could not be saved")
                    || lower.contains("playback generation timed out")
                    || lower.contains("playback generation was interrupted")
                    || lower.contains("stream ended before")
                    || lower.contains("could not persist normal playback")
                    || lower.contains("connection reset")
                    || lower.contains("connection refused")
                    || lower.contains("temporarily unavailable")) return true;
        }
        return false;
    }

    private static String mostSpecificFailureMessage(Throwable failure) {
        String message = null;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && !cause.getMessage().trim().isEmpty()) {
                message = cause.getMessage().trim();
            }
        }
        return message == null ? failure.getClass().getSimpleName() : message;
    }

    private void updateStage(ActiveJob active, String stage, int progress, int total) {
        if (active.cancelled.get() || active.stopped.get()) return;
        SharedPreferences preferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        preferences.edit().putString(PREF_STAGE, stage).putString(PREF_STATE, "RUNNING")
                .putLong(PREF_HEARTBEAT, System.currentTimeMillis()).apply();
        mainHandler.post(() -> {
            if (active.cancelled.get() || active.stopped.get()) return;
            try {
                setJobNotification(active.parameters, notification("Creating M4B audiobook",
                        stage, progress, total), false);
            } catch (Throwable failure) {
                ExportLogStore.recordEvent("uidt_export_notification_update_failed="
                        + failure.getClass().getSimpleName());
            }
        });
    }

    private static void stopHeartbeat(ActiveJob active) {
        if (active == null) return;
        ScheduledFuture<?> heartbeat = active.heartbeat;
        active.heartbeat = null;
        if (heartbeat != null) heartbeat.cancel(false);
    }

    private void ensureChannel() {
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        boolean notificationsEnabled = manager != null && manager.areNotificationsEnabled();
        int channelImportance = -1;
        if (manager != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel existing = manager.getNotificationChannel(CHANNEL_ID);
            if (existing != null) channelImportance = existing.getImportance();
            manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "Audiobook export", NotificationManager.IMPORTANCE_LOW));
            NotificationChannel current = manager.getNotificationChannel(CHANNEL_ID);
            if (current != null) channelImportance = current.getImportance();
        }
        boolean postPermissionGranted = Build.VERSION.SDK_INT < 33
                || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        == android.content.pm.PackageManager.PERMISSION_GRANTED;
        ExportLogStore.recordEvent("uidt_notification_environment api=" + Build.VERSION.SDK_INT
                + " managerAvailable=" + (manager != null)
                + " notificationsEnabled=" + notificationsEnabled
                + " postPermissionGranted=" + postPermissionGranted
                + " channelImportance=" + channelImportance);
    }

    private Notification notification(String title, String text, int progress, int total) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
        Intent cancelIntent = new Intent(this, PlaybackExportCancelReceiver.class);
        cancelIntent.setAction(PlaybackExportCancelReceiver.ACTION_CANCEL);
        PendingIntent cancelPending = PendingIntent.getBroadcast(this, NOTIFICATION_ID + 2,
                cancelIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        builder.setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title).setContentText(text)
                .setOngoing(true).setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel export", cancelPending);
        if (total > 0) builder.setProgress(total, Math.max(0, Math.min(progress, total)), false);
        else builder.setProgress(0, 0, true);
        return builder.build();
    }

    private void setJobNotification(JobParameters parameters, Notification notification, boolean detach) {
        if (Build.VERSION.SDK_INT >= 34) {
            Api34.setNotification(this, parameters, notification,
                    detach ? JobService.JOB_END_NOTIFICATION_POLICY_DETACH
                            : JobService.JOB_END_NOTIFICATION_POLICY_REMOVE);
        }
    }

    private void postCompletionNotification(Uri output) {
        try {
            ensureChannel();
            Intent open = new Intent(Intent.ACTION_VIEW);
            open.setDataAndType(output, "audio/mp4");
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            PendingIntent pending = PendingIntent.getActivity(this, COMPLETION_NOTIFICATION_ID, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);
            builder.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("M4B audiobook saved")
                    .setContentText("Tap to open the audiobook from Downloads.")
                    .setContentIntent(pending).setAutoCancel(true);
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.notify(COMPLETION_NOTIFICATION_ID, builder.build());
        } catch (Throwable failure) {
            ExportLogStore.recordEvent("uidt_export_completion_notification_failed="
                    + failure.getClass().getSimpleName());
        }
    }

    private static String readRequest(String path) throws IOException {
        File file = new File(path);
        if (!file.isFile() || file.length() <= 0 || file.length() > 16L * 1024L * 1024L) {
            throw new IOException("The saved export request is missing or invalid.");
        }
        byte[] bytes = new byte[(int) file.length()];
        try (java.io.FileInputStream input = new java.io.FileInputStream(file)) {
            int offset = 0;
            while (offset < bytes.length) {
                int read = input.read(bytes, offset, bytes.length - offset);
                if (read < 0) throw new IOException("The saved export request is truncated.");
                offset += read;
            }
        }
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public void onDestroy() {
        SharedPreferences preferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        for (java.util.Map.Entry<Integer, ActiveJob> entry : activeJobs.entrySet()) {
            ActiveJob active = entry.getValue();
            active.cancelled.set(true);
            active.stopped.set(true);
            stopHeartbeat(active);
            if (preferences.getInt(PREF_JOB_ID, -1) == entry.getKey()) {
                preferences.edit().putBoolean(PREF_RUNNING, false)
                        .putLong(PREF_HEARTBEAT, 0L).putInt(PREF_PROCESS_ID, -1).apply();
            }
        }
        activeJobs.clear();
        super.onDestroy();
    }

    @android.annotation.TargetApi(34)
    private static final class Api34 {
        static void setNotification(JobService service, JobParameters parameters,
                                    Notification notification, int endPolicy) {
            service.setNotification(parameters, NOTIFICATION_ID, notification, endPolicy);
        }
    }

    @android.annotation.TargetApi(31)
    private static final class Api31 {
        static boolean stopReasonIsUser(JobParameters parameters) {
            return parameters.getStopReason() == JobParameters.STOP_REASON_USER;
        }
    }
}
