package app.elevenreader.extension;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Gravity;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Early startup diagnostics initialized from PairIP Application.attachBaseContext.
 * The active log is kept in app-specific storage. MediaStore is touched only when
 * the user explicitly saves/shares a full .txt copy.
 */
public final class CrashLogProvider {
    private static final String TAG = "ElevenReaderDiag";
    private static final Object LOCK = new Object();
    private static final long MAX_LOG_BYTES = 50L * 1024L * 1024L;
    private static final int MAX_DISPLAY_BYTES = 1024 * 1024;
    private static volatile boolean initialized;
    private static volatile File logFile;
    private static volatile Thread.UncaughtExceptionHandler previousHandler;

    private CrashLogProvider() {}

    public static void initialize(Context context) {
        if (context == null || initialized) return;
        synchronized (LOCK) {
            if (initialized) return;
            try {
                Context app = context.getApplicationContext();
                if (app == null) app = context;
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                String name = "ElevenReader-" + stamp + "-pid" + Process.myPid() + ".txt";

                File directory = app.getExternalFilesDir("log");
                if (directory == null || (!directory.isDirectory() && !directory.mkdirs())) {
                    directory = new File(app.getFilesDir(), "log");
                    if (!directory.isDirectory() && !directory.mkdirs()) {
                        throw new IllegalStateException("Cannot create diagnostic log directory: " + directory);
                    }
                }
                logFile = new File(directory, name);
                try (FileOutputStream ignored = new FileOutputStream(logFile, true)) {
                    // Create the file before installing the crash handler.
                }

                initialized = true;
                append("=== ElevenReader patch diagnostics started ===");
                append("time=" + new Date());
                append("android=" + Build.VERSION.RELEASE + " api=" + Build.VERSION.SDK_INT);
                append("device=" + Build.MANUFACTURER + " " + Build.MODEL);
                append("pid=" + Process.myPid());
                append("log_path=" + logFile.getAbsolutePath());
                installCrashHandler();
                append("startup_logcat_capture=deferred_until_uncaught_exception");
                Log.i(TAG, "Diagnostic logger initialized: " + logFile);
            } catch (Throwable failure) {
                Log.e(TAG, "Diagnostic logger initialization failed", failure);
                initialized = false;
            }
        }
    }

    /** Append a compact event from the exporter without allowing logging to break the app. */
    public static void recordEvent(String message) {
        if (!initialized) return;
        append("EVENT " + new Date() + " " + (message == null ? "" : message));
    }

    /** Shows a selectable text box, copy action, and full .txt save/share action. */
    public static void showLogDialog(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        String visibleText = readLogTail();
        ScrollView scroll = new ScrollView(activity);
        TextView logText = new TextView(activity);
        logText.setText(visibleText);
        logText.setTextIsSelectable(true);
        logText.setTextSize(11f);
        logText.setGravity(Gravity.TOP | Gravity.START);
        logText.setPadding(20, 16, 20, 16);
        scroll.addView(logText, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(activity)
                .setTitle("ElevenReader debug log")
                .setView(scroll)
                .setPositiveButton("Copy visible text", (dialog, which) -> {
                    ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        clipboard.setPrimaryClip(ClipData.newPlainText("ElevenReader debug log", visibleText));
                        Toast.makeText(activity, "Visible log text copied", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Save full .txt", (dialog, which) -> shareLog(activity))
                .setNegativeButton("Close", null)
                .show();
    }

    /** Copies the complete log into Downloads and opens Android's share sheet. */
    public static void shareLog(Context context) {
        if (context == null) return;
        try {
            Uri savedUri = saveFullLogToDownloads(context);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_SUBJECT, "ElevenReader patch debug log");
            if (savedUri != null) {
                intent.putExtra(Intent.EXTRA_STREAM, savedUri);
                intent.setClipData(ClipData.newUri(context.getContentResolver(), "ElevenReader debug log", savedUri));
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                intent.putExtra(Intent.EXTRA_TEXT, readLogTail());
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(Intent.createChooser(intent, "Share debug log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable failure) {
            Log.e(TAG, "Unable to share diagnostic log", failure);
            try {
                Intent fallback = new Intent(Intent.ACTION_SEND);
                fallback.setType("text/plain");
                fallback.putExtra(Intent.EXTRA_SUBJECT, "ElevenReader patch debug log");
                fallback.putExtra(Intent.EXTRA_TEXT, readLogTail());
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(Intent.createChooser(fallback, "Share debug log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable ignored) {
                Log.e(TAG, "Unable to open debug log share sheet", ignored);
            }
        }
    }

    private static Uri saveFullLogToDownloads(Context context) {
        if (Build.VERSION.SDK_INT < 29 || logFile == null || !logFile.isFile()) return null;
        ContentResolver resolver = context.getContentResolver();
        Uri uri = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, logFile.getName());
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ElevenReader");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return null;

            try (InputStream input = new FileInputStream(logFile);
                 OutputStream output = resolver.openOutputStream(uri, "w")) {
                if (output == null) throw new IllegalStateException("Downloads provider returned no output stream.");
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
                output.flush();
            }

            ContentValues ready = new ContentValues();
            ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, ready, null, null);
            return uri;
        } catch (Throwable failure) {
            Log.e(TAG, "Unable to save full diagnostic log to Downloads", failure);
            if (uri != null) {
                try { resolver.delete(uri, null, null); } catch (Throwable ignored) {}
            }
            return null;
        }
    }

    private static String readLogTail() {
        if (logFile == null || !logFile.isFile()) return "No diagnostic log is available yet.";
        try (RandomAccessFile input = new RandomAccessFile(logFile, "r")) {
            long length = input.length();
            long start = Math.max(0L, length - MAX_DISPLAY_BYTES);
            input.seek(start);
            byte[] bytes = new byte[(int) (length - start)];
            input.readFully(bytes);
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (start > 0) {
                return "[Showing the last 1 MiB of " + length
                        + " bytes. Save full .txt exports the complete log.]\n\n" + text;
            }
            return text.isEmpty() ? "No diagnostic log is available yet." : text;
        } catch (Throwable failure) {
            return "Unable to read diagnostic log: " + failure;
        }
    }

    private static void checkpoint(String name) {
        append("=== CHECKPOINT: " + name + " ===");
        append("time=" + new Date() + " pid=" + Process.myPid()
                + " thread=" + Thread.currentThread().getName());
    }

    /** Checkpoint immediately before the original PairIP license check. */
    public static void beforePairIpLicense(Context context) {
        checkpoint("before_pairip_license");
    }

    /** Checkpoint immediately after the original PairIP license check returns. */
    public static void afterPairIpLicense(Context context) {
        checkpoint("after_pairip_license");
    }

    private static void installCrashHandler() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
            try {
                append("=== UNCAUGHT EXCEPTION ===");
                append("thread=" + thread.getName());
                StringWriter trace = new StringWriter();
                failure.printStackTrace(new PrintWriter(trace));
                append(trace.toString());
                dumpLogcatNow("uncaught-exception");
            } catch (Throwable loggingFailure) {
                Log.e(TAG, "Crash diagnostic capture failed", loggingFailure);
            } finally {
                Thread.UncaughtExceptionHandler previous = previousHandler;
                if (previous != null) previous.uncaughtException(thread, failure);
                else Process.killProcess(Process.myPid());
            }
        });
    }

    /** Persist the full exception chain for recoverable feature failures, not only process crashes. */
    public static void recordException(String label, Throwable failure) {
        if (!initialized) return;
        StringBuilder detail = new StringBuilder();
        detail.append(label == null ? "exception" : label).append('\n');
        if (failure != null) {
            java.io.StringWriter trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace));
            detail.append(trace);
        } else {
            detail.append("(no exception supplied)");
        }
        append("=== RECOVERABLE EXCEPTION ===\n" + detail.toString());
    }

    private static void append(String value) {
        synchronized (LOCK) {
            try {
                if (logFile == null) return;
                if (logFile.length() > MAX_LOG_BYTES) {
                    try (FileOutputStream output = new FileOutputStream(logFile, false)) {
                        output.write(("=== Log truncated after reaching " + MAX_LOG_BYTES + " bytes ===\n")
                                .getBytes(StandardCharsets.UTF_8));
                    }
                }
                try (FileOutputStream output = new FileOutputStream(logFile, true)) {
                    output.write((value + "\n").getBytes(StandardCharsets.UTF_8));
                    output.flush();
                }
            } catch (Throwable failure) {
                Log.e(TAG, "Unable to append diagnostic log", failure);
            }
        }
    }

    // Synchronous crash-path capture prevents process death from racing the dump.
    private static void dumpLogcatNow(String reason) {
        java.lang.Process process = null;
        try {
            append("\n=== LOGCAT DUMP: " + reason + " ===");
            process = Runtime.getRuntime().exec(new String[] {
                    "logcat", "-d", "-v", "threadtime", "-t", "4000"
            });
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) append(line);
            }
            process.waitFor();
            append("=== END LOGCAT DUMP ===");
        } catch (Throwable failure) {
            append("logcat capture failed: " + failure);
            if (process != null) process.destroy();
        }
    }
}
