package app.elevenreader.extension;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.content.Context;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.lang.reflect.Method;
import java.lang.ref.WeakReference;

/**
 * Runtime-side exporter for audio already saved by ElevenReader's own offline
 * download worker. It only makes an optional, size-limited HTTPS request for
 * cover art from trusted ElevenLabs/Google Storage hosts; it never changes offline eligibility,
 * quotas, DRM state, or download status.
 */
public final class OfflineAudioExportBridge {
    public interface ExportProgressListener {
        void onProgress(int completed, int total);
    }

    private static final int MAX_CHAPTERS = 100000;
    private static final int COPY_BUFFER = 1024 * 1024;
    private static volatile Object currentReadMeta;
    private static volatile WeakReference<Activity> activityReference = new WeakReference<>(null);
    private static volatile boolean lifecycleCallbacksRegistered;
    private static volatile boolean autoExportPending;
    private static volatile boolean autoExportRunning;
    private static volatile String autoExportReadId;
    private static volatile String autoExportVoiceId;
    private static final String PREFS_NAME = "elevenreader_audiobook_export";
    private static final String PREF_PENDING = "pending";
    private static final String PREF_READ_ID = "read_id";
    private static final String PREF_VOICE_ID = "voice_id";
    private static final String PREF_PAUSED = "paused";
    private static final String PREF_PAUSED_READ_ID = "paused_read_id";
    private static final String PREF_PAUSED_VOICE_ID = "paused_voice_id";
    private static final String PREF_AUTO_EXPORT = "auto_export_enabled";

    private OfflineAudioExportBridge() {}

    /** Receives the real Activity from the target app's MainActivity lifecycle. */
    public static void setActivity(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        // onCreate entry can run before Activity.super.onCreate(). Only capture
        // the instance here; setCurrentReadMeta() triggers deferred work once the
        // Compose player content is available and the Activity is initialized.
        activityReference = new WeakReference<>(activity);
    }

    private static Activity getCurrentActivity() {
        Activity activity = activityReference.get();
        return activity == null || activity.isFinishing() ? null : activity;
    }

    public static void setCurrentReadMeta(Object readMeta) {
        if (readMeta == null || !hasReadMetaShape(readMeta)) return;
        currentReadMeta = readMeta;
        Activity activity = getCurrentActivity();
        registerLifecycleCallbacks(activity);
        tryAutoExport(activity);
    }

    /**
     * Register against the actual Application lifecycle instead of fingerprinting
     * androidx.activity.ComponentActivity.onResume, which is inherited and may
     * not exist as a concrete method in the target APK's DEX.
     */
    private static void registerLifecycleCallbacks(Activity activity) {
        if (activity == null || lifecycleCallbacksRegistered) return;
        synchronized (OfflineAudioExportBridge.class) {
            if (lifecycleCallbacksRegistered) return;
            Application application = activity.getApplication();
            if (application == null) return;
            application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(Activity a, Bundle state) {}
                @Override public void onActivityStarted(Activity a) {}
                @Override public void onActivityResumed(Activity a) {
                    if (a.getApplication() == application) tryAutoExport(a);
                }
                @Override public void onActivityPaused(Activity a) {}
                @Override public void onActivityStopped(Activity a) {}
                @Override public void onActivitySaveInstanceState(Activity a, Bundle state) {}
                @Override public void onActivityDestroyed(Activity a) {}
            });
            lifecycleCallbacksRegistered = true;
        }
    }

    public static void onActivityResumed() {
        tryAutoExport(getCurrentActivity());
    }

    private static void tryAutoExport(Activity activity) {
        if (activity == null || activity.isFinishing() || autoExportRunning) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!autoExportPending) {
            autoExportPending = preferences.getBoolean(PREF_PENDING, false);
            autoExportReadId = preferences.getString(PREF_READ_ID, null);
            autoExportVoiceId = preferences.getString(PREF_VOICE_ID, null);
        }
        if (preferences.getBoolean(PREF_AUTO_EXPORT, true)
                && autoExportPending && !isPausedFor(preferences, autoExportReadId, autoExportVoiceId)
                && currentReadMeta != null
                && sameRead(autoExportReadId, currentReadMeta) && isOfflineReady(currentReadMeta)) {
            String actualVoiceId = voiceIdOf(currentReadMeta);
            if (autoExportVoiceId != null && !autoExportVoiceId.equals(actualVoiceId)) {
                clearPendingExport(activity);
                new AlertDialog.Builder(activity).setTitle("Voice changed")
                        .setMessage("The offline download voice no longer matches the voice selected when export was requested. Nothing was exported.")
                        .setPositiveButton("OK", null).show();
                return;
            }
            beginExport(activity);
        }
    }

    private static void persistPendingExport(Context context, String readId, String voiceId) {
        autoExportReadId = readId;
        autoExportVoiceId = voiceId;
        autoExportPending = readId != null;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_PENDING, autoExportPending)
                .putString(PREF_READ_ID, readId)
                .putString(PREF_VOICE_ID, voiceId)
                .putBoolean(PREF_PAUSED, false)
                .remove(PREF_PAUSED_READ_ID)
                .remove(PREF_PAUSED_VOICE_ID)
                .apply();
    }

    /**
     * A failed export must pause only the exact book/voice pair that failed.
     * Older builds stored one global boolean; bind that legacy state to the
     * currently persisted request so it cannot block unrelated books.
     */
    private static boolean isPausedFor(SharedPreferences preferences, String readId, String voiceId) {
        if (!preferences.getBoolean(PREF_PAUSED, false)) return false;
        String pausedReadId = preferences.getString(PREF_PAUSED_READ_ID, null);
        String pausedVoiceId = preferences.getString(PREF_PAUSED_VOICE_ID, null);
        if (pausedReadId == null || pausedVoiceId == null) {
            pausedReadId = preferences.getString(PREF_READ_ID, null);
            pausedVoiceId = preferences.getString(PREF_VOICE_ID, null);
        }
        return readId != null && voiceId != null
                && readId.equals(pausedReadId) && voiceId.equals(pausedVoiceId);
    }

    private static void clearPendingExport(Context context) {
        autoExportPending = false;
        autoExportReadId = null;
        autoExportVoiceId = null;
        if (context != null) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .remove(PREF_PENDING).remove(PREF_READ_ID).remove(PREF_VOICE_ID).remove(PREF_PAUSED)
                    .remove(PREF_PAUSED_READ_ID).remove(PREF_PAUSED_VOICE_ID).apply();
        }
    }

    /** Forwards normal actions, offers one-tap download-and-export, and intercepts removal. */
    public static Object dispatchDownloadAction(Object callback, Object action) {
        String actionName = action == null ? "" : action.toString();
        CrashLogProvider.recordEvent("download_action_received=" + actionName);
        Activity activity = getCurrentActivity();
        Object unit = unitValue();

        if ("DOWNLOAD".equals(actionName) && currentReadMeta != null
                && activity != null && !activity.isFinishing() && unit != null) {
            // Do not insert an extra patch-owned download screen. Let ElevenReader
            // handle its normal offline eligibility, quota response, and download UI.
            Object meta = currentReadMeta;
            String readId = readIdOf(meta);
            String voiceId = voiceIdOf(meta);
            if (readId != null && voiceId != null) {
                persistPendingExport(activity, readId, voiceId);
                CrashLogProvider.recordEvent("native_download_requested readId=" + safeLogValue(readId));
            } else {
                clearPendingExport(activity);
                CrashLogProvider.recordEvent("native_download_requested_without_book_voice_identity");
            }
            return invokeOriginalCallback(callback, action);
        }

        if ("REMOVE_DOWNLOAD".equals(actionName) && currentReadMeta != null
                && activity != null && !activity.isFinishing() && unit != null) {
            activity.runOnUiThread(() -> showExportChoices(activity, callback, action));
            return unit;
        }

        if ("CANCEL_DOWNLOAD".equals(actionName)) clearPendingExport(activity);
        return invokeOriginalCallback(callback, action);
    }

    private static void showExportChoices(Activity activity, Object callback, Object removeAction) {
        if (activity.isFinishing()) return;
        new AlertDialog.Builder(activity)
                .setTitle("Offline audio export")
                .setItems(new String[] {
                        "Create / resume M4B audiobook",
                        "View export progress",
                        "Remove offline download",
                        "Debug / crash log",
                        "Cancel"
                }, (dialog, which) -> {
                    if (which == 0) {
                        beginExport(activity);
                    } else if (which == 1) {
                        showExportStatus(activity);
                    } else if (which == 2) {
                        new AlertDialog.Builder(activity)
                                .setTitle("Remove offline download?")
                                .setMessage("This removes ElevenReader's offline copy. Any completed export checkpoints are kept.")
                                .setPositiveButton("Remove", (confirm, selected) -> {
                                    clearPendingExport(activity);
                                    invokeOriginalCallback(callback, removeAction);
                                })
                                .setNegativeButton("Cancel", null)
                                .show();
                    } else if (which == 3) {
                        CrashLogProvider.showLogDialog(activity);
                    }
                }).show();
    }

    /** Hash verification is performed off the UI thread; large books may contain many gigabytes. */
    private static void showExportStatus(Activity activity) {
        Object readMeta = currentReadMeta;
        if (readMeta == null || activity.isFinishing()) return;
        String readId = readIdOf(readMeta);
        String voiceId = voiceIdOf(readMeta);
        if (readId == null || voiceId == null) {
            new AlertDialog.Builder(activity).setTitle("Export progress")
                    .setMessage("Book or voice identity is not available yet.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        ProgressDialog checking = new ProgressDialog(activity);
        checking.setTitle("Checking export progress");
        checking.setMessage("Verifying saved chapter files…");
        checking.setIndeterminate(true);
        checking.setCancelable(false);
        checking.show();
        Thread verifier = new Thread(() -> {
            int completed = 0;
            int total = 0;
            int damaged = 0;
            long verifiedBytes = 0L;
            String warning = "";
            try {
                File outputRoot = new File(activity.getFilesDir(), "elevenreader-exports");
                File bookDirectory = new File(outputRoot, safeBookName(readId) + "-" + safeBookName(voiceId));
                File manifestFile = new File(bookDirectory, "export-manifest.properties");
                if (manifestFile.isFile()) {
                    Properties manifest = new Properties();
                    try (FileInputStream input = new FileInputStream(manifestFile)) {
                        manifest.load(input);
                    }
                    if (!readId.equals(manifest.getProperty("readId", ""))
                            || !voiceId.equals(manifest.getProperty("voiceId", ""))) {
                        throw new IOException("Checkpoint identity does not match this book and voice.");
                    }
                    int declaredCompleted = Integer.parseInt(manifest.getProperty("completedCount", "0"));
                    total = Integer.parseInt(manifest.getProperty("totalChapters", "0"));
                    if (total < 0 || total > MAX_CHAPTERS || declaredCompleted < 0 || declaredCompleted > total) {
                        throw new IOException("Checkpoint chapter counts are invalid.");
                    }
                    File canonicalDirectory = bookDirectory.getCanonicalFile();
                    for (int i = 0; i < total; i++) {
                        String entry = manifest.getProperty("completed." + i);
                        if (entry == null) continue;
                        String[] fields = entry.split("\\|", 6);
                        if (fields.length != 6) { damaged++; continue; }
                        try {
                            int chapterIndex = Integer.parseInt(fields[0]);
                            long expectedBytes = Long.parseLong(fields[2]);
                            String expectedHash = fields[4].toLowerCase(Locale.ROOT);
                            if (chapterIndex != i || expectedBytes <= 0
                                    || !expectedHash.matches("[0-9a-f]{64}")) { damaged++; continue; }
                            File chapterFile = new File(bookDirectory, fields[1]);
                            if (!chapterFile.getName().equals(fields[1])
                                    || !chapterFile.getCanonicalFile().toPath().startsWith(canonicalDirectory.toPath())
                                    || !chapterFile.isFile() || chapterFile.length() != expectedBytes
                                    || !expectedHash.equals(sha256(chapterFile))) { damaged++; continue; }
                            completed++;
                            verifiedBytes += expectedBytes;
                        } catch (Exception ignored) {
                            damaged++;
                        }
                    }
                    damaged = total - completed;
                }
            } catch (Throwable failure) {
                warning = "The saved checkpoint could not be fully checked: "
                        + (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
                completed = 0;
                total = 0;
                verifiedBytes = 0L;
            }
            final int verified = completed;
            final int chapters = total;
            final int invalid = damaged;
            final long bytes = verifiedBytes;
            final String issue = warning;
            activity.runOnUiThread(() -> {
                if (checking.isShowing()) checking.dismiss();
                if (activity.isFinishing()) return;
                SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                boolean paused = isPausedFor(preferences, readId, voiceId);
                boolean pending = preferences.getBoolean(PREF_PENDING, false)
                        && readId.equals(preferences.getString(PREF_READ_ID, ""));
                StringBuilder message = new StringBuilder();
                if (!issue.isEmpty()) message.append(issue).append("\n\n");
                if (chapters > 0) {
                    message.append("Verified chapters: ").append(verified).append(" / ").append(chapters)
                            .append("\nCheckpoint audio: ").append(android.text.format.Formatter.formatFileSize(activity, bytes))
                            .append("\nDamaged or missing checkpoints: ").append(Math.max(invalid, chapters - verified));
                } else {
                    message.append("No verified chapter checkpoints have been saved for this book and voice yet.");
                }
                message.append("\n\nOffline download: ").append(isOfflineReady(readMeta) ? "Ready" : "Not ready");
                message.append("\nExport request: ").append(paused ? "Paused — waiting for your retry"
                        : pending ? "Pending" : "None");
                message.append("\n\nCompleted chapter files are rechecked with SHA-256 before they are reused.");
                new AlertDialog.Builder(activity).setTitle("Export progress")
                        .setMessage(message.toString())
                        .setPositiveButton("Export / resume", (dialog, which) -> beginExport(activity))
                        .setNegativeButton("Close", null).show();
            });
        }, "ElevenReader-Export-Status");
        verifier.setDaemon(true);
        verifier.start();
    }

    private static String safeLogValue(String value) {
        if (value == null) return "null";
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** Adds a diagnostics entry while the account/settings screen is composed. */
    public static void showSettingsDiagnosticsEntry() {
        Activity activity = getCurrentActivity();
        if (activity == null || activity.isFinishing()) return;
        activity.runOnUiThread(() -> {
            try {
                android.view.View content = activity.findViewById(android.R.id.content);
                if (!(content instanceof android.view.ViewGroup)) return;
                android.view.ViewGroup root = (android.view.ViewGroup) content;
                final int entryId = 0x0e11d1a6;
                if (root.findViewById(entryId) != null) return;
                android.widget.TextView entry = new android.widget.TextView(activity);
                entry.setId(entryId);
                entry.setText("Patch settings  ·  M4B export & diagnostics");
                entry.setTextColor(android.graphics.Color.WHITE);
                entry.setTextSize(14f);
                entry.setTypeface(null, android.graphics.Typeface.BOLD);
                entry.setGravity(android.view.Gravity.CENTER);
                entry.setPadding(20, 14, 20, 14);
                entry.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                        android.graphics.Color.rgb(48, 55, 68)));
                entry.setBackground(new android.graphics.drawable.GradientDrawable() {{
                    setColor(android.graphics.Color.rgb(48, 55, 68));
                    setCornerRadius(24f);
                }});
                entry.setElevation(12f);
                entry.setOnClickListener(v -> showPatchSettings(activity));
                android.widget.FrameLayout.LayoutParams params =
                        new android.widget.FrameLayout.LayoutParams(
                                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                                android.view.Gravity.BOTTOM | android.view.Gravity.END);
                params.setMargins(16, 16, 16, 24);
                root.addView(entry, params);
                CrashLogProvider.recordEvent("settings_diagnostics_entry_attached");
            } catch (Throwable failure) {
                CrashLogProvider.recordEvent("settings_diagnostics_entry_failed=" + failure.getClass().getSimpleName());
            }
        });
    }

    private static void showPatchSettings(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        new AlertDialog.Builder(activity)
                .setTitle("ElevenReader patch settings")
                .setItems(new String[]{"M4B export mode", "View / copy / save debug log"}, (dialog, which) -> {
                    dialog.dismiss();
                    if (which == 0) {
                        activity.getWindow().getDecorView().post(() -> showExportModeDialog(activity));
                    } else if (which == 1) {
                        activity.getWindow().getDecorView().post(() -> CrashLogProvider.showLogDialog(activity));
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static void showExportModeDialog(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean automatic = preferences.getBoolean(PREF_AUTO_EXPORT, true);
        String[] modes = {
                "Automatic — export when the native offline download is ready",
                "Manual — export when I choose Create / resume M4B"
        };
        new AlertDialog.Builder(activity)
                .setTitle("M4B export mode")
                .setMessage("Both modes use ElevenReader's normal server-backed TTS download and respect its account and quota restrictions. Manual mode only controls when local M4B assembly starts; it does not generate audio or bypass quotas.")
                .setSingleChoiceItems(modes, automatic ? 0 : 1, (dialog, which) -> {
                    boolean enabled = which == 0;
                    preferences.edit().putBoolean(PREF_AUTO_EXPORT, enabled).apply();
                    dialog.dismiss();
                    android.widget.Toast.makeText(activity,
                            enabled ? "Automatic M4B export enabled" : "Manual M4B export enabled",
                            android.widget.Toast.LENGTH_SHORT).show();
                    if (enabled) tryAutoExport(activity);
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static void beginExport(Activity activity) {
        if (autoExportRunning || activity.isFinishing()) return;
        final Object readMetaForExport = currentReadMeta;
        if (readMetaForExport == null || !hasReadMetaShape(readMetaForExport)) {
            new AlertDialog.Builder(activity).setTitle("Export unavailable")
                    .setMessage("Book information is not ready yet. Reopen the player and try again.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        // Persist manual as well as automatic export requests before starting work.
        // If the process is killed or extraction fails, the request remains resumable.
        persistPendingExport(activity, readIdOf(readMetaForExport), voiceIdOf(readMetaForExport));
        autoExportRunning = true;
        ProgressDialog progress = new ProgressDialog(activity);
        progress.setTitle("Creating M4B audiobook");
        progress.setMessage("Preparing chapter export…");
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setMax(1);
        progress.setProgress(0);
        progress.setIndeterminate(false);
        progress.setCancelable(false);
        AtomicBoolean cancelRequested = new AtomicBoolean(false);
        progress.setButton(DialogInterface.BUTTON_NEGATIVE, "Cancel",
                (dialog, which) -> cancelRequested.set(true));
        progress.show();
        Thread worker = new Thread(() -> {
            try {
                File directory = new File(activity.getFilesDir(), "elevenreader-exports");
                File chapterDirectory = exportReadMeta(activity.getApplicationContext(), readMetaForExport, directory,
                        (completed, total) -> activity.runOnUiThread(() -> {
                            if (progress.isShowing()) {
                                progress.setMax(Math.max(1, total));
                                progress.setProgress(completed);
                                progress.setMessage(completed >= total
                                        ? "Preparing on-device M4B assembly…"
                                        : "Collecting chapters: " + completed + " / " + total);
                            }
                        }), cancelRequested);
                String bookTitle = (String) readMetaForExport.getClass().getMethod("getTitle").invoke(readMetaForExport);
                String readId = readIdOf(readMetaForExport);
                String outputBase = safeBookName(bookTitle);
                if (readId != null && !readId.trim().isEmpty()) outputBase += "-" + safeBookName(readId);
                File m4b = new File(directory, outputBase + ".m4b");
                M4bAssembler.assemble(activity.getApplicationContext(), chapterDirectory, m4b,
                        new M4bAssembler.StageListener() {
                            @Override public void onStage(String stage) {
                                activity.runOnUiThread(() -> {
                                    if (progress.isShowing()) progress.setMessage(stage);
                                });
                            }
                            @Override public void onProgress(int percent) {
                                activity.runOnUiThread(() -> {
                                    if (progress.isShowing()) {
                                        progress.setMax(100);
                                        progress.setProgress(percent);
                                    }
                                });
                            }
                        }, cancelRequested::get);
                activity.runOnUiThread(() -> {
                    if (progress.isShowing()) progress.setMessage("Saving verified M4B to Downloads…");
                });
                Uri downloadsUri = copyToDownloads(activity, m4b, cancelRequested);
                if (downloadsUri != null) cleanupPrivateWorkspace(chapterDirectory, m4b);
                activity.runOnUiThread(() -> {
                    autoExportRunning = false;
                    clearPendingExport(activity);
                    if (progress.isShowing()) progress.dismiss();
                    if (downloadsUri != null) {
                        Intent share = new Intent(Intent.ACTION_SEND);
                        share.setType("audio/mp4");
                        share.putExtra(Intent.EXTRA_STREAM, downloadsUri);
                        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        activity.startActivity(Intent.createChooser(share, "Share M4B audiobook"));
                    } else {
                        new AlertDialog.Builder(activity).setTitle("M4B ready")
                                .setMessage("Saved audiobook: " + m4b.getAbsolutePath())
                                .setPositiveButton("OK", null).show();
                    }
                });
            } catch (Throwable failure) {
                final String failureMessage = failure.getMessage() == null
                        ? failure.getClass().getSimpleName() : failure.getMessage();
                activity.runOnUiThread(() -> {
                    autoExportRunning = false;
                    // Keep the pending book/voice checkpoint, but pause automatic retries.
                    // The user can explicitly retry from the Downloaded action.
                    activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                            .putBoolean(PREF_PAUSED, true)
                            .putString(PREF_PAUSED_READ_ID, readIdOf(readMetaForExport))
                            .putString(PREF_PAUSED_VOICE_ID, voiceIdOf(readMetaForExport))
                            .apply();
                    if (progress.isShowing()) progress.dismiss();
                    new AlertDialog.Builder(activity)
                            .setTitle(cancelRequested.get() ? "Export cancelled" : "Export paused")
                            .setMessage(cancelRequested.get()
                                    ? "Verified chapter checkpoints were kept. Tap the Downloaded action to resume."
                                    : failureMessage + "\n\nVerified chapter checkpoints were kept. You can retry without exporting completed chapters again.")
                            .setPositiveButton("Retry", (dialog, which) -> beginExport(activity))
                            .setNegativeButton("Later", null).show();
                });
            }
        }, "ElevenReader-Audiobook-Export");
        worker.setDaemon(true);
        worker.start();
    }

    private static boolean hasReadMetaShape(Object value) {
        try {
            value.getClass().getMethod("getReadId");
            value.getClass().getMethod("getOfflineReadData");
            value.getClass().getMethod("getChapters");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String stringGetter(Object target, String method) {
        try {
            Object value = target.getClass().getMethod(method).invoke(target);
            return value == null ? "" : value.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String listGetter(Object target, String method) {
        try {
            Object value = target.getClass().getMethod(method).invoke(target);
            if (!(value instanceof List)) return "";
            List<?> items = (List<?>) value;
            List<String> values = new ArrayList<>();
            for (Object item : items) {
                if (item != null && !item.toString().trim().isEmpty()) values.add(item.toString().trim());
            }
            return android.text.TextUtils.join(", ", values);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String encodeMetadata(String value) throws IOException {
        return Base64.encodeToString((value == null ? "" : value).getBytes("UTF-8"), Base64.NO_WRAP);
    }

    private static String coverUrlOf(Object readMeta) {
        try {
            Object value = readMeta.getClass().getMethod("getCoverImageUrls").invoke(readMeta);
            if (value instanceof Map) {
                Map<?, ?> urls = (Map<?, ?>) value;
                String selected = null;
                int bestScore = -1;
                for (Map.Entry<?, ?> entry : urls.entrySet()) {
                    if (entry.getValue() == null) continue;
                    String url = entry.getValue().toString().trim();
                    String key = entry.getKey() == null ? "" : entry.getKey().toString().toLowerCase(Locale.ROOT);
                    int score = key.contains("original") ? 4 : key.contains("large") ? 3
                            : key.contains("high") ? 2 : key.contains("medium") ? 1 : 0;
                    if (!url.isEmpty() && score > bestScore) {
                        selected = url;
                        bestScore = score;
                    }
                }
                if (selected != null) return selected;
            }
        } catch (Throwable ignored) {
            // Some imported reads do not have remote cover variants.
        }
        return stringGetter(readMeta, "getArticleImageUrl");
    }

    private static boolean isTrustedCoverUrl(URL url) {
        String host = url.getHost().toLowerCase(Locale.ROOT);
        return "https".equalsIgnoreCase(url.getProtocol())
                && (url.getPort() == -1 || url.getPort() == 443)
                && (host.equals("elevenlabs.io") || host.endsWith(".elevenlabs.io")
                || host.equals("elevenreader.io") || host.endsWith(".elevenreader.io")
                || host.equals("storage.googleapis.com"));
    }

    private static File downloadCover(Context context, String coverUrl, File directory) {
        if (coverUrl == null || coverUrl.trim().isEmpty()) return null;
        File jpg = new File(directory, "cover.jpg");
        File png = new File(directory, "cover.png");
        if (jpg.isFile() && jpg.length() > 0) return jpg;
        if (png.isFile() && png.length() > 0) return png;
        HttpURLConnection connection = null;
        File temp = new File(directory, "cover.partial");
        if (temp.exists()) temp.delete();
        try {
            URL url = new URL(coverUrl);
            int response = -1;
            for (int redirects = 0; redirects <= 3; redirects++) {
                if (!isTrustedCoverUrl(url)) return null;
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(15000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("User-Agent", "ElevenReader-Audiobook-Exporter/1.0");
                response = connection.getResponseCode();
                if (response >= 300 && response < 400) {
                    String location = connection.getHeaderField("Location");
                    connection.disconnect();
                    connection = null;
                    if (location == null || redirects == 3) return null;
                    url = new URL(url, location);
                    continue;
                }
                break;
            }
            if (connection == null || response < 200 || response >= 300) return null;
            String type = connection.getContentType();
            boolean isJpeg = type != null && (type.toLowerCase(Locale.ROOT).contains("image/jpeg")
                    || type.toLowerCase(Locale.ROOT).contains("image/jpg"));
            boolean isPng = type != null && type.toLowerCase(Locale.ROOT).contains("image/png");
            if (!isJpeg && !isPng) return null;
            long length = connection.getContentLengthLong();
            if (length > 10L * 1024L * 1024L) return null;
            try (java.io.InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > 10L * 1024L * 1024L) throw new IOException("Cover image exceeds the size limit.");
                    output.write(buffer, 0, count);
                }
                output.flush();
                output.getFD().sync();
            }
            byte[] prefix = readPrefix(temp, 8);
            if (isJpeg && (prefix.length < 3 || (prefix[0] & 0xff) != 0xff
                    || (prefix[1] & 0xff) != 0xd8 || (prefix[2] & 0xff) != 0xff)) {
                temp.delete();
                return null;
            }
            if (isPng && (prefix.length < 8 || prefix[0] != (byte) 0x89 || prefix[1] != 0x50
                    || prefix[2] != 0x4e || prefix[3] != 0x47)) {
                temp.delete();
                return null;
            }
            File target = isJpeg ? jpg : png;
            moveReplacing(temp, target);
            return target;
        } catch (Throwable ignored) {
            temp.delete();
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String lastUsedVoiceIdOf(Object readMeta) {
        try {
            Object value = readMeta.getClass().getMethod("getLastUsedVoiceId").invoke(readMeta);
            return value == null ? null : value.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String voiceIdOf(Object readMeta) {
        try {
            Object offline = readMeta.getClass().getMethod("getOfflineReadData").invoke(readMeta);
            Object value = offline == null ? null : offline.getClass().getMethod("getVoiceId").invoke(offline);
            if (value != null && !value.toString().isEmpty()) return value.toString();
        } catch (Throwable ignored) {
            // Fall back to the voice currently selected in the reader.
        }
        return lastUsedVoiceIdOf(readMeta);
    }

    private static String readIdOf(Object readMeta) {
        try {
            return (String) readMeta.getClass().getMethod("getReadId").invoke(readMeta);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean sameRead(String expected, Object readMeta) {
        return expected != null && expected.equals(readIdOf(readMeta));
    }

    private static boolean isOfflineReady(Object readMeta) {
        try {
            Object offline = readMeta.getClass().getMethod("getOfflineReadData").invoke(readMeta);
            Object status = offline == null ? null : offline.getClass().getMethod("getStatus").invoke(offline);
            return status != null && "READY".equals(status.toString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object invokeOriginalCallback(Object callback, Object action) {
        if (callback == null || action == null) return unitValue();
        try {
            Class<?> sourceType = Class.forName("io.elevenlabs.domain.Analytics$Event$PlayerActionSource");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object source = Enum.valueOf((Class<? extends Enum>) sourceType, "ActionsSheetMenuItem");
            for (Method method : callback.getClass().getMethods()) {
                if ("invoke".equals(method.getName()) && method.getParameterTypes().length == 2) {
                    return method.invoke(callback, action, source);
                }
            }
        } catch (Throwable failure) {
            CrashLogProvider.recordEvent("original_download_callback_failed=" + failure.getClass().getName()
                    + ":" + String.valueOf(failure.getMessage()));
            Log.e("ElevenReaderExport", "Original download callback failed", failure);
        }
        return unitValue();
    }

    private static Object unitValue() {
        try {
            java.lang.reflect.Field field = Class.forName("vta").getDeclaredField("a");
            field.setAccessible(true);
            return field.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Convenience entry point for the player patch. ReadMeta and its domain
     * models remain owned by ElevenReader; reflection avoids bundling duplicate
     * copies of app classes into the extension APK.
     */
    public static File exportReadMeta(Context context, Object readMeta, File outputDirectory)
            throws IOException, JSONException {
        return exportReadMeta(context, readMeta, outputDirectory, null);
    }

    public static File exportReadMeta(
            Context context, Object readMeta, File outputDirectory, ExportProgressListener progressListener
    ) throws IOException, JSONException {
        return exportReadMeta(context, readMeta, outputDirectory, progressListener, null);
    }

    private static File exportReadMeta(
            Context context, Object readMeta, File outputDirectory,
            ExportProgressListener progressListener, AtomicBoolean cancelSignal
    ) throws IOException, JSONException {
        if (readMeta == null) throw new IllegalArgumentException("Current book metadata is unavailable.");
        try {
            String readId = (String) readMeta.getClass().getMethod("getReadId").invoke(readMeta);
            String title = (String) readMeta.getClass().getMethod("getTitle").invoke(readMeta);
            String author = stringGetter(readMeta, "getAuthor");
            String narrator = listGetter(readMeta, "getNarrators");
            String language = stringGetter(readMeta, "getLanguage");
            String genre = listGetter(readMeta, "getGenre");
            String publicationDate = stringGetter(readMeta, "getPublicationDate");
            String description = stringGetter(readMeta, "getDescription");
            String coverUrl = coverUrlOf(readMeta);
            boolean drm = ((Boolean) readMeta.getClass().getMethod("getUseDrm").invoke(readMeta)).booleanValue();
            if (drm) throw new IOException("DRM-protected books cannot be exported.");

            Object offlineData = readMeta.getClass().getMethod("getOfflineReadData").invoke(readMeta);
            if (offlineData == null) throw new IOException("Download this book in ElevenReader before exporting it.");
            Object status = offlineData.getClass().getMethod("getStatus").invoke(offlineData);
            if (status == null || !"READY".equals(status.toString())) {
                throw new IOException("ElevenReader must finish its offline download before export.");
            }
            String voiceId = (String) offlineData.getClass().getMethod("getVoiceId").invoke(offlineData);
            Object chapterValue = readMeta.getClass().getMethod("getChapters").invoke(readMeta);
            if (!(chapterValue instanceof List)) throw new IOException("ElevenReader chapter metadata is unavailable.");

            JSONArray chapters = new JSONArray();
            for (Object chapter : (List<?>) chapterValue) {
                JSONObject row = new JSONObject();
                row.put("index", ((Number) chapter.getClass().getMethod("getIndex").invoke(chapter)).intValue());
                row.put("title", chapter.getClass().getMethod("getChapterName").invoke(chapter));
                row.put("startingCharOffset", ((Number) chapter.getClass().getMethod("getStartingCharOffset").invoke(chapter)).longValue());
                row.put("charCount", ((Number) chapter.getClass().getMethod("getCharCount").invoke(chapter)).longValue());
                row.put("fileNumber", chapter.getClass().getMethod("getAudioFileNumber").invoke(chapter));
                row.put("offlineReady", true);
                row.put("drmProtected", false);
                chapters.put(row);
            }
            if (progressListener != null) progressListener.onProgress(0, chapters.length());
            return exportOfflineBook(context, readId, voiceId, title, author, narrator,
                    language, genre, publicationDate, description, coverUrl, chapters,
                    outputDirectory, progressListener, cancelSignal);
        } catch (IOException | JSONException failure) {
            throw failure;
        } catch (ReflectiveOperationException | ClassCastException failure) {
            throw new IOException("This ElevenReader version does not expose the expected book metadata.", failure);
        }
    }

    public static File exportOfflineBook(
            Context context,
            String readId,
            String voiceId,
            String bookTitle,
            String author,
            String narrator,
            String language,
            String genre,
            String publicationDate,
            String description,
            String coverUrl,
            JSONArray chapters,
            File outputDirectory,
            ExportProgressListener progressListener
    ) throws IOException, JSONException {
        return exportOfflineBook(context, readId, voiceId, bookTitle, author, narrator,
                language, genre, publicationDate, description, coverUrl, chapters,
                outputDirectory, progressListener, null);
    }

    private static File exportOfflineBook(
            Context context,
            String readId,
            String voiceId,
            String bookTitle,
            String author,
            String narrator,
            String language,
            String genre,
            String publicationDate,
            String description,
            String coverUrl,
            JSONArray chapters,
            File outputDirectory,
            ExportProgressListener progressListener,
            AtomicBoolean cancelSignal
    ) throws IOException, JSONException {
        if (context == null) throw new IllegalArgumentException("Context is required.");
        requireSafeSegment(readId, "readId");
        requireSafeSegment(voiceId, "voiceId");
        if (bookTitle == null || bookTitle.trim().isEmpty()) {
            throw new IllegalArgumentException("Book title is required.");
        }
        if (chapters == null || chapters.length() < 1 || chapters.length() > MAX_CHAPTERS) {
            throw new IllegalArgumentException("Invalid chapter list.");
        }
        if (outputDirectory == null) throw new IllegalArgumentException("Output directory is required.");
        if (!outputDirectory.isDirectory() && !outputDirectory.mkdirs()) {
            throw new IOException("Could not create export directory.");
        }

        if (!isSafePathSegment(readId) || !isSafePathSegment(voiceId)) {
            throw new IOException("Invalid book or voice identifier.");
        }
        File filesDir = context.getFilesDir();
        File cacheRoot = new File(filesDir, "audiodata-v1");
        File cache = new File(new File(cacheRoot, readId), voiceId);
        if (!cache.getCanonicalFile().toPath().startsWith(cacheRoot.getCanonicalFile().toPath())
                || !cache.isDirectory()) {
            throw new IOException("ElevenReader offline audio cache is unavailable.");
        }

        List<ChapterRow> rows = new ArrayList<>(chapters.length());
        Set<Integer> indices = new HashSet<>();
        for (int i = 0; i < chapters.length(); i++) {
            JSONObject item = chapters.getJSONObject(i);
            int index = item.getInt("index");
            String title = item.optString("title", "Chapter " + (i + 1));
            long start = item.getLong("startingCharOffset");
            long length = item.getLong("charCount");
            boolean ready = item.optBoolean("offlineReady", false);
            boolean drm = item.optBoolean("drmProtected", false);
            // ElevenReader model versions may expose either zero-based or one-based
            // chapter ordinals. Normalize only a complete, contiguous sequence.
            if (index < 0 || index > chapters.length() || !indices.add(index)) {
                throw new IOException("Chapter indices must be unique and contiguous.");
            }
            if (!ready) throw new IOException("Chapter " + (i + 1) + " is not READY in ElevenReader.");
            if (drm) throw new IOException("DRM-protected chapters cannot be exported.");
            if (start < 0 || length <= 0 || start > Long.MAX_VALUE - length) {
                throw new IOException("Chapter " + (i + 1) + " has an invalid text range.");
            }
            rows.add(new ChapterRow(index, title, start, start + length));
        }
        Collections.sort(rows, Comparator.comparingInt(row -> row.index));
        int indexBase = rows.get(0).index;
        if (indexBase != 0 && indexBase != 1) {
            throw new IOException("Chapter numbering must begin at zero or one.");
        }
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).index != i + indexBase) {
                throw new IOException("Chapter list is not complete and contiguous.");
            }
        }
        if (indexBase == 1) {
            for (int i = 0; i < rows.size(); i++) {
                ChapterRow row = rows.get(i);
                rows.set(i, new ChapterRow(i, row.title, row.start, row.end));
            }
        }

        File bookDirectory = new File(outputDirectory,
                safeBookName(readId) + "-" + safeBookName(voiceId));
        if (!bookDirectory.isDirectory() && !bookDirectory.mkdirs()) {
            throw new IOException("Could not create the book checkpoint directory.");
        }
        List<ChunkFile> allChunks = listChunks(cache);
        if (allChunks.isEmpty()) throw new IOException("No offline audio chunks were found for this book.");
        File coverFile = downloadCover(context, coverUrl, bookDirectory);
        File manifestFile = new File(bookDirectory, "export-manifest.properties");
        Properties manifest = loadManifest(manifestFile, readId, voiceId, rows.size());
        java.util.TreeMap<Integer, ChapterResult> completed = new java.util.TreeMap<>();

        for (ChapterRow row : rows) {
            if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
            ChapterResult result = verifyExistingChapter(bookDirectory, manifest, row);
            if (result == null) {
                result = exportChapter(bookDirectory, row, allChunks, cancelSignal);
            }
            completed.put(row.index, result);
            writeManifest(manifestFile, bookTitle, author, narrator, language, genre,
                    publicationDate, description, readId, voiceId, rows.size(), completed);
            manifest = loadManifest(manifestFile, readId, voiceId, rows.size());
            if (progressListener != null && (completed.size() % 10 == 0 || completed.size() == rows.size())) {
                progressListener.onProgress(completed.size(), rows.size());
            }
        }

        if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
        if (completed.size() != rows.size()) {
            throw new IOException("Not every chapter has a verified checkpoint.");
        }
        // Keep the original chapter checkpoints in place while FFmpeg reads them.
        // This avoids creating and then re-extracting a second full-book ZIP copy.
        return bookDirectory;
    }

    private static Properties loadManifest(File file, String readId, String voiceId, int total)
            throws IOException {
        Properties manifest = new Properties();
        if (!file.exists()) return manifest;
        if (!file.isFile()) throw new IOException("Export manifest is not a regular file.");
        try (FileInputStream input = new FileInputStream(file)) {
            manifest.load(input);
        }
        if (!("2".equals(manifest.getProperty("schema")) || "3".equals(manifest.getProperty("schema")))
                || !readId.equals(manifest.getProperty("readId"))
                || !voiceId.equals(manifest.getProperty("voiceId"))
                || !Integer.toString(total).equals(manifest.getProperty("totalChapters"))) {
            throw new IOException("Saved export belongs to a different book, voice, or chapter count.");
        }
        return manifest;
    }

    private static ChapterResult verifyExistingChapter(File directory, Properties manifest, ChapterRow row)
            throws IOException {
        String checkpoint = manifest.getProperty("completed." + row.index);
        if (checkpoint == null) return null;
        String[] fields = checkpoint.split("\\|", 7);
        if (fields.length != 7) return null;
        try {
            int index = Integer.parseInt(fields[0]);
            String fileName = fields[1];
            long bytes = Long.parseLong(fields[2]);
            int chunks = Integer.parseInt(fields[3]);
            String digest = fields[4].toLowerCase(Locale.ROOT);
            String title = new String(Base64.decode(fields[5], Base64.DEFAULT), "UTF-8");
            long durationMs = Long.parseLong(fields[6]);
            if (index != row.index || fileName.isEmpty() || !new File(fileName).getName().equals(fileName)
                    || fileName.contains("\\") || bytes <= 0 || chunks <= 0
                    || digest.length() != 64 || !digest.matches("[0-9a-f]{64}") || durationMs <= 0) return null;
            File file = new File(directory, fileName);
            if (!file.getCanonicalFile().toPath().startsWith(directory.getCanonicalFile().toPath())
                    || !file.isFile() || file.length() != bytes || !digest.equals(sha256(file))) return null;
            return new ChapterResult(index, title, file, bytes, chunks, digest, durationMs);
        } catch (RuntimeException | java.io.UnsupportedEncodingException failure) {
            return null;
        }
    }

    private static void writeManifest(
            File file,
            String bookTitle,
            String author,
            String narrator,
            String language,
            String genre,
            String publicationDate,
            String description,
            String readId,
            String voiceId,
            int total,
            java.util.SortedMap<Integer, ChapterResult> completed
    ) throws IOException {
        Properties manifest = new Properties();
        manifest.setProperty("schema", "3");
        manifest.setProperty("bookTitle", encodeMetadata(bookTitle));
        manifest.setProperty("bookAuthor", encodeMetadata(author));
        manifest.setProperty("bookNarrator", encodeMetadata(narrator));
        manifest.setProperty("bookLanguage", encodeMetadata(language));
        manifest.setProperty("bookGenre", encodeMetadata(genre));
        manifest.setProperty("bookPublicationDate", encodeMetadata(publicationDate));
        manifest.setProperty("bookDescription", encodeMetadata(description));
        manifest.setProperty("readId", readId);
        manifest.setProperty("voiceId", voiceId);
        manifest.setProperty("totalChapters", Integer.toString(total));
        manifest.setProperty("completedCount", Integer.toString(completed.size()));
        for (ChapterResult result : completed.values()) {
            String title = Base64.encodeToString(result.title.getBytes("UTF-8"), Base64.NO_WRAP);
            manifest.setProperty("completed." + result.index, result.index + "|" + result.file.getName()
                    + "|" + result.bytes + "|" + result.chunkCount + "|" + result.sha256 + "|" + title
                    + "|" + result.durationMs);
        }
        File temp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream stream = new FileOutputStream(temp)) {
            manifest.store(stream, "ElevenReader audiobook export checkpoint");
            stream.getFD().sync();
        }
        moveReplacing(temp, file);
    }

    private static Uri copyToDownloads(Context context, File source, AtomicBoolean cancelSignal) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return null;
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, source.getName());
        values.put(MediaStore.Downloads.MIME_TYPE, "audio/mp4");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Could not create the Downloads export.");
        try (FileInputStream input = new FileInputStream(source);
             java.io.OutputStream output = context.getContentResolver().openOutputStream(uri, "w")) {
            if (output == null) throw new IOException("Could not open the Downloads export.");
            byte[] buffer = new byte[COPY_BUFFER];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
                output.write(buffer, 0, count);
            }
            output.flush();
        } catch (Throwable failure) {
            context.getContentResolver().delete(uri, null, null);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Could not copy the export to Downloads.", failure);
        }
        ContentValues ready = new ContentValues();
        ready.put(MediaStore.Downloads.IS_PENDING, 0);
        context.getContentResolver().update(uri, ready, null, null);
        return uri;
    }

    private static List<ChunkFile> listChunks(File cache) throws IOException {
        File[] files = cache.listFiles();
        if (files == null) throw new IOException("Could not list ElevenReader offline audio chunks.");
        List<ChunkFile> chunks = new ArrayList<>();
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith("_chunk.json") || !file.isFile()) continue;
            String number = name.substring(0, name.length() - "_chunk.json".length());
            try {
                chunks.add(new ChunkFile(Long.parseLong(number), file));
            } catch (NumberFormatException ignored) {
                // Ignore unrelated files in the app-private cache directory.
            }
        }
        Collections.sort(chunks, Comparator.comparingLong(chunk -> chunk.position));
        return chunks;
    }

    private static ChapterResult exportChapter(
            File destination, ChapterRow chapter, List<ChunkFile> allChunks,
            AtomicBoolean cancelSignal
    ) throws IOException {
        String fileName = String.format(Locale.ROOT, "%04d-%s.mp3",
                chapter.index + 1, safeBookName(chapter.title));
        File target = new File(destination, fileName);
        File temp = new File(destination, fileName + ".partial");
        if (temp.exists() && !temp.delete()) throw new IOException("Could not clear partial chapter.");

        int low = 0;
        int high = allChunks.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (allChunks.get(middle).position <= chapter.start) low = middle + 1;
            else high = middle;
        }
        int firstChunk = Math.max(0, low - 1);
        long coveredUntil = chapter.start;
        long chapterDurationMs = 0;
        int written = 0;
        try (BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(temp), COPY_BUFFER)) {
            for (int chunkIndex = firstChunk; chunkIndex < allChunks.size(); chunkIndex++) {
                if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
                ChunkFile chunk = allChunks.get(chunkIndex);
                if (chunk.position >= chapter.end) break;
                JSONObject json = new JSONObject(readUtf8(chunk.file));
                JSONObject alignment = json.optJSONObject("alignment");
                if (alignment == null) {
                    if (chunk.position < chapter.start) {
                        throw new IOException("Chapter " + (chapter.index + 1)
                                + " starts inside a chunk without alignment metadata.");
                    }
                    throw new IOException("Chunk alignment metadata is missing for chapter " + (chapter.index + 1) + ".");
                }

                JSONArray chars = findAlignmentArray(alignment, "chars");
                JSONArray durations = findAlignmentArray(alignment, "charDurationsMs");
                if (chars == null || durations == null || chars.length() != durations.length()
                        || chars.length() == 0) {
                    throw new IOException("Invalid character alignment in " + chunk.file.getName());
                }
                long chunkEnd = chunk.position + chars.length();
                if (chunkEnd <= chapter.start || chunk.position >= chapter.end) continue;

                long overlapStart = Math.max(chapter.start, chunk.position);
                long overlapEnd = Math.min(chapter.end, chunkEnd);
                if (overlapStart != coveredUntil) {
                    throw new IOException("Missing or overlapping alignment coverage at character "
                            + coveredUntil + " in chapter " + (chapter.index + 1) + ".");
                }

                int fromChar = (int) (overlapStart - chunk.position);
                int toChar = (int) (overlapEnd - chunk.position);
                chapterDurationMs = Math.addExact(chapterDurationMs,
                        alignedDurationMs(durations, fromChar, toChar));
                String payload = json.optString("audio", "");
                if (payload.trim().isEmpty()) {
                    throw new IOException("Audio payload is missing in " + chunk.file.getName());
                }
                byte[] audio;
                try {
                    audio = Base64.decode(payload, Base64.DEFAULT);
                } catch (IllegalArgumentException ex) {
                    throw new IOException("Invalid audio payload in " + chunk.file.getName(), ex);
                }
                if (!isPlausibleMp3(audio)) {
                    throw new IOException("Unrecognized MP3 payload in " + chunk.file.getName());
                }

                Mp3FrameIndex frameIndex = Mp3FrameIndex.parse(audio);
                long fromTimeMs = fromChar == 0 ? 0L : alignedDurationMs(durations, 0, fromChar);
                long toTimeMs = toChar >= chars.length()
                        ? Long.MAX_VALUE
                        : (toChar == 0 ? 0L : alignedDurationMs(durations, 0, toChar));
                int fromByte = frameIndex.byteOffsetAtMillis(fromTimeMs);
                int toByte = toTimeMs == Long.MAX_VALUE
                        ? frameIndex.dataEnd()
                        : frameIndex.byteOffsetAtMillis(toTimeMs);
                if (fromByte < 0 || toByte > audio.length || toByte <= fromByte) {
                    throw new IOException("Could not trim MP3 frames at chapter boundary in " + chunk.file.getName());
                }
                output.write(audio, fromByte, toByte - fromByte);
                written++;
                coveredUntil = overlapEnd;
                if (coveredUntil >= chapter.end) break;
            }
        } catch (Throwable failure) {
            temp.delete();
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Could not extract chapter " + (chapter.index + 1), failure);
        }

        if (written == 0 || coveredUntil != chapter.end || temp.length() == 0 || chapterDurationMs <= 0) {
            temp.delete();
            throw new IOException("Chapter " + (chapter.index + 1) + " does not have complete aligned audio.");
        }
        if (!isPlausibleMp3(readPrefix(temp, 4))) {
            temp.delete();
            throw new IOException("Extracted chapter " + (chapter.index + 1) + " is not a valid MP3 stream.");
        }
        syncFile(temp);
        moveReplacing(temp, target);
        return new ChapterResult(chapter.index, chapter.title, target, target.length(), written,
                sha256(target), chapterDurationMs);
    }

    private static JSONArray findAlignmentArray(JSONObject alignment, String expected) {
        JSONArray direct = alignment.optJSONArray(expected);
        if (direct != null) return direct;
        String snake = expected.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
        direct = alignment.optJSONArray(snake);
        if (direct != null) return direct;
        Iterator<String> keys = alignment.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String lower = key.toLowerCase(Locale.ROOT);
            if ("chars".equals(expected) && lower.contains("char") && !lower.contains("duration")
                    && !lower.contains("start")) return alignment.optJSONArray(key);
            if ("charDurationsMs".equals(expected) && lower.contains("duration") && lower.contains("char")) {
                return alignment.optJSONArray(key);
            }
        }
        return null;
    }

    private static long alignedDurationMs(JSONArray durations, int fromChar, int toChar)
            throws IOException {
        if (fromChar < 0 || toChar <= fromChar || toChar > durations.length()) {
            throw new IOException("Character duration range is invalid.");
        }
        long total = 0;
        try {
            for (int i = fromChar; i < toChar; i++) {
                long value = durations.getLong(i);
                if (value < 0) throw new IOException("Character duration cannot be negative.");
                total = Math.addExact(total, value);
            }
        } catch (JSONException failure) {
            throw new IOException("Invalid character duration in audio alignment.", failure);
        } catch (ArithmeticException failure) {
            throw new IOException("Chapter duration exceeds the supported range.", failure);
        }
        return total;
    }

    /**
     * Maps aligned timestamps to actual MPEG audio frame boundaries. ElevenReader's
     * MP3 output is not guaranteed to be constant-bitrate: frame sizes vary with
     * bitrate, sample rate, MPEG version, and padding. The old 417-byte/1152-sample
     * estimate silently cut VBR streams at incorrect byte offsets.
     */
    private static final class Mp3FrameIndex {
        private static final int[][] MPEG1_BITRATES = {
                {}, {0, 32, 64, 96, 128, 160, 192, 224, 256, 288, 320, 352, 384, 416, 448},
                {0, 32, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384},
                {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320}
        };
        private static final int[][] MPEG2_BITRATES = {
                {}, {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256},
                {0, 32, 48, 56, 64, 80, 96, 112, 128, 144, 160, 176, 192, 224, 256},
                {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160}
        };
        private final int[] offsets;
        private final long[] startsMicros;
        private final int dataEnd;

        private Mp3FrameIndex(int[] offsets, long[] startsMicros, int dataEnd) {
            this.offsets = offsets;
            this.startsMicros = startsMicros;
            this.dataEnd = dataEnd;
        }

        static Mp3FrameIndex parse(byte[] audio) throws IOException {
            if (audio == null || audio.length < 4) throw new IOException("MP3 chunk is too short.");
            int position = 0;
            if (audio.length >= 10 && audio[0] == 'I' && audio[1] == 'D' && audio[2] == '3') {
                int size = ((audio[6] & 0x7f) << 21) | ((audio[7] & 0x7f) << 14)
                        | ((audio[8] & 0x7f) << 7) | (audio[9] & 0x7f);
                long tagEnd = 10L + size + ((audio[5] & 0x10) != 0 ? 10L : 0L);
                if (tagEnd > audio.length) throw new IOException("MP3 ID3 header is truncated.");
                position = (int) tagEnd;
            }

            java.util.ArrayList<Integer> frameOffsets = new java.util.ArrayList<>();
            java.util.ArrayList<Long> frameTimes = new java.util.ArrayList<>();
            long elapsedMicros = 0L;
            while (position + 4 <= audio.length) {
                if (audio[position] == 'T' && audio[position + 1] == 'A'
                        && audio[position + 2] == 'G') break; // ID3v1 footer
                int header = ((audio[position] & 0xff) << 24)
                        | ((audio[position + 1] & 0xff) << 16)
                        | ((audio[position + 2] & 0xff) << 8)
                        | (audio[position + 3] & 0xff);
                if ((header & 0xffe00000) != 0xffe00000) {
                    if (frameOffsets.isEmpty()) throw new IOException("MP3 frame sync was not found.");
                    // Permit only zero padding after the final complete frame.
                    for (int i = position; i < audio.length; i++) {
                        if (audio[i] != 0) throw new IOException("Unexpected data after the final MP3 frame.");
                    }
                    break;
                }
                int version = (header >>> 19) & 3;
                int layer = (header >>> 17) & 3;
                int bitrateIndex = (header >>> 12) & 15;
                int sampleRateIndex = (header >>> 10) & 3;
                int padding = (header >>> 9) & 1;
                if (version == 1 || layer == 0 || bitrateIndex == 0 || bitrateIndex == 15
                        || sampleRateIndex == 3) {
                    throw new IOException("Invalid MPEG audio frame header.");
                }
                boolean mpeg1 = version == 3;
                int layerTable = 4 - layer; // Layer I=3, II=2, III=1
                int bitrateKbps = (mpeg1 ? MPEG1_BITRATES : MPEG2_BITRATES)[layerTable][bitrateIndex];
                int sampleRate = new int[]{44100, 48000, 32000}[sampleRateIndex];
                if (version == 2) sampleRate /= 2;
                else if (version == 0) sampleRate /= 4;
                int samplesPerFrame = layer == 3 ? 384 : (layer == 1 && !mpeg1 ? 576 : 1152);
                int frameLength;
                if (layer == 3) frameLength = ((12 * bitrateKbps * 1000 / sampleRate) + padding) * 4;
                else if (layer == 1 && !mpeg1) frameLength = 72 * bitrateKbps * 1000 / sampleRate + padding;
                else frameLength = 144 * bitrateKbps * 1000 / sampleRate + padding;
                if (frameLength < 4 || position + frameLength > audio.length) {
                    throw new IOException("MP3 frame is truncated.");
                }
                boolean metadataFrame = false;
                if (frameOffsets.isEmpty()) {
                    int crcBytes = ((header >>> 16) & 1) == 0 ? 2 : 0;
                    int channelMode = (header >>> 6) & 3;
                    int sideInfoBytes = mpeg1
                            ? (channelMode == 3 ? 17 : 32)
                            : (channelMode == 3 ? 9 : 17);
                    int xingOffset = position + 4 + crcBytes + sideInfoBytes;
                    metadataFrame = hasMarker(audio, xingOffset, "Xing")
                            || hasMarker(audio, xingOffset, "Info")
                            || hasMarker(audio, position + 36, "VBRI");
                }
                // Xing/Info/VBRI's first frame carries stream metadata, not audible
                // samples. Exclude it from the alignment clock and start the exported
                // chapter at the first real audio frame.
                if (!metadataFrame) {
                    frameOffsets.add(position);
                    frameTimes.add(elapsedMicros);
                    elapsedMicros += (samplesPerFrame * 1000000L) / sampleRate;
                }
                position += frameLength;
            }
            if (frameOffsets.isEmpty()) throw new IOException("No complete MP3 frames were found.");
            frameOffsets.add(position);
            frameTimes.add(elapsedMicros);
            int[] offsets = new int[frameOffsets.size()];
            long[] times = new long[frameTimes.size()];
            for (int i = 0; i < offsets.length; i++) {
                offsets[i] = frameOffsets.get(i);
                times[i] = frameTimes.get(i);
            }
            return new Mp3FrameIndex(offsets, times, position);
        }

        private static boolean hasMarker(byte[] data, int offset, String marker) {
            if (offset < 0 || offset + 4 > data.length) return false;
            for (int i = 0; i < 4; i++) {
                if ((data[offset + i] & 0xff) != marker.charAt(i)) return false;
            }
            return true;
        }

        int byteOffsetAtMillis(long timeMs) {
            if (timeMs <= 0L) return offsets[0];
            long targetMicros = timeMs > Long.MAX_VALUE / 1000L
                    ? Long.MAX_VALUE : timeMs * 1000L;
            int low = 0;
            int high = startsMicros.length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (startsMicros[middle] <= targetMicros) low = middle + 1;
                else high = middle;
            }
            return offsets[Math.max(0, low - 1)];
        }

        int dataEnd() { return dataEnd; }
    }



    private static byte[] readPrefix(File file, int count) throws IOException {
        byte[] bytes = new byte[count];
        try (FileInputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < count) {
                int read = input.read(bytes, offset, count - offset);
                if (read < 0) break;
                offset += read;
            }
            return offset == count ? bytes : Arrays.copyOf(bytes, offset);
        }
    }

    private static String readUtf8(File file) throws IOException {
        long length = file.length();
        if (length <= 0 || length > 32L * 1024L * 1024L) {
            throw new IOException("Invalid chunk JSON size: " + file.getName());
        }
        byte[] bytes = new byte[(int) length];
        try (FileInputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < bytes.length) {
                int count = input.read(bytes, offset, bytes.length - offset);
                if (count < 0) throw new IOException("Truncated chunk JSON: " + file.getName());
                offset += count;
            }
        }
        return new String(bytes, "UTF-8");
    }

    private static String sha256(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (FileInputStream input = new FileInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest.digest()) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 is unavailable.", ex);
        }
    }

    private static boolean isPlausibleMp3(byte[] bytes) {
        if (bytes.length < 4) return false;
        if (bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') return true;
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        return first == 0xff && (second & 0xe0) == 0xe0;
    }

    private static void syncFile(File file) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(file, true)) {
            stream.getFD().sync();
        }
    }

    private static void moveReplacing(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void cleanupPrivateWorkspace(File chapterDirectory, File m4b) {
        try {
            deleteRecursively(chapterDirectory);
            if (m4b != null) m4b.delete();
        } catch (Throwable ignored) {
            // Cleanup is best-effort; the verified Downloads copy is already safe.
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static boolean isSafePathSegment(String value) {
        return value != null && !value.isEmpty() && !".".equals(value) && !"..".equals(value)
                && value.indexOf('/') < 0 && value.indexOf('\\') < 0;
    }

    private static String safeBookName(String value) {
        String safe = value == null ? "" : value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (safe.length() > 64) safe = safe.substring(0, 64);
        return safe.isEmpty() ? "chapter" : safe;
    }

    private static void requireSafeSegment(String value, String label) {
        if (value == null || value.trim().isEmpty() || value.equals(".") || value.equals("..")
                || value.contains("/") || value.contains("\\") || value.matches(".*[\\x00-\\x1f].*")) {
            throw new IllegalArgumentException("Invalid " + label + ".");
        }
    }

    private static final class ChapterRow {
        final int index;
        final String title;
        final long start;
        final long end;

        ChapterRow(int index, String title, long start, long end) {
            this.index = index;
            this.title = title;
            this.start = start;
            this.end = end;
        }
    }

    private static final class ChunkFile {
        final long position;
        final File file;

        ChunkFile(long position, File file) {
            this.position = position;
            this.file = file;
        }
    }

    private static final class ChapterResult {
        final int index;
        final String title;
        final File file;
        final long bytes;
        final int chunkCount;
        final String sha256;
        final long durationMs;

        ChapterResult(int index, String title, File file, long bytes, int chunkCount,
                      String sha256, long durationMs) {
            this.index = index;
            this.title = title;
            this.file = file;
            this.bytes = bytes;
            this.chunkCount = chunkCount;
            this.sha256 = sha256;
            this.durationMs = durationMs;
        }
    }
}
