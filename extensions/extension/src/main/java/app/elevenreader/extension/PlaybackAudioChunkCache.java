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
        public final String audioFormat;

        private StoredChunk(File audioFile, int chunkIndex, String sha256, long startCharacter,
                            long endCharacter, boolean finalChunk, boolean alreadyPresent, String audioFormat) {
            this.audioFile = audioFile;
            this.chunkIndex = chunkIndex;
            this.sha256 = sha256;
            this.startCharacter = startCharacter;
            this.endCharacter = endCharacter;
            this.finalChunk = finalChunk;
            this.alreadyPresent = alreadyPresent;
            this.audioFormat = audioFormat;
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
            String audioFormat = detectAudioFormat(audio);

            if (target.isFile() && metadata.isFile()) {
                Properties saved = load(metadata);
                String oldHash = saved.getProperty("sha256", "");
                if (!digest.equals(oldHash) || target.length() != audio.length
                        || parseLong(saved, "bytes") != audio.length || !sha256(target).equals(oldHash)
                        || parseLong(saved, "startCharacter") != startCharacter
                        || parseLong(saved, "endCharacter") != endCharacter
                        || Boolean.parseBoolean(saved.getProperty("finalChunk", "false")) != finalChunk
                        || !audioFormat.equals(saved.getProperty("audioFormat", "unknown"))) {
                    throw new IOException("chunk index already contains different audio; refusing to mix stream attempts");
                }
                return new StoredChunk(target, chunkIndex, digest,
                        parseLong(saved, "startCharacter"), parseLong(saved, "endCharacter"),
                        Boolean.parseBoolean(saved.getProperty("finalChunk", "false")), true, audioFormat);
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
            properties.setProperty("audioFormat", audioFormat);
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
            return new StoredChunk(target, chunkIndex, digest, startCharacter, endCharacter, finalChunk, false, audioFormat);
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
                        parseLong(p, "endCharacter"), Boolean.parseBoolean(p.getProperty("finalChunk", "false")), true,
                        p.getProperty("audioFormat", "unknown")));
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
        int count = chunks.length;
        int[] indices = new int[count];
        long[] starts = new long[count];
        long[] ends = new long[count];
        boolean[] finals = new boolean[count];
        for (int i = 0; i < count; i++) {
            StoredChunk chunk = chunks[i];
            if (chunk == null) return false;
            indices[i] = chunk.chunkIndex;
            starts[i] = chunk.startCharacter;
            ends[i] = chunk.endCharacter;
            finals[i] = chunk.finalChunk;
        }
        return PlaybackChunkSequence.isComplete(indices, starts, ends, finals);
    }

    /**
     * Detects common elementary/container audio signatures without assuming MP3.
     * Unknown chunks are retained as .audio for later FFmpeg probing; they are
     * never mislabeled as MP3. Later chunks may lack a container header, so
     * callers should use the first chunk's format as the chapter hint.
     */
    public static String detectAudioFormat(byte[] data) {
        if (data == null || data.length < 4) return "unknown";
        if (data.length >= 3 && data[0] == 'I' && data[1] == 'D' && data[2] == '3') return "mp3";
        int a = data[0] & 0xff, b = data[1] & 0xff;
        if (a == 0xff && (b & 0xe0) == 0xe0) {
            int layer = (b >> 1) & 0x03;
            return layer == 0 ? "aac" : "mp3";
        }
        if (data[0] == 'O' && data[1] == 'g' && data[2] == 'g' && data[3] == 'S') return "ogg";
        if (data[0] == 'f' && data[1] == 'L' && data[2] == 'a' && data[3] == 'C') return "flac";
        if (data.length >= 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'A' && data[10] == 'V' && data[11] == 'E') return "wav";
        if (data.length >= 8 && data[4] == 'f' && data[5] == 't' && data[6] == 'y' && data[7] == 'p') return "m4a";
        if ((data[0] & 0xff) == 0x1a && (data[1] & 0xff) == 0x45
                && (data[2] & 0xff) == 0xdf && (data[3] & 0xff) == 0xa3) return "webm";
        return "unknown";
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
