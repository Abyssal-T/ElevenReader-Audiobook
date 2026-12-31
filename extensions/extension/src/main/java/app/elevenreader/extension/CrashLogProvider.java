package app.elevenreader.extension;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Captures launch-time diagnostics before ElevenReader's Activity starts.
 * Logs are written to /storage/emulated/0/log when Android all-files access
 * is granted; otherwise a private fallback is used without interrupting launch.
 */
public final class CrashLogProvider extends ContentProvider {
    private static final Object LOCK = new Object();
    private static volatile File logFile;
    private static volatile Thread.UncaughtExceptionHandler previousHandler;

    @Override
    public boolean onCreate() {
        try {
            File directory = getLogDirectory();
            if (directory != null && (directory.isDirectory() || directory.mkdirs())) {
                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                logFile = new File(directory, "ElevenReader-" + stamp + "-pid" + Process.myPid() + ".log");
                append("=== ElevenReader patch diagnostics started ===");
                append("time=" + new Date());
                append("android=" + Build.VERSION.RELEASE + " api=" + Build.VERSION.SDK_INT);
                append("device=" + Build.MANUFACTURER + " " + Build.MODEL);
                append("pid=" + Process.myPid());
                append("log_path=" + logFile.getAbsolutePath());
                append("external_storage_manager=" + hasAllFilesAccess());
                installCrashHandler();
                dumpLogcat("startup");
            }
        } catch (Throwable ignored) {
            // Diagnostics must never prevent the host application from launching.
        }
        return true;
    }

    private File getLogDirectory() {
        if (hasAllFilesAccess()) {
            File publicDirectory = new File(Environment.getExternalStorageDirectory(), "log");
            if (publicDirectory.isDirectory() || publicDirectory.mkdirs()) return publicDirectory;
        }
        File external = getContext() == null ? null : getContext().getExternalFilesDir("log");
        if (external != null && (external.isDirectory() || external.mkdirs())) return external;
        File internal = getContext() == null ? null : new File(getContext().getFilesDir(), "log");
        if (internal != null && (internal.isDirectory() || internal.mkdirs())) return internal;
        return null;
    }

    private boolean hasAllFilesAccess() {
        return Build.VERSION.SDK_INT < 30 || (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager());
    }

    private void installCrashHandler() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
            try {
                append("=== UNCAUGHT EXCEPTION ===");
                append("thread=" + thread.getName());
                StringWriter trace = new StringWriter();
                failure.printStackTrace(new PrintWriter(trace));
                append(trace.toString());
                dumpLogcat("uncaught-exception");
            } catch (Throwable ignored) {
            } finally {
                Thread.UncaughtExceptionHandler previous = previousHandler;
                if (previous != null) previous.uncaughtException(thread, failure);
                else Process.killProcess(Process.myPid());
            }
        });
    }

    private static void append(String value) {
        File target = logFile;
        if (target == null) return;
        synchronized (LOCK) {
            try (FileOutputStream output = new FileOutputStream(target, true)) {
                output.write((value + "\n").getBytes("UTF-8"));
                output.flush();
                output.getFD().sync();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void dumpLogcat(String reason) {
        Thread worker = new Thread(() -> {
            java.lang.Process process = null;
            try {
                append("\n=== LOGCAT DUMP: " + reason + " ===");
                process = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "4000").redirectErrorStream(true).start();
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
        }, "ElevenReader-CrashLogcat");
        worker.setDaemon(true);
        worker.start();
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
