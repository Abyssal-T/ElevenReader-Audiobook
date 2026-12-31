package app.elevenreader.extension;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Early startup diagnostics initialized from PairIP Application.attachBaseContext.
 * This deliberately does not rely on a ContentProvider manifest entry:
 * Morphe rootless patching retains the original app manifest.
 */
public final class CrashLogProvider {
    private static final String TAG = "ElevenReaderDiag";
    private static final Object LOCK = new Object();
    private static volatile boolean initialized;
    private static volatile File logFile;
    private static volatile Uri logUri;
    private static volatile android.content.ContentResolver resolver;
    private static volatile Thread.UncaughtExceptionHandler previousHandler;

    private CrashLogProvider() {}

    public static void initialize(Context context) {
        if (context == null || initialized) return;
        synchronized (LOCK) {
            if (initialized) return;
            try {
                Context app = context.getApplicationContext();
                if (app == null) app = context;
                resolver = app.getContentResolver();

                String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
                String name = "ElevenReader-" + stamp + "-pid" + Process.myPid() + ".log";

                if (Build.VERSION.SDK_INT >= 29 && resolver != null) {
                    try {
                        ContentValues values = new ContentValues();
                        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                        values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/log/");
                        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        logUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    } catch (Throwable mediaFailure) {
                        Log.e(TAG, "MediaStore log creation failed; using app storage", mediaFailure);
                    }
                }

                if (logUri == null) {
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
                }

                initialized = true;
                append("=== ElevenReader patch diagnostics started ===");
                append("time=" + new Date());
                append("android=" + Build.VERSION.RELEASE + " api=" + Build.VERSION.SDK_INT);
                append("device=" + Build.MANUFACTURER + " " + Build.MODEL);
                append("pid=" + Process.myPid());
                append("log_path=" + (logUri != null
                        ? "Download/log/" + name : logFile.getAbsolutePath()));
                installCrashHandler();
                dumpLogcat("startup");
                Log.i(TAG, "Diagnostic logger initialized: " + (logUri != null ? logUri : logFile));
            } catch (Throwable failure) {
                Log.e(TAG, "Diagnostic logger initialization failed", failure);
                // Keep initialization retryable if a later activity creation succeeds.
                initialized = false;
            }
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

    private static void append(String value) {
        synchronized (LOCK) {
            try {
                if (logUri != null && resolver != null) {
                    try (OutputStream output = resolver.openOutputStream(logUri, "wa")) {
                        if (output != null) {
                            output.write((value + "\n").getBytes("UTF-8"));
                            output.flush();
                        }
                    }
                } else if (logFile != null) {
                    try (FileOutputStream output = new FileOutputStream(logFile, true)) {
                        output.write((value + "\n").getBytes("UTF-8"));
                        output.flush();
                        output.getFD().sync();
                    }
                }
            } catch (Throwable failure) {
                Log.e(TAG, "Unable to append diagnostic log", failure);
            }
        }
    }

    private static void dumpLogcat(String reason) {
        Thread worker = new Thread(() -> dumpLogcatNow(reason), "ElevenReader-CrashLogcat");
        worker.setDaemon(true);
        worker.start();
    }

    // Synchronous crash-path capture prevents process death from racing the dump.
    private static void dumpLogcatNow(String reason) {
        java.lang.Process process = null;
        try {
            append("\n=== LOGCAT DUMP: " + reason + " ===");
            process = new ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "4000")
                    .redirectErrorStream(true).start();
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
