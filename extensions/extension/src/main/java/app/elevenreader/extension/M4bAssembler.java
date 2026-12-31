package app.elevenreader.extension;

import android.content.Context;
import android.os.StatFs;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import com.arthenica.ffmpegkit.FFmpegKit;
import com.arthenica.ffmpegkit.FFprobeKit;
import com.arthenica.ffmpegkit.ReturnCode;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * On-device M4B assembler for verified chapter files captured from ElevenReader's
 * normal playback streaming service. Audio remains in the app-private checkpoint
 * directory until the finished M4B has been verified and copied to Downloads.
 */
public final class M4bAssembler {
    public interface StageListener {
        void onStage(String stage);
        default void onProgress(int percent) {}
    }
    public interface CancelSignal { boolean isCancelled(); }

    private static final int COPY_BUFFER = 1024 * 1024;
    private static final long MAX_MANIFEST_BYTES = 8L * 1024L * 1024L;
    private static final long MAX_COVER_BYTES = 32L * 1024L * 1024L;

    private M4bAssembler() {}

    public static File assemble(Context context, File chapterDirectory, File output,
                                StageListener listener) throws IOException {
        return assemble(context, chapterDirectory, output, listener, () -> false);
    }

    public static File assemble(Context context, File chapterDirectory, File output,
                                StageListener listener, CancelSignal cancelSignal) throws IOException {
        if (context == null || chapterDirectory == null || output == null
                || !chapterDirectory.isDirectory()) {
            throw new IllegalArgumentException("A completed chapter checkpoint directory and output path are required.");
        }
        File parent = output.getAbsoluteFile().getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IOException("Could not create the M4B output directory.");
        }
        File work = new File(context.getCacheDir(), "elevenreader-m4b-" + System.nanoTime());
        if (!work.mkdirs()) throw new IOException("Could not create temporary M4B workspace.");
        File temporaryOutput = new File(parent, output.getName() + ".partial.m4b");
        try {
            notify(listener, "Verifying saved chapter audio…");
            Properties manifest = readManifest(chapterDirectory);
            int total = parseInt(manifest, "totalChapters");
            int completed = parseInt(manifest, "completedCount");
            if (!"3".equals(manifest.getProperty("schema")) || total < 1 || total > 100000
                    || completed != total) {
                throw new IOException("The chapter checkpoints are incomplete or use an unsupported manifest.");
            }

            File root = chapterDirectory.getCanonicalFile();
            List<ChapterFile> chapters = new ArrayList<>(total);
            long totalDurationMs = 0;
            for (int i = 0; i < total; i++) {
                checkCancelled(cancelSignal);
                String[] fields = manifest.getProperty("completed." + i, "").split("\\|", 7);
                if (fields.length != 7) throw new IOException("Chapter " + (i + 1) + " is missing from the export manifest.");
                int index = parseInt(fields[0]);
                String name = fields[1];
                requireFlatName(name);
                long bytes = parseLong(fields[2]);
                int chunks = parseInt(fields[3]);
                String hash = fields[4].toLowerCase(Locale.ROOT);
                String title = decode(fields[5]);
                if (title.trim().isEmpty()) title = "Chapter " + (i + 1);
                long durationMs = parseLong(fields[6]);
                if (index != i || bytes <= 0 || chunks <= 0 || durationMs <= 0
                        || !hash.matches("[0-9a-f]{64}")) {
                    throw new IOException("Chapter " + (i + 1) + " has invalid checkpoint metadata.");
                }
                File audio = new File(root, name).getCanonicalFile();
                if (!audio.toPath().startsWith(root.toPath()) || !audio.isFile()
                        || audio.length() != bytes || !hash.equals(sha256(audio))) {
                    throw new IOException("Chapter " + (i + 1) + " failed file or SHA-256 verification.");
                }
                totalDurationMs = Math.addExact(totalDurationMs, durationMs);
                chapters.add(new ChapterFile(index, audio, title, durationMs));
            }

            File cover = findCover(root, work);
            File concat = new File(work, "chapters.concat");
            try (FileOutputStream stream = new FileOutputStream(concat)) {
                for (ChapterFile chapter : chapters) {
                    String line = "file '" + chapter.audio.getAbsolutePath().replace("'", "'\\''") + "'\n";
                    stream.write(line.getBytes(StandardCharsets.UTF_8));
                }
                stream.getFD().sync();
            }

            String title = metadata(manifest, "bookTitle");
            if (title.isEmpty()) title = "ElevenReader Audiobook";
            String author = metadata(manifest, "bookAuthor");
            String narrator = metadata(manifest, "bookNarrator");
            String language = normalizeLanguage(metadata(manifest, "bookLanguage"));
            String genre = metadata(manifest, "bookGenre");
            String date = metadata(manifest, "bookPublicationDate");
            String description = metadata(manifest, "bookDescription");

            File ffmetadata = new File(work, "chapters.ffmeta");
            writeMetadata(ffmetadata, chapters, title, author, narrator, genre, date, description);
            if (temporaryOutput.exists() && !temporaryOutput.delete()) {
                throw new IOException("Could not clear an earlier partial M4B.");
            }

            checkCancelled(cancelSignal);
            requireStorageSpace(output.getParentFile(), totalDurationMs);
            notify(listener, "Assembling M4B on this device…");
            if (listener != null) listener.onProgress(0);
            StringBuilder command = new StringBuilder();
            command.append("-nostdin -hide_banner -loglevel error -y -f concat -safe 0 -i ")
                    .append(quote(concat.getAbsolutePath()))
                    .append(" -i ").append(quote(ffmetadata.getAbsolutePath()));
            if (cover != null) command.append(" -i ").append(quote(cover.getAbsolutePath()));
            command.append(" -map 0:a:0");
            if (cover != null) {
                command.append(" -map 2:v:0 -c:v copy -disposition:v:0 attached_pic")
                        .append(" -metadata:s:v:0 title=Cover -metadata:s:v:0 comment=Cover_front");
            }
            int encoderThreads = chooseEncoderThreads(context);
            CrashLogProvider.recordEvent("m4b_encoder_threads=" + encoderThreads
                    + " availableProcessors=" + Runtime.getRuntime().availableProcessors());
            command.append(" -map_metadata 1 -map_chapters 1 -c:a aac -profile:a aac_low")
                    .append(" -threads ").append(encoderThreads)
                    .append(" -filter_threads ").append(Math.max(1, Math.min(4, encoderThreads)))
                    .append(" -b:a 128k");
            if (!language.isEmpty()) command.append(" -metadata:s:a:0 ").append(quote("language=" + language));
            // Avoid FFmpeg's second full-file faststart rewrite for very large books.
            double estimatedBytes = (totalDurationMs / 1000d) * (128000d / 8d);
            if (estimatedBytes < 3d * 1024d * 1024d * 1024d) command.append(" -movflags +faststart");
            command.append(" -f ipod ").append(quote(temporaryOutput.getAbsolutePath()));

            com.arthenica.ffmpegkit.FFmpegSession session =
                    executeFfmpeg(command.toString(), totalDurationMs, listener, cancelSignal);
            if (!ReturnCode.isSuccess(session.getReturnCode())) {
                String detail = session.getFailStackTrace();
                throw new IOException("FFmpeg could not assemble the M4B."
                        + (detail == null || detail.trim().isEmpty() ? "" : " " + detail));
            }
            if (!temporaryOutput.isFile() || temporaryOutput.length() <= 0) {
                throw new IOException("FFmpeg completed without producing an M4B file.");
            }

            checkCancelled(cancelSignal);
            notify(listener, "Verifying M4B audio and chapter navigation…");
            String probeCommand = "-v error -show_entries format=duration:stream=codec_name:stream_disposition=attached_pic:chapter=id,start_time,end_time:chapter_tags=title -of json "
                    + quote(temporaryOutput.getAbsolutePath());
            com.arthenica.ffmpegkit.FFprobeSession probe = FFprobeKit.execute(probeCommand);
            if (!ReturnCode.isSuccess(probe.getReturnCode())) {
                throw new IOException("FFprobe could not verify the finished M4B.");
            }
            JSONObject report = new JSONObject(probe.getOutput());
            JSONArray streams = report.optJSONArray("streams");
            JSONArray outputChapters = report.optJSONArray("chapters");
            double formatDuration = report.optJSONObject("format") == null
                    ? 0d : report.getJSONObject("format").optDouble("duration", 0d);
            if (streams == null || streams.length() == 0
                    || !"aac".equalsIgnoreCase(streams.getJSONObject(0).optString("codec_name"))
                    || outputChapters == null || outputChapters.length() != total
                    || formatDuration <= 0d) {
                throw new IOException("The finished file failed AAC audio, duration, or chapter-count validation.");
            }
            double previousEnd = 0d;
            for (int i = 0; i < outputChapters.length(); i++) {
                JSONObject chapter = outputChapters.getJSONObject(i);
                double start = chapter.optDouble("start_time", -1d);
                double end = chapter.optDouble("end_time", -1d);
                JSONObject tags = chapter.optJSONObject("tags");
                String chapterTitle = tags == null ? "" : tags.optString("title", "");
                if (start < 0d || end <= start || start < previousEnd - 0.1d
                        || chapterTitle.trim().isEmpty()) {
                    throw new IOException("Chapter navigation validation failed at chapter " + (i + 1) + ".");
                }
                previousEnd = end;
            }
            if (previousEnd > formatDuration + 0.5d) {
                throw new IOException("Chapter navigation extends beyond the finished audiobook duration.");
            }
            if (cover != null) {
                boolean attachedCoverFound = false;
                for (int i = 0; i < streams.length(); i++) {
                    JSONObject candidate = streams.getJSONObject(i);
                    JSONObject disposition = candidate.optJSONObject("disposition");
                    if ("mjpeg".equalsIgnoreCase(candidate.optString("codec_name"))
                            && disposition != null && disposition.optInt("attached_pic", 0) == 1) {
                        attachedCoverFound = true;
                        break;
                    }
                }
                if (!attachedCoverFound) {
                    throw new IOException("The finished M4B cover art failed validation.");
                }
            }

            checkCancelled(cancelSignal);
            try {
                Files.move(temporaryOutput.toPath(), output.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporaryOutput.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            if (listener != null) listener.onProgress(100);
            notify(listener, "M4B complete and verified.");
            return output;
        } catch (org.json.JSONException failure) {
            throw new IOException("Could not read FFprobe's M4B validation report.", failure);
        } catch (ArithmeticException failure) {
            throw new IOException("The total audiobook duration exceeds the supported range.", failure);
        } finally {
            temporaryOutput.delete();
            deleteRecursively(work);
        }
    }

    /**
     * Use the phone's available CPU cores without blindly exhausting memory or
     * continuing at full speed under severe thermal pressure. AAC audio encoding
     * is CPU-bound; GPU video acceleration does not accelerate this audio-only job.
     */
    /**
     * Reserve enough room for the temporary faststart rewrite and the second
     * copy into Downloads. Chapter checkpoints are retained if storage is low.
     */
    private static void requireStorageSpace(File outputDirectory, long durationMs) throws IOException {
        if (outputDirectory == null || !outputDirectory.isDirectory()) {
            throw new IOException("The private audiobook output directory is unavailable.");
        }
        double estimatedOutput = (durationMs / 1000d) * (128000d / 8d) * 1.15d
                + 32d * 1024d * 1024d;
        if (!Double.isFinite(estimatedOutput) || estimatedOutput <= 0d
                || estimatedOutput > (Long.MAX_VALUE - 128d * 1024d * 1024d) / 3d) {
            throw new IOException("The estimated M4B size exceeds the supported storage range.");
        }
        long outputBytes = (long) Math.ceil(estimatedOutput);
        long copies = outputBytes < 3L * 1024L * 1024L * 1024L ? 3L : 2L;
        long requiredBytes;
        try {
            requiredBytes = Math.addExact(Math.multiplyExact(outputBytes, copies),
                    128L * 1024L * 1024L);
        } catch (ArithmeticException overflow) {
            throw new IOException("The estimated M4B storage requirement exceeds the supported range.", overflow);
        }
        long availableBytes = new StatFs(outputDirectory.getAbsolutePath()).getAvailableBytes();
        if (availableBytes < requiredBytes) {
            throw new IOException(String.format(Locale.ROOT,
                    "Not enough free storage to assemble and publish this audiobook. Need about %.2f GB free; currently available %.2f GB. Free storage and resume the export.",
                    requiredBytes / (1024d * 1024d * 1024d),
                    availableBytes / (1024d * 1024d * 1024d)));
        }
    }

    private static int chooseEncoderThreads(Context context) {
        int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
        int threads = Math.max(1, Math.min(8, cores));
        try {
            android.app.ActivityManager manager =
                    (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager != null) {
                android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
                manager.getMemoryInfo(memory);
                if (memory.availMem < 512L * 1024L * 1024L) threads = Math.min(threads, 2);
                else if (memory.availMem < 1024L * 1024L * 1024L) threads = Math.min(threads, 4);
            }
        } catch (Throwable ignored) {
            // Retain the CPU-derived thread count if memory telemetry is unavailable.
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                android.os.PowerManager power =
                        (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
                if (power != null) {
                    int thermal = power.getCurrentThermalStatus();
                    if (thermal >= android.os.PowerManager.THERMAL_STATUS_SEVERE) threads = 1;
                    else if (thermal >= android.os.PowerManager.THERMAL_STATUS_MODERATE) {
                        threads = Math.min(threads, 2);
                    }
                }
            } catch (Throwable ignored) {
                // Thermal status is advisory and may be unavailable on vendor builds.
            }
        }
        return threads;
    }

    private static com.arthenica.ffmpegkit.FFmpegSession executeFfmpeg(
            String command, long totalDurationMs, StageListener listener, CancelSignal cancelSignal)
            throws IOException {
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<com.arthenica.ffmpegkit.FFmpegSession> result = new AtomicReference<>();
        com.arthenica.ffmpegkit.FFmpegSession running = FFmpegKit.executeAsync(
                command,
                session -> {
                    result.set(session);
                    completed.countDown();
                },
                null,
                statistics -> {
                    if (listener != null && totalDurationMs > 0) {
                        double ratio = statistics.getTime() / (double) totalDurationMs;
                        int percent = (int) Math.max(0, Math.min(99, ratio * 100d));
                        listener.onProgress(percent);
                    }
                });
        boolean cancelSent = false;
        try {
            while (!completed.await(250, TimeUnit.MILLISECONDS)) {
                if (!cancelSent && isCancelled(cancelSignal)) {
                    FFmpegKit.cancel(running.getSessionId());
                    cancelSent = true;
                }
            }
        } catch (InterruptedException interrupted) {
            FFmpegKit.cancel(running.getSessionId());
            Thread.currentThread().interrupt();
            throw new IOException("M4B assembly was interrupted.", interrupted);
        }
        if (isCancelled(cancelSignal)) throw new IOException("Export cancelled.");
        com.arthenica.ffmpegkit.FFmpegSession session = result.get();
        if (session == null) throw new IOException("FFmpeg ended without returning a session.");
        return session;
    }

    private static boolean isCancelled(CancelSignal signal) {
        return signal != null && signal.isCancelled();
    }

    private static void checkCancelled(CancelSignal signal) throws IOException {
        if (isCancelled(signal)) throw new IOException("Export cancelled.");
    }

    private static Properties readManifest(File directory) throws IOException {
        File file = new File(directory, "export-manifest.properties");
        if (!file.isFile() || file.length() <= 0 || file.length() > MAX_MANIFEST_BYTES) {
            throw new IOException("The chapter checkpoint manifest is missing or invalid.");
        }
        Properties properties = new Properties();
        try (FileInputStream input = new FileInputStream(file)) { properties.load(input); }
        return properties;
    }

    private static File findCover(File directory, File work) {
        File jpg = new File(directory, "cover.jpg");
        if (jpg.isFile() && jpg.length() > 0 && jpg.length() <= MAX_COVER_BYTES) return jpg;

        File png = new File(directory, "cover.png");
        if (!png.isFile() || png.length() <= 0 || png.length() > MAX_COVER_BYTES) return null;
        Bitmap bitmap = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(png.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            bitmap = BitmapFactory.decodeFile(png.getAbsolutePath(), options);
            if (bitmap == null) return null;
            File converted = new File(work, "cover.jpg");
            try (FileOutputStream output = new FileOutputStream(converted)) {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)) return null;
                output.flush();
                output.getFD().sync();
            }
            return converted.isFile() && converted.length() > 0 ? converted : null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
        }
    }

    private static void writeMetadata(File file, List<ChapterFile> chapters,
                                      String title, String author, String narrator,
                                      String genre, String date, String description) throws IOException {
        StringBuilder text = new StringBuilder(";FFMETADATA1\n");
        addTag(text, "title", title);
        addTag(text, "artist", author);
        addTag(text, "album", title);
        addTag(text, "performer", narrator);
        addTag(text, "genre", genre);
        addTag(text, "date", date);
        addTag(text, "comment", description);
        long cursor = 0;
        for (ChapterFile chapter : chapters) {
            long end = Math.addExact(cursor, chapter.durationMs);
            text.append("[CHAPTER]\nTIMEBASE=1/1000\nSTART=").append(cursor)
                    .append("\nEND=").append(end).append("\ntitle=")
                    .append(escapeMetadata(chapter.title)).append('\n');
            cursor = end;
        }
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(text.toString().getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        }
    }

    private static void addTag(StringBuilder output, String key, String value) {
        if (value != null && !value.trim().isEmpty()) {
            output.append(key).append('=').append(escapeMetadata(value.trim())).append('\n');
        }
    }

    private static String escapeMetadata(String value) {
        return value.replace("\\", "\\\\").replace("=", "\\=")
                .replace(";", "\\;").replace("#", "\\#")
                .replace("\r", "").replace("\n", "\\n");
    }

    private static String metadata(Properties properties, String key) throws IOException {
        String value = properties.getProperty(key, "");
        return value.isEmpty() ? "" : decode(value);
    }

    private static String normalizeLanguage(String value) {
        if (value == null) return "";
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if (normalized.matches("[a-z]{3}")) return normalized;
        if (normalized.startsWith("en")) return "eng";
        if (normalized.startsWith("es")) return "spa";
        if (normalized.startsWith("fr")) return "fra";
        if (normalized.startsWith("de")) return "deu";
        if (normalized.startsWith("it")) return "ita";
        if (normalized.startsWith("pt")) return "por";
        if (normalized.startsWith("ja")) return "jpn";
        if (normalized.startsWith("ko")) return "kor";
        if (normalized.startsWith("zh")) return "zho";
        return "";
    }

    private static String decode(String value) throws IOException {
        try { return new String(Base64.decode(value, Base64.DEFAULT), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException failure) { throw new IOException("Invalid encoded chapter metadata.", failure); }
    }

    private static int parseInt(Properties properties, String key) throws IOException {
        return parseInt(properties.getProperty(key, ""));
    }

    private static int parseInt(String value) throws IOException {
        try { return Integer.parseInt(value); }
        catch (NumberFormatException failure) { throw new IOException("Invalid integer in export manifest.", failure); }
    }

    private static long parseLong(String value) throws IOException {
        try { return Long.parseLong(value); }
        catch (NumberFormatException failure) { throw new IOException("Invalid number in export manifest.", failure); }
    }

    private static void requireFlatName(String name) throws IOException {
        if (name == null || name.trim().isEmpty() || !new File(name).getName().equals(name)
                || name.contains("/") || name.contains("\\") || name.equals(".") || name.equals("..")) {
            throw new IOException("Unsafe chapter filename in export manifest.");
        }
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static MessageDigest sha256Digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private static String sha256(File file) throws IOException {
        MessageDigest digest = sha256Digest();
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[COPY_BUFFER];
            int read;
            while ((read = input.read(buffer)) != -1) digest.update(buffer, 0, read);
        }
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest.digest()) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }

    private static void notify(StageListener listener, String stage) {
        if (listener != null) listener.onStage(stage);
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static final class ChapterFile {
        final int index;
        final File audio;
        final String title;
        final long durationMs;
        ChapterFile(int index, File audio, String title, long durationMs) {
            this.index = index;
            this.audio = audio;
            this.title = title;
            this.durationMs = durationMs;
        }
    }
}
