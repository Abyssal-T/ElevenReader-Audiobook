package app.elevenreader.extension;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Converts a complete patch-owned playback chunk cache into the archive format
 * already consumed by worker/assemble_offline_export.py. This stage is
 * independent of ElevenReader's offline-download cache.
 */
public final class PlaybackCacheArchiveExporter {
    private PlaybackCacheArchiveExporter() {}

    public static final class Chapter {
        public final int index;
        public final String title;

        public Chapter(int index, String title) {
            if (index < 0 || title == null || title.trim().isEmpty()) {
                throw new IllegalArgumentException("invalid chapter metadata");
            }
            this.index = index;
            this.title = title.trim();
        }
    }

    public static final class BookMetadata {
        public final String title;
        public final String author;
        public final String narrator;
        public final String language;
        public final String genre;
        public final String publicationDate;
        public final String description;

        public BookMetadata(String title, String author, String narrator, String language,
                            String genre, String publicationDate, String description) {
            if (title == null || title.trim().isEmpty()) throw new IllegalArgumentException("book title is required");
            this.title = title.trim();
            this.author = clean(author);
            this.narrator = clean(narrator);
            this.language = clean(language);
            this.genre = clean(genre);
            this.publicationDate = clean(publicationDate);
            this.description = clean(description);
        }
    }

    /** Writes a schema-2 archive accepted by the existing Python M4B assembler. */
    public static File export(Context context, String bookId, String voiceId,
                              BookMetadata metadata, List<Chapter> chapters,
                              File outputArchive, File coverImage) throws IOException {
        if (context == null || metadata == null || chapters == null || chapters.isEmpty()
                || outputArchive == null) throw new IllegalArgumentException("missing export input");
        requireId(bookId, "bookId");
        requireId(voiceId, "voiceId");
        if (chapters.size() > 100_000) throw new IOException("chapter count exceeds safety limit");
        for (int i = 0; i < chapters.size(); i++) {
            if (chapters.get(i) == null || chapters.get(i).index != i) {
                throw new IOException("chapter metadata must be contiguous and start at index zero");
            }
        }
        File parent = outputArchive.getAbsoluteFile().getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IOException("cannot create archive output directory");
        }
        File temporary = new File(parent, outputArchive.getName() + ".partial");
        if (temporary.exists() && !temporary.delete()) throw new IOException("cannot clear stale partial archive");

        Properties manifest = new Properties();
        manifest.setProperty("schema", "2");
        manifest.setProperty("readId", bookId);
        manifest.setProperty("voiceId", voiceId);
        manifest.setProperty("totalChapters", Integer.toString(chapters.size()));
        manifest.setProperty("completedCount", Integer.toString(chapters.size()));
        manifest.setProperty("bookTitle", encode(metadata.title));
        putOptional(manifest, "bookAuthor", metadata.author);
        putOptional(manifest, "bookNarrator", metadata.narrator);
        putOptional(manifest, "bookLanguage", metadata.language);
        putOptional(manifest, "bookGenre", metadata.genre);
        putOptional(manifest, "bookPublicationDate", metadata.publicationDate);
        putOptional(manifest, "bookDescription", metadata.description);

        try (FileOutputStream fileOutput = new FileOutputStream(temporary);
             ZipOutputStream zip = new ZipOutputStream(fileOutput)) {
            byte[] buffer = new byte[64 * 1024];
            for (Chapter chapter : chapters) {
                PlaybackAudioChunkCache.StoredChunk[] chunks =
                        PlaybackAudioChunkCache.list(context, bookId, voiceId, chapter.index);
                if (!PlaybackAudioChunkCache.isChapterComplete(chunks)) {
                    throw new IOException("chapter " + chapter.index + " has missing or unfinished audio chunks");
                }
                String format = chunks[0].audioFormat == null ? "unknown" : chunks[0].audioFormat;
                for (PlaybackAudioChunkCache.StoredChunk chunk : chunks) {
                    if (!"unknown".equals(chunk.audioFormat) && !"unknown".equals(format)
                            && !format.equals(chunk.audioFormat)) {
                        throw new IOException("chapter " + chapter.index + " contains mixed audio formats; refusing unsafe concatenation");
                    }
                    if ("unknown".equals(format) && !"unknown".equals(chunk.audioFormat)) format = chunk.audioFormat;
                }
                String extension = "mp3".equals(format) || "aac".equals(format) || "m4a".equals(format)
                        || "ogg".equals(format) || "flac".equals(format) || "wav".equals(format)
                        || "webm".equals(format) ? format : "audio";
                String filename = String.format(Locale.ROOT, "chapter-%06d.%s", chapter.index, extension);
                ZipEntry audioEntry = new ZipEntry(filename);
                audioEntry.setTime(0L);
                zip.putNextEntry(audioEntry);
                MessageDigest digest = sha256Digest();
                long totalBytes = 0;
                for (PlaybackAudioChunkCache.StoredChunk chunk : chunks) {
                    try (FileInputStream input = new FileInputStream(chunk.audioFile)) {
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            zip.write(buffer, 0, count);
                            digest.update(buffer, 0, count);
                            totalBytes += count;
                        }
                    }
                }
                zip.closeEntry();
                if (totalBytes <= 0) throw new IOException("chapter " + chapter.index + " produced empty audio");
                String hash = hex(digest.digest());
                manifest.setProperty("completed." + chapter.index,
                        chapter.index + "|" + filename + "|" + totalBytes + "|"
                                + chunks.length + "|" + hash + "|" + encode(chapter.title));
            }

            if (coverImage != null && coverImage.isFile()) {
                String lower = coverImage.getName().toLowerCase(Locale.ROOT);
                String coverName = lower.endsWith(".png") ? "cover.png"
                        : lower.endsWith(".jpeg") || lower.endsWith(".jpg") ? "cover.jpg" : null;
                if (coverName != null) {
                    zip.putNextEntry(new ZipEntry(coverName));
                    try (FileInputStream input = new FileInputStream(coverImage)) {
                        int count;
                        while ((count = input.read(buffer)) != -1) zip.write(buffer, 0, count);
                    }
                    zip.closeEntry();
                }
            }

            ByteArrayOutputStream propertiesBytes = new ByteArrayOutputStream();
            manifest.store(propertiesBytes, "ElevenReader patch-owned playback cache export");
            zip.putNextEntry(new ZipEntry("export-manifest.properties"));
            zip.write(propertiesBytes.toByteArray());
            zip.closeEntry();
            zip.finish();
            fileOutput.getFD().sync();
        } catch (Throwable failure) {
            temporary.delete();
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("playback cache archive export failed", failure);
        }

        try {
            java.nio.file.Files.move(temporary.toPath(), outputArchive.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            java.nio.file.Files.move(temporary.toPath(), outputArchive.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        return outputArchive;
    }

    private static void putOptional(Properties p, String key, String value) {
        if (value != null && !value.isEmpty()) p.setProperty(key, encode(value));
    }

    private static String encode(String value) {
        return Base64.encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    private static String clean(String value) {
        return value == null ? "" : value.trim();
    }

    private static void requireId(String value, String label) {
        if (value == null || value.trim().isEmpty() || value.contains("/") || value.contains("\\")
                || value.equals(".") || value.equals("..") || value.length() > 160) {
            throw new IllegalArgumentException("invalid " + label);
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String hex(byte[] digest) {
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return result.toString();
    }
}
