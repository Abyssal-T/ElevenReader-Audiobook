package app.elevenreader.extension;

import android.app.Activity;
import android.content.ContentValues;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.Toast;
import android.app.AlertDialog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Private, exporter-only diagnostic history, separate from the host app log. */
public final class ExportLogStore {
    private static volatile Context appContext;
    private static final Object LOCK = new Object();
    private static final String DIRECTORY = "elevenreader-export-logs";
    private static final String FILE_NAME = "audiobook-export.log";
    private static final long MAX_LOG_BYTES = 2L * 1024L * 1024L;

    private ExportLogStore() {}

    public static void initialize(Context context) {
        if (context != null) appContext = context.getApplicationContext();
    }

    public static void recordEvent(String event) {
        append("INFO", event, null);
    }

    public static void recordException(String event, Throwable failure) {
        append("ERROR", event, failure);
    }

    private static void append(String level, String event, Throwable failure) {
        Context context = appContext;
        if (context == null) return;
        synchronized (LOCK) {
            try {
                File directory = new File(context.getFilesDir(), DIRECTORY);
                if (!directory.isDirectory() && !directory.mkdirs()) return;
                File file = new File(directory, FILE_NAME);
                if (file.exists() && file.length() > MAX_LOG_BYTES) {
                    File rotated = new File(directory, FILE_NAME + ".1");
                    if (rotated.exists()) rotated.delete();
                    if (!file.renameTo(rotated)) file.delete();
                }
                String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                        .format(new Date());
                StringBuilder line = new StringBuilder(stamp).append(" [").append(level)
                        .append("] ").append(event == null ? "" : event).append('\n');
                if (failure != null) {
                    // Preserve wrapped playback/HTTP/decoder causes. The previous
                    // logger wrote only the outer IOException, hiding the actual
                    // stream error that caused a capture window to fail.
                    Throwable cause = failure;
                    int causeDepth = 0;
                    while (cause != null && causeDepth < 5 && line.length() < 12000) {
                        line.append(cause.getClass().getName()).append(": ")
                                .append(cause.getMessage() == null ? "" : cause.getMessage()).append('\n');
                        for (StackTraceElement frame : cause.getStackTrace()) {
                            line.append("    at ").append(frame).append('\n');
                            if (line.length() > 12000) {
                                line.append("    ... stack trace truncated ...\n");
                                break;
                            }
                        }
                        cause = cause.getCause();
                        if (cause != null) line.append("Caused by: ");
                        causeDepth++;
                    }
                    if (cause != null) line.append("    ... cause chain truncated ...\n");
                }
                try (FileOutputStream output = new FileOutputStream(file, true)) {
                    output.write(line.toString().getBytes(StandardCharsets.UTF_8));
                    output.flush();
                }
            } catch (Throwable ignored) {
                // Diagnostics must never interrupt audio capture or M4B assembly.
            }
        }
    }

    private static File logFile(Context context) {
        return new File(new File(context.getFilesDir(), DIRECTORY), FILE_NAME);
    }

    private static String readTail(File file, int maxChars) throws IOException {
        if (!file.isFile()) return "No audiobook export log has been recorded yet.";
        try (FileInputStream input = new FileInputStream(file)) {
            long length = file.length();
            long skip = Math.max(0L, length - maxChars * 4L);
            while (skip > 0) {
                long moved = input.skip(skip);
                if (moved <= 0) break;
                skip -= moved;
            }
            byte[] bytes = new byte[(int) Math.min(Integer.MAX_VALUE, Math.max(0L, length - Math.max(0L, length - maxChars * 4L)))];
            int count = input.read(bytes);
            if (count <= 0) return "";
            String text = new String(bytes, 0, count, StandardCharsets.UTF_8);
            return text.length() > maxChars ? text.substring(text.length() - maxChars) : text;
        }
    }

    public static void showLogDialog(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        initialize(activity);
        File file = logFile(activity);
        String preview;
        try {
            preview = readTail(file, 16000);
        } catch (Throwable failure) {
            preview = "Could not read exporter log: " + failure.getMessage();
        }
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        android.widget.TextView text = new android.widget.TextView(activity);
        int pad = (int) (12 * activity.getResources().getDisplayMetrics().density);
        text.setPadding(pad, pad, pad, pad);
        text.setTextSize(11f);
        text.setTextIsSelectable(true);
        text.setText(preview);
        scroll.addView(text);
        final String previewText = preview;
        final Activity hostActivity = activity;
        new AlertDialog.Builder(activity)
                .setTitle("Audiobook export log")
                .setView(scroll)
                .setPositiveButton("Copy recent", (dialog, which) -> {
                    try {
                        ClipboardManager clipboard = (ClipboardManager) hostActivity.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText(
                                "Audiobook export log", previewText));
                        Toast.makeText(hostActivity, "Recent export log copied", Toast.LENGTH_SHORT).show();
                    } catch (Throwable failure) {
                        Toast.makeText(hostActivity, "Could not copy export log", Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton("Save full .txt", (dialog, which) -> saveFullLog(activity))
                .setNegativeButton("Close", null)
                .show();
    }

    private static void saveFullLog(Activity activity) {
        File source = logFile(activity);
        if (!source.isFile()) {
            Toast.makeText(activity, "No audiobook export log exists yet", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Downloads.DISPLAY_NAME, "audiobook-export-log.txt");
            values.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
            values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ElevenReader");
            values.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = activity.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("Could not create Downloads log file.");
            try (java.io.OutputStream output = activity.getContentResolver().openOutputStream(uri, "w")) {
                if (output == null) throw new IOException("Could not open Downloads log file.");
                byte[] buffer = new byte[32768];
                File rotated = new File(source.getParentFile(), FILE_NAME + ".1");
                if (rotated.isFile()) {
                    try (FileInputStream input = new FileInputStream(rotated)) {
                        int count;
                        while ((count = input.read(buffer)) >= 0) if (count > 0) output.write(buffer, 0, count);
                    }
                }
                try (FileInputStream input = new FileInputStream(source)) {
                    int count;
                    while ((count = input.read(buffer)) >= 0) if (count > 0) output.write(buffer, 0, count);
                }
                output.flush();
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Downloads.IS_PENDING, 0);
            activity.getContentResolver().update(uri, ready, null, null);
            Toast.makeText(activity, "Saved audiobook-export-log.txt to Downloads", Toast.LENGTH_LONG).show();
        } catch (Throwable failure) {
            Toast.makeText(activity, "Could not save export log: " + failure.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
}
