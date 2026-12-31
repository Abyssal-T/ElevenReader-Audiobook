package app.elevenreader.extension;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Properties;

/**
 * Patch-owned durable cache for audio chunks emitted by ElevenReader's normal
 * playback generation path. This class never requests generation, touches the
 * player's buffers, or calls the offline-download subsystem.
 *
 * Hook adapters should call store() only after the app has accepted a complete
 * audio chunk. Chunk indices are stable within a chapter/voice generation.
 */
public final class PlaybackAudioChunkCache {
    private static final Object LOCK = new Object();
    private static final String ROOT = "playback-audio-cache/v1";

    private PlaybackAudioChunkCache() {}

    public static final class StoredChunk {
        public final File audioFile;
        public final int chunkIndex;
        public final String sha256;
        public final long startCharacter;
        public final long endCharacter;
        public final boolean finalChunk;
        public final boolean alreadyPresent;

        private StoredChunk(File audioFile, int chunkIndex, String sha256, long startCharacter,
                            long endCharacter, boolean finalChunk, boolean alreadyPresent) {
            this.audioFile = audioFile;
            this.chunkIndex = chunkIndex;
            this.sha256 = sha256;
            this.startCharacter = startCharacter;
            this.endCharacter = endCharacter;
            this.finalChunk = finalChunk;
            this.alreadyPresent = alreadyPresent;
        }
    }

    /**
     * Atomically stores one already-generated chunk. Repeated delivery of the
     * same chunk is idempotent; a different payload for an occupied index is
     * rejected rather than silently mixing stream attempts.
     */
    public static StoredChunk store(Context context, String bookId, String voiceId,
                                    int chapterIndex, int chunkIndex, byte[] audio,
                                    long startCharacter, long endCharacter,
                                    boolean finalChunk) throws IOException {
        if (context == null) throw new IllegalArgumentException("context is required");
        requireSegment(bookId, "bookId");
        requireSegment(voiceId, "voiceId");
        if (chapterIndex < 0 || chunkIndex < 0) throw new IllegalArgumentException("negative chapter/chunk index");
        if (audio == null || audio.length == 0) throw new IllegalArgumentException("empty audio chunk");
        if (startCharacter < 0 || endCharacter < startCharacter) throw new IllegalArgumentException("invalid character alignment");

        synchronized (LOCK) {
            File base = new File(new File(context.getFilesDir(), ROOT), bookId + File.separator + voiceId);
            File chapter = new File(base, String.format(Locale.ROOT, "%06d", chapterIndex));
            File canonicalRoot = new File(context.getFilesDir(), ROOT).getCanonicalFile();
            if (!chapter.getCanonicalFile().toPath().startsWith(canonicalRoot.toPath())) {
                throw new IOException("cache path escaped its root");
            }
            if (!chapter.isDirectory() && !chapter.mkdirs()) throw new IOException("cannot create playback chunk cache");
            String stem = String.format(Locale.ROOT, "%08d", chunkIndex);
            File target = new File(chapter, stem + ".audio");
            File metadata = new File(chapter, stem + ".properties");
            String digest = sha256(audio);

            if (target.isFile() && metadata.isFile()) {
                Properties saved = load(metadata);
                String oldHash = saved.getProperty("sha256", "");
                if (!digest.equals(oldHash) || target.length() != audio.length
                        || parseLong(saved, "bytes") != audio.length || !sha256(target).equals(oldHash)
                        || parseLong(saved, "startCharacter") != startCharacter
                        || parseLong(saved, "endCharacter") != endCharacter
                        || Boolean.parseBoolean(saved.getProperty("finalChunk", "false")) != finalChunk) {
                    throw new IOException("chunk index already contains different audio; refusing to mix stream attempts");
                }
                return new StoredChunk(target, chunkIndex, digest,
                        parseLong(saved, "startCharacter"), parseLong(saved, "endCharacter"),
                        Boolean.parseBoolean(saved.getProperty("finalChunk", "false")), true);
            }

            File audioTemp = new File(chapter, stem + ".audio.partial");
            File metadataTemp = new File(chapter, stem + ".properties.partial");
            writeSynced(audioTemp, audio);
            Properties properties = new Properties();
            properties.setProperty("schema", "1");
            properties.setProperty("sha256", digest);
            properties.setProperty("bytes", Long.toString(audio.length));
            properties.setProperty("startCharacter", Long.toString(startCharacter));
            properties.setProperty("endCharacter", Long.toString(endCharacter));
            properties.setProperty("finalChunk", Boolean.toString(finalChunk));
            try (FileOutputStream output = new FileOutputStream(metadataTemp)) {
                properties.store(output, "ElevenReader generated playback chunk");
                output.getFD().sync();
            }
            moveAtomic(audioTemp, target);
            try {
                moveAtomic(metadataTemp, metadata);
            } catch (IOException failure) {
                target.delete();
                throw failure;
            }
            return new StoredChunk(target, chunkIndex, digest, startCharacter, endCharacter, finalChunk, false);
        }
    }

    /** Returns verified chunks in numeric order; incomplete pairs are ignored. */
    public static StoredChunk[] list(Context context, String bookId, String voiceId,
                                     int chapterIndex) throws IOException {
        requireSegment(bookId, "bookId");
        requireSegment(voiceId, "voiceId");
        if (chapterIndex < 0) throw new IllegalArgumentException("negative chapter index");
        File directory = new File(new File(new File(context.getFilesDir(), ROOT),
                bookId + File.separator + voiceId), String.format(Locale.ROOT, "%06d", chapterIndex));
        File[] metadataFiles = directory.listFiles((dir, name) -> name.endsWith(".properties"));
        if (metadataFiles == null) return new StoredChunk[0];
        java.util.Arrays.sort(metadataFiles, (a, b) -> a.getName().compareTo(b.getName()));
        java.util.ArrayList<StoredChunk> verified = new java.util.ArrayList<>();
        for (File metadata : metadataFiles) {
            try {
                Properties p = load(metadata);
                if (!"1".equals(p.getProperty("schema"))) continue;
                String stem = metadata.getName().substring(0, metadata.getName().length() - ".properties".length());
                File audio = new File(directory, stem + ".audio");
                long bytes = parseLong(p, "bytes");
                String hash = p.getProperty("sha256", "");
                if (!audio.isFile() || bytes != audio.length() || !sha256(audio).equals(hash)) continue;
                int chunkIndex = Integer.parseInt(stem);
                verified.add(new StoredChunk(audio, chunkIndex, hash, parseLong(p, "startCharacter"),
                        parseLong(p, "endCharacter"), Boolean.parseBoolean(p.getProperty("finalChunk", "false")), true));
            } catch (RuntimeException | IOException ignored) {
                // A corrupt checkpoint is not a completed chunk.
            }
        }
        return verified.toArray(new StoredChunk[0]);
    }

    /**
     * A chapter is complete only when chunk numbering starts at zero, has no
     * gaps, and exactly the last verified chunk carries the final marker.
     * This prevents an interrupted/retried stream from being assembled early.
     */
    public static boolean isChapterComplete(StoredChunk[] chunks) {
        if (chunks == null || chunks.length == 0) return false;
        long previousEnd = -1;
        for (int i = 0; i < chunks.length; i++) {
            if (chunks[i] == null || chunks[i].chunkIndex != i) return false;
            if (chunks[i].startCharacter < previousEnd) return false;
            if (i < chunks.length - 1 && chunks[i].finalChunk) return false;
            previousEnd = chunks[i].endCharacter;
        }
        return chunks[chunks.length - 1].finalChunk;
    }

    private static Properties load(File file) throws IOException {
        Properties p = new Properties();
        try (FileInputStream input = new FileInputStream(file)) { p.load(input); }
        return p;
    }

    private static long parseLong(Properties p, String key) {
        String value = p.getProperty(key);
        if (value == null) throw new IllegalArgumentException("missing " + key);
        return Long.parseLong(value);
    }

    private static void writeSynced(File file, byte[] bytes) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(bytes);
            output.flush();
            output.getFD().sync();
        }
    }

    private static void moveAtomic(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder(64);
            for (byte value : digest) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return result.toString();
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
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
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void requireSegment(String value, String label) {
        if (value == null || value.trim().isEmpty() || ".".equals(value) || "..".equals(value)
                || value.contains("/") || value.contains("\\") || value.indexOf(0) >= 0 || value.length() > 160) {
            throw new IllegalArgumentException("invalid " + label);
        }
    }
}
