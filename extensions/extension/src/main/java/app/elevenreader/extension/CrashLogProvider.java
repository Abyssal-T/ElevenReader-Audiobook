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
import java.io.ByteArrayOutputStream;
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
    private static final long MAX_LOG_BYTES = 32L * 1024L * 1024L;
    private static final int MAX_LOG_BACKUPS = 3;
    private static volatile java.lang.Process logcatProcess;
    private static volatile Thread logcatThread;
    private static final int MAX_DISPLAY_BYTES = 256 * 1024;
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
                String name = "ElevenReader-persistent.txt";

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
                append("process_start pid=" + Process.myPid());
                dumpPreviousProcessLogcat(directory);
                startLogcatCapture();
                append("logcat_capture=started_for_own_process");
                Log.i(TAG, "Diagnostic logger initialized: " + logFile);
            } catch (Throwable failure) {
                Log.e(TAG, "Diagnostic logger initialization failed", failure);
                initialized = false;
            }
        }
    }

    /** Continuously retain all logcat records visible to this application process. */
    private static void startLogcatCapture() {
        if (logcatThread != null && logcatThread.isAlive()) return;
        Thread thread = new Thread(() -> {
            java.lang.Process process = null;
            try {
                process = Runtime.getRuntime().exec(new String[] {
                        "logcat", "-v", "threadtime", "--pid=" + Process.myPid(), "*:V"
                });
                logcatProcess = process;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) append("LOGCAT " + line);
                }
                append("logcat_capture_stopped exit=" + process.waitFor());
            } catch (Throwable failure) {
                append("logcat_capture_failed " + failure);
                Log.e(TAG, "Continuous logcat capture failed", failure);
            } finally {
                if (process != null) process.destroy();
                logcatProcess = null;
            }
        }, "ElevenReader-Persistent-Logcat");
        thread.setDaemon(true);
        logcatThread = thread;
        thread.start();
    }

    /** Recover buffered logcat from the last process after a crash or force-stop. */
    private static void dumpPreviousProcessLogcat(File directory) {
        File pidFile = new File(directory, "last-process-pid.txt");
        int previousPid = -1;
        try {
            if (pidFile.isFile()) {
                String value = new String(java.nio.file.Files.readAllBytes(pidFile.toPath()),
                        StandardCharsets.UTF_8).trim();
                previousPid = Integer.parseInt(value);
            }
        } catch (Throwable failure) {
            append("previous_pid_read_failed " + failure);
        }
        if (previousPid > 0 && previousPid != Process.myPid()) {
            java.lang.Process process = null;
            try {
                append("=== PREVIOUS PROCESS LOGCAT pid=" + previousPid + " ===");
                process = Runtime.getRuntime().exec(new String[] {
                        "logcat", "-d", "-v", "threadtime", "--pid=" + previousPid, "-t", "10000", "*:V"
                });
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) append("PREVIOUS_LOGCAT " + line);
                }
                process.waitFor();
                append("=== END PREVIOUS PROCESS LOGCAT ===");
            } catch (Throwable failure) {
                append("previous_process_logcat_recovery_failed " + failure);
            } finally {
                if (process != null) process.destroy();
            }
        }
        try (FileOutputStream output = new FileOutputStream(pidFile, false)) {
            output.write(Integer.toString(Process.myPid()).getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        } catch (Throwable failure) {
            append("current_pid_persist_failed " + failure);
        }
    }

    /** Append a compact event from the exporter without allowing logging to break the app. */
    public static void recordEvent(String message) {
        if (!initialized) return;
        append("EVENT " + new Date() + " " + (message == null ? "" : message));
    }

    /** Shows a small initial tail and loads older text only when requested. */
    public static void showLogDialog(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        final int pageBytes = 16 * 1024;
        final int maxVisibleBytes = 64 * 1024;
        final long[] nextOffset = { logFile != null && logFile.isFile() ? logFile.length() : 0L };
        final StringBuilder visible = new StringBuilder();
        final TextView logText = new TextView(activity);
        long initialStart = Math.max(0L, nextOffset[0] - pageBytes);
        logText.setText(readLogRange(initialStart, nextOffset[0]));
        visible.append(logText.getText());
        nextOffset[0] = initialStart;
        logText.setTextIsSelectable(true);
        logText.setTextSize(11f);
        logText.setGravity(Gravity.TOP | Gravity.START);
        logText.setPadding(20, 16, 20, 16);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(logText, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        android.widget.LinearLayout content = new android.widget.LinearLayout(activity);
        content.setOrientation(android.widget.LinearLayout.VERTICAL);
        content.addView(scroll, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        android.widget.Button loadOlder = new android.widget.Button(activity);
        loadOlder.setText("Load older entries");
        loadOlder.setOnClickListener(v -> {
            if (logFile == null || nextOffset[0] <= 0L) {
                loadOlder.setEnabled(false);
                return;
            }
            long end = nextOffset[0];
            long start = Math.max(0L, end - pageBytes);
            String older = readLogRange(start, end);
            int remaining = maxVisibleBytes - visible.length();
            if (older.length() > remaining) {
                older = older.substring(Math.max(0, older.length() - Math.max(0, remaining)));
                loadOlder.setEnabled(false);
                loadOlder.setText("Display limit reached — save full log");
            }
            visible.insert(0, older);
            logText.setText(visible.toString());
            nextOffset[0] = start;
            if (start == 0L) {
                loadOlder.setEnabled(false);
                loadOlder.setText("Beginning of log");
            }
            scroll.post(() -> scroll.fullScroll(android.view.View.FOCUS_UP));
        });
        content.addView(loadOlder);

        android.widget.Button clear = new android.widget.Button(activity);
        clear.setText("Clear all log history");
        clear.setOnClickListener(v -> confirmClearLog(activity, () -> {
            visible.setLength(0);
            nextOffset[0] = logFile != null && logFile.isFile() ? logFile.length() : 0L;
            visible.append(readLogRange(0L, nextOffset[0]));
            logText.setText(visible.toString());
            loadOlder.setEnabled(false);
            loadOlder.setText("Beginning of log");
        }));
        content.addView(clear);

        new AlertDialog.Builder(activity)
                .setTitle("ElevenReader debug log")
                .setView(content)
                .setPositiveButton("Copy full .txt", (dialog, which) -> {
                    ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) {
                        try {
                            // Clipboard content crosses Android Binder. Copying the
                            // complete persistent log can exceed the transaction limit
                            // on long sessions, so keep clipboard copies deliberately
                            // small and direct users to "Save full .txt" for everything.
                            String complete = readCompleteLogHistory();
                            int copyLimit = 24 * 1024;
                            boolean truncated = complete.length() > copyLimit;
                            String copyText = truncated
                                    ? "[Clipboard copy truncated to the latest 24 KB of text. Use Save full .txt for the complete log.]\\n\\n"
                                            + complete.substring(complete.length() - copyLimit)
                                    : complete;
                            clipboard.setPrimaryClip(ClipData.newPlainText(
                                    "ElevenReader debug log", copyText));
                            Toast.makeText(activity, truncated
                                    ? "Recent log copied. Use Save full .txt for the complete log."
                                    : "Complete log history copied", Toast.LENGTH_LONG).show();
                        } catch (Throwable failure) {
                            Toast.makeText(activity, "Unable to copy full log: "
                                    + failure.getClass().getSimpleName(), Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNeutralButton("Save full .txt", (dialog, which) -> shareLog(activity))
                .setNegativeButton("Close", null)
                .show();
    }

    private static void confirmClearLog(Activity activity, Runnable onCleared) {
        new AlertDialog.Builder(activity)
                .setTitle("Clear diagnostic log?")
                .setMessage("This deletes the current log and all rotated log history. New logging will continue.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", (dialog, which) -> {
                    if (clearAllLogs()) {
                        if (onCleared != null) onCleared.run();
                        Toast.makeText(activity, "Diagnostic log cleared", Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(activity, "Unable to clear diagnostic log", Toast.LENGTH_LONG).show();
                    }
                }).show();
    }

    private static boolean clearAllLogs() {
        Thread capture = logcatThread;
        java.lang.Process process = logcatProcess;
        if (process != null) {
            try { process.destroy(); } catch (Throwable ignored) {}
        }
        if (capture != null && capture != Thread.currentThread()) {
            try {
                capture.join(1500L);
                if (capture.isAlive() && process != null) {
                    try { process.destroyForcibly(); } catch (Throwable ignored) {}
                    capture.join(1000L);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        boolean success = true;
        synchronized (LOCK) {
            if (logFile == null) return false;
            for (int i = 1; i <= MAX_LOG_BACKUPS; i++) {
                File backup = new File(logFile.getParentFile(), logFile.getName() + "." + i);
                if (backup.exists() && !backup.delete()) success = false;
            }
            try (FileOutputStream output = new FileOutputStream(logFile, false)) {
                output.write(("=== LOG CLEARED " + new Date() + " ===\n")
                        .getBytes(StandardCharsets.UTF_8));
                output.getFD().sync();
            } catch (Throwable failure) {
                Log.e(TAG, "Unable to clear diagnostic log", failure);
                success = false;
            }
        }
        logcatThread = null;
        startLogcatCapture();
        return success;
    }

    /** Read rotated history oldest-first and the current log under one append lock. */
    private static String readCompleteLogHistory() throws java.io.IOException {
        synchronized (LOCK) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            copyCompleteLogHistory(output);
            return output.toString("UTF-8");
        }
    }

    private static String readLogRange(long start, long end) {
        if (logFile == null || !logFile.isFile() || end <= start) return "";
        try (RandomAccessFile input = new RandomAccessFile(logFile, "r")) {
            long length = input.length();
            long safeStart = Math.max(0L, Math.min(start, length));
            long safeEnd = Math.max(safeStart, Math.min(end, length));
            input.seek(safeStart);
            byte[] bytes = new byte[(int) (safeEnd - safeStart)];
            input.readFully(bytes);
            String result = new String(bytes, StandardCharsets.UTF_8);
            if (safeStart > 0L) {
                int newline = result.indexOf('\n');
                if (newline >= 0 && newline + 1 < result.length()) result = result.substring(newline + 1);
            }
            return result;
        } catch (Throwable failure) {
            return "Unable to read log range: " + failure;
        }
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

            try (OutputStream output = resolver.openOutputStream(uri, "w")) {
                if (output == null) throw new IllegalStateException("Downloads provider returned no output stream.");
                synchronized (LOCK) {
                    copyCompleteLogHistory(output);
                    output.flush();
                }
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

    /** Copy rotated history oldest-first, followed by the current append-only log. */
    private static void copyCompleteLogHistory(OutputStream output) throws java.io.IOException {
        byte[] buffer = new byte[64 * 1024];
        for (int i = MAX_LOG_BACKUPS; i >= 1; i--) {
            File backup = new File(logFile.getParentFile(), logFile.getName() + "." + i);
            if (!backup.isFile()) continue;
            try (InputStream input = new FileInputStream(backup)) {
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
        }
        if (logFile != null && logFile.isFile()) {
            try (InputStream input = new FileInputStream(logFile)) {
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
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
                return "[Showing the last 256 KiB of " + length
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
                if (logFile.length() >= MAX_LOG_BYTES) {
                    for (int i = MAX_LOG_BACKUPS; i >= 1; i--) {
                        File destination = new File(logFile.getParentFile(), logFile.getName() + "." + i);
                        File source = i == 1 ? logFile
                                : new File(logFile.getParentFile(), logFile.getName() + "." + (i - 1));
                        if (i == MAX_LOG_BACKUPS && destination.exists()) destination.delete();
                        if (source.exists() && !source.renameTo(destination)) {
                            throw new java.io.IOException("Could not rotate persistent diagnostic log.");
                        }
                    }
                    try (FileOutputStream output = new FileOutputStream(logFile, false)) {
                        output.write(("=== CONTINUED LOG " + new Date() + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                        output.getFD().sync();
                    }
                }
                try (FileOutputStream output = new FileOutputStream(logFile, true)) {
                    output.write((value + "\n").getBytes(StandardCharsets.UTF_8));
                    output.flush();
                    output.getFD().sync();
                }
            } catch (Throwable failure) {
                Log.e(TAG, "Unable to append persistent diagnostic log", failure);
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
