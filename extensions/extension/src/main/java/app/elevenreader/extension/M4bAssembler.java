package app.elevenreader.extension;

import android.content.Context;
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
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * On-device M4B assembler for the verified chapter archive produced by the
 * native ElevenReader offline TTS exporter. It never requests audio or opens
 * DRM/HLS media. FFmpeg runs only on files already exported by the app.
 */
public final class M4bAssembler {
    public interface StageListener { void onStage(String stage); }

    private static final int COPY_BUFFER = 1024 * 1024;
    private static final long MAX_MANIFEST_BYTES = 8L * 1024L * 1024L;
    private static final long MAX_COVER_BYTES = 32L * 1024L * 1024L;

    private M4bAssembler() {}

    public static File assemble(Context context, File archive, File output,
                                StageListener listener) throws IOException {
        if (context == null || archive == null || output == null || !archive.isFile()) {
            throw new IllegalArgumentException("A completed chapter archive and output path are required.");
        }
        File parent = output.getAbsoluteFile().getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IOException("Could not create the M4B output directory.");
        }
        File work = new File(context.getCacheDir(), "elevenreader-m4b-" + System.nanoTime());
        if (!work.mkdirs()) throw new IOException("Could not create temporary M4B workspace.");
        File temporaryOutput = new File(parent, output.getName() + ".partial.m4b");
        try {
            notify(listener, "Reading and verifying chapter archive…");
            Properties manifest = readManifest(archive);
            int total = parseInt(manifest, "totalChapters");
            int completed = parseInt(manifest, "completedCount");
            if (!"2".equals(manifest.getProperty("schema")) || total < 1 || total > 100000
                    || completed != total) {
                throw new IOException("The chapter archive is incomplete or uses an unsupported manifest.");
            }

            List<ChapterFile> chapters = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                String[] fields = manifest.getProperty("completed." + i, "").split("\\|", 6);
                if (fields.length != 6) throw new IOException("Chapter " + (i + 1) + " is missing from the export manifest.");
                int index = parseInt(fields[0]);
                long bytes = parseLong(fields[2]);
                int chunks = parseInt(fields[3]);
                String hash = fields[4].toLowerCase(Locale.ROOT);
                String name = fields[1];
                requireFlatName(name);
                if (index != i || bytes <= 0 || chunks <= 0 || !hash.matches("[0-9a-f]{64}")) {
                    throw new IOException("Chapter " + (i + 1) + " has invalid checkpoint metadata.");
                }
                String title = decode(fields[5]);
                chapters.add(new ChapterFile(index, name, title, bytes, hash));
            }

            List<Long> durations = new ArrayList<>(total);
            List<File> audioFiles = new ArrayList<>(total);
            try (ZipFile zip = new ZipFile(archive)) {
                for (ChapterFile chapter : chapters) {
                    ZipEntry entry = zip.getEntry(chapter.archiveName);
                    if (entry == null || entry.isDirectory()) throw new IOException("Missing audio for chapter " + (chapter.index + 1) + ".");
                    File extracted = new File(work, String.format(Locale.ROOT, "chapter-%06d.mp3", chapter.index));
                    MessageDigest digest = sha256Digest();
                    long written = copyAndHash(zip, entry, extracted, digest, chapter.bytes);
                    String actualHash = hex(digest.digest());
                    if (written != chapter.bytes || !actualHash.equals(chapter.sha256)) {
                        throw new IOException("Chapter " + (chapter.index + 1) + " failed size or SHA-256 verification.");
                    }
                    long duration = mp3DurationMs(extracted);
                    if (duration <= 0) throw new IOException("Could not determine the duration of chapter " + (chapter.index + 1) + ".");
                    durations.add(duration);
                    audioFiles.add(extracted);
                }
            }

            File cover = extractCover(archive, work);
            File concat = new File(work, "chapters.concat");
            try (FileOutputStream stream = new FileOutputStream(concat)) {
                for (File chapter : audioFiles) {
                    String line = "file '" + chapter.getAbsolutePath().replace("'", "'\\''") + "'\n";
                    stream.write(line.getBytes(StandardCharsets.UTF_8));
                }
                stream.getFD().sync();
            }

            String title = metadata(manifest, "bookTitle");
            if (title.isEmpty()) title = "ElevenReader Audiobook";
            String author = metadata(manifest, "bookAuthor");
            String narrator = metadata(manifest, "bookNarrator");
            String language = metadata(manifest, "bookLanguage");
            String genre = metadata(manifest, "bookGenre");
            String date = metadata(manifest, "bookPublicationDate");
            String description = metadata(manifest, "bookDescription");

            File ffmetadata = new File(work, "chapters.ffmeta");
            writeMetadata(ffmetadata, chapters, durations, title, author, narrator, language, genre, date, description);
            if (temporaryOutput.exists() && !temporaryOutput.delete()) throw new IOException("Could not clear an earlier partial M4B.");

            notify(listener, "Assembling M4B on this device…");
            StringBuilder command = new StringBuilder();
            command.append("-nostdin -hide_banner -loglevel error -y -f concat -safe 0 -i ")
                    .append(quote(concat.getAbsolutePath()))
                    .append(" -i ").append(quote(ffmetadata.getAbsolutePath()));
            if (cover != null) command.append(" -i ").append(quote(cover.getAbsolutePath()));
            command.append(" -map 0:a:0");
            if (cover != null) {
                command.append(" -map 2:v:0 -c:v mjpeg -frames:v 1 -disposition:v:0 attached_pic")
                        .append(" -metadata:s:v:0 title=Cover -metadata:s:v:0 comment=Cover_front");
            }
            command.append(" -map_metadata 1 -map_chapters 1 -c:a aac -profile:a aac_low")
                    .append(" -b:a 96k -ac 1 -ar 24000 -movflags +faststart -f ipod ")
                    .append(quote(temporaryOutput.getAbsolutePath()));

            com.arthenica.ffmpegkit.FFmpegSession session = FFmpegKit.execute(command.toString());
            if (!ReturnCode.isSuccess(session.getReturnCode())) {
                String detail = session.getFailStackTrace();
                throw new IOException("FFmpeg could not assemble the M4B."
                        + (detail == null || detail.trim().isEmpty() ? "" : " " + detail));
            }
            if (!temporaryOutput.isFile() || temporaryOutput.length() <= 0) {
                throw new IOException("FFmpeg completed without producing an M4B file.");
            }

            notify(listener, "Verifying M4B audio and chapter navigation…");
            String probeCommand = "-v error -show_entries format=duration:stream=codec_name:chapter=id -of json "
                    + quote(temporaryOutput.getAbsolutePath());
            com.arthenica.ffmpegkit.FFprobeSession probe = FFprobeKit.execute(probeCommand);
            if (!ReturnCode.isSuccess(probe.getReturnCode())) {
                throw new IOException("FFprobe could not verify the finished M4B.");
            }
            JSONObject report = new JSONObject(probe.getOutput());
            JSONArray streams = report.optJSONArray("streams");
            JSONArray outputChapters = report.optJSONArray("chapters");
            if (streams == null || streams.length() == 0
                    || !"aac".equalsIgnoreCase(streams.getJSONObject(0).optString("codec_name"))
                    || outputChapters == null || outputChapters.length() != total
                    || report.optJSONObject("format") == null
                    || report.getJSONObject("format").optDouble("duration", 0d) <= 0d) {
                throw new IOException("The finished file failed AAC audio, duration, or chapter-count validation.");
            }

            try {
                Files.move(temporaryOutput.toPath(), output.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporaryOutput.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            notify(listener, "M4B complete and verified.");
            return output;
        } catch (org.json.JSONException failure) {
            throw new IOException("Could not read FFprobe's M4B validation report.", failure);
        } finally {
            temporaryOutput.delete();
            deleteRecursively(work);
        }
    }

    private static Properties readManifest(File archive) throws IOException {
        try (ZipFile zip = new ZipFile(archive)) {
            ZipEntry entry = zip.getEntry("export-manifest.properties");
            if (entry == null || entry.getSize() < 0 || entry.getSize() > MAX_MANIFEST_BYTES) {
                throw new IOException("The chapter archive has no valid export manifest.");
            }
            Properties properties = new Properties();
            try (java.io.InputStream input = zip.getInputStream(entry)) { properties.load(input); }
            return properties;
        }
    }

    private static long copyAndHash(ZipFile zip, ZipEntry entry, File target,
                                    MessageDigest digest, long expectedBytes) throws IOException {
        long count = 0;
        try (java.io.InputStream input = zip.getInputStream(entry);
             FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[COPY_BUFFER];
            int read;
            while ((read = input.read(buffer)) != -1) {
                count += read;
                if (count > expectedBytes) throw new IOException("Archive chapter exceeds its declared size.");
                output.write(buffer, 0, read);
                digest.update(buffer, 0, read);
            }
            output.flush();
            output.getFD().sync();
        }
        return count;
    }

    private static File extractCover(File archive, File work) throws IOException {
        try (ZipFile zip = new ZipFile(archive)) {
            ZipEntry selected = null;
            for (String name : new String[]{"cover.jpg", "cover.jpeg", "cover.png"}) {
                ZipEntry entry = zip.getEntry(name);
                if (entry != null && !entry.isDirectory()) { selected = entry; break; }
            }
            if (selected == null) return null;
            if (selected.getSize() <= 0 || selected.getSize() > MAX_COVER_BYTES) {
                throw new IOException("Cover image is too large or empty.");
            }
            File cover = new File(work, "cover" + (selected.getName().toLowerCase(Locale.ROOT).endsWith(".png") ? ".png" : ".jpg"));
            try (java.io.InputStream input = zip.getInputStream(selected);
                 FileOutputStream output = new FileOutputStream(cover)) {
                byte[] buffer = new byte[64 * 1024];
                long count = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    count += read;
                    if (count > MAX_COVER_BYTES) throw new IOException("Cover image exceeds its size limit.");
                    output.write(buffer, 0, read);
                }
                output.getFD().sync();
            }
            return cover;
        }
    }

    private static void writeMetadata(File file, List<ChapterFile> chapters, List<Long> durations,
                                       String title, String author, String narrator, String language,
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
        for (int i = 0; i < chapters.size(); i++) {
            long end = Math.addExact(cursor, durations.get(i));
            text.append("[CHAPTER]\nTIMEBASE=1/1000\nSTART=").append(cursor)
                    .append("\nEND=").append(end).append("\ntitle=")
                    .append(escapeMetadata(chapters.get(i).title)).append('\n');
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

    /** Counts MPEG audio frames without spawning one FFprobe process per chapter. */
    private static long mp3DurationMs(File file) throws IOException {
        try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
            long length = input.length();
            long offset = 0;
            if (length >= 10) {
                byte[] id3 = new byte[10];
                input.readFully(id3);
                if (id3[0] == 'I' && id3[1] == 'D' && id3[2] == '3') {
                    long tagSize = ((id3[6] & 0x7fL) << 21) | ((id3[7] & 0x7fL) << 14)
                            | ((id3[8] & 0x7fL) << 7) | (id3[9] & 0x7fL);
                    offset = 10 + tagSize + ((id3[5] & 0x10) != 0 ? 10 : 0);
                }
            }
            long durationUs = 0;
            byte[] header = new byte[4];
            while (offset + 4 <= length) {
                input.seek(offset);
                input.readFully(header);
                int b0 = header[0] & 0xff, b1 = header[1] & 0xff;
                int b2 = header[2] & 0xff;
                if (b0 != 0xff || (b1 & 0xe0) != 0xe0) { offset++; continue; }
                int version = (b1 >> 3) & 0x03;
                int layer = (b1 >> 1) & 0x03;
                int bitrateIndex = (b2 >> 4) & 0x0f;
                int rateIndex = (b2 >> 2) & 0x03;
                if (version == 1 || layer != 1 || bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3) {
                    offset++;
                    continue;
                }
                int[] mpeg1Rates = {44100, 48000, 32000};
                int sampleRate = mpeg1Rates[rateIndex];
                if (version == 2) sampleRate /= 2;
                else if (version == 0) sampleRate /= 4;
                int[] mpeg1Bitrates = {0,32,40,48,56,64,80,96,112,128,160,192,224,256,320};
                int[] mpeg2Bitrates = {0,8,16,24,32,40,48,56,64,80,96,112,128,144,160};
                int bitrate = (version == 3 ? mpeg1Bitrates : mpeg2Bitrates)[bitrateIndex] * 1000;
                int padding = (b2 >> 1) & 1;
                int samples = version == 3 ? 1152 : 576;
                int frameLength = (version == 3 ? 144 : 72) * bitrate / sampleRate + padding;
                if (frameLength < 4 || offset + frameLength > length) { offset++; continue; }
                durationUs += (long) samples * 1000000L / sampleRate;
                offset += frameLength;
            }
            if (durationUs <= 0) return 0;
            return Math.max(1, (durationUs + 500L) / 1000L);
        }
    }

    private static String metadata(Properties p, String key) throws IOException {
        String value = p.getProperty(key, "");
        return value.isEmpty() ? "" : decode(value);
    }

    private static String decode(String value) throws IOException {
        try { return new String(Base64.decode(value, Base64.DEFAULT), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException failure) { throw new IOException("Invalid encoded chapter metadata.", failure); }
    }

    private static int parseInt(Properties p, String key) throws IOException {
        return parseInt(p.getProperty(key, ""));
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

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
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
        final String archiveName;
        final String title;
        final long bytes;
        final String sha256;
        ChapterFile(int index, String archiveName, String title, long bytes, String sha256) {
            this.index = index;
            this.archiveName = archiveName;
            this.title = title;
            this.bytes = bytes;
            this.sha256 = sha256;
        }
    }
}
