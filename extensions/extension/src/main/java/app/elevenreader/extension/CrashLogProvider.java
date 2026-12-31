package app.elevenreader.extension;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;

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

/** Captures launch-time diagnostics before ElevenReader's Activity starts. */
public final class CrashLogProvider extends ContentProvider {
    private static final Object LOCK = new Object();
    private static volatile File logFile;
    private static volatile Uri logUri;
    private static volatile android.content.ContentResolver resolver;
    private static volatile Thread.UncaughtExceptionHandler previousHandler;

    @Override
    public boolean onCreate() {
        try {
            if (getContext() != null) resolver = getContext().getContentResolver();
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
            String name = "ElevenReader-" + stamp + "-pid" + Process.myPid() + ".log";
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/log/");
                values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                logUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            } else {
                File directory = getContext() == null ? null : getContext().getExternalFilesDir("log");
                if (directory != null && (directory.isDirectory() || directory.mkdirs())) {
                    logFile = new File(directory, name);
                }
            }

            if (logUri != null || logFile != null) {
                append("=== ElevenReader patch diagnostics started ===");
                append("time=" + new Date());
                append("android=" + Build.VERSION.RELEASE + " api=" + Build.VERSION.SDK_INT);
                append("device=" + Build.MANUFACTURER + " " + Build.MODEL);
                append("pid=" + Process.myPid());
                append("log_path=" + (logUri != null
                        ? "/storage/emulated/0/Download/log/" + name
                        : logFile.getAbsolutePath()));
                installCrashHandler();
                dumpLogcat("startup");
            } else {
                android.util.Log.e("ElevenReaderDiag", "Unable to create public Download/log diagnostic file");
            }
        } catch (Throwable failure) {
            android.util.Log.e("ElevenReaderDiag", "Diagnostic logger initialization failed", failure);
        }
        return true;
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
                dumpLogcatNow("uncaught-exception");
            } catch (Throwable ignored) {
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
                android.util.Log.e("ElevenReaderDiag", "Unable to append diagnostic log", failure);
            }
        }
    }

    private static void dumpLogcat(String reason) {
        Thread worker = new Thread(() -> dumpLogcatNow(reason), "ElevenReader-CrashLogcat");
        worker.setDaemon(true);
        worker.start();
    }

    // Crash-path capture is synchronous so Android cannot kill the process
    // before the logcat worker has finished writing the exception context.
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

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
