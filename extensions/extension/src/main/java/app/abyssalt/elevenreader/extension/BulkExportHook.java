package app.abyssalt.elevenreader.extension;

import android.content.Context;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Copies completed ElevenReader offline-TTS cache chunks to app-specific external
 * storage. It does not request audio, change account state, or bypass the native
 * download/credit checks. The native downloader remains the source of truth.
 */
public final class BulkExportHook {
    private static final String TAG = "ElevenReaderExport";
    private static final Object LOCK = new Object();
    private static final Map<Object, ExportState> STATES =
            Collections.synchronizedMap(new WeakHashMap<Object, ExportState>());
    private static final ExecutorService EXPORT_QUEUE =
            Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "ElevenReader-chunk-export");
                thread.setDaemon(true);
                return thread;
            });

    private BulkExportHook() {}

    public static void onChapterStreamStarted(
            Object downloader,
            String readId,
            String voiceId,
            int chapterIndex,
            long startingCharOffset,
            long chapterCharCount
    ) {
        if (downloader == null || empty(readId) || empty(voiceId)) return;

        Context context = findContext(downloader);
        if (context == null) {
            Log.w(TAG, "Could not resolve downloader application context");
            return;
        }

        ExportState state;
        synchronized (LOCK) {
            state = STATES.get(downloader);
            if (state == null || !state.matches(readId, voiceId)) {
                state = new ExportState(context.getApplicationContext(), readId, voiceId);
                STATES.put(downloader, state);
            }
            state.setChapter(chapterIndex, startingCharOffset, chapterCharCount);
        }
    }

    public static void onChapterReady(Object downloader, long offlineReadId, int chapterIndex) {
        final ExportState state = STATES.get(downloader);
        if (state == null) {
            Log.w(TAG, "Chapter-ready callback had no matching stream state");
            return;
        }

        final long completedOfflineReadId = offlineReadId;
        final int completedChapterIndex = chapterIndex;
        final long completedStartOffset = state.startingCharOffset;
        final long completedCharCount = state.chapterCharCount;
        final Context appContext = state.context;
        final String completedReadId = state.readId;
        final String completedVoiceId = state.voiceId;
        EXPORT_QUEUE.execute(() -> {
            try {
                ExportState snapshot = new ExportState(appContext, completedReadId, completedVoiceId);
                snapshot.setChapter(completedChapterIndex, completedStartOffset, completedCharCount);
                mirrorCompletedChapter(snapshot, completedOfflineReadId, completedChapterIndex);
            } catch (Throwable error) {
                Log.e(TAG, "Failed to mirror completed offline chapter " + completedChapterIndex, error);
            }
        });
    }

    private static void mirrorCompletedChapter(ExportState state, long offlineReadId, int chapterIndex)
            throws IOException {
        File source = new File(
                new File(new File(state.context.getFilesDir(), "audiodata-v1"), state.readId),
                state.voiceId
        );
        File exportRoot = state.context.getExternalFilesDir(null);
        if (exportRoot == null) exportRoot = state.context.getFilesDir();
        File target = new File(
                new File(new File(exportRoot, "ElevenReaderAudiobook"), safe(state.readId)),
                safe(state.voiceId)
        );

        if (!source.isDirectory()) {
            Log.w(TAG, "Offline chunk folder not present yet: " + source.getAbsolutePath());
            return;
        }
        if (!target.exists() && !target.mkdirs()) {
            throw new IOException("Could not create export directory " + target);
        }

        File[] files = source.listFiles();
        if (files == null) return;

        int copied = 0;
        long copiedBytes = 0L;
        for (File file : files) {
            if (!file.isFile() || !isAudioChunk(file.getName())) continue;
            File output = new File(target, file.getName());
            if (output.isFile()
                    && output.length() == file.length()
                    && output.lastModified() >= file.lastModified()) {
                continue;
            }
            copyAtomically(file, output);
            copied++;
            copiedBytes += file.length();
        }

        File chapterDir = new File(target, "chapters");
        if (!chapterDir.exists() && !chapterDir.mkdirs()) {
            throw new IOException("Could not create chapter manifest directory");
        }

        File chapterManifest = new File(chapterDir, String.format(java.util.Locale.US, "%06d.json", chapterIndex));
        String json = "{\n"
                + "  \"readId\": \"" + escape(state.readId) + "\",\n"
                + "  \"voiceId\": \"" + escape(state.voiceId) + "\",\n"
                + "  \"offlineReadId\": " + offlineReadId + ",\n"
                + "  \"chapterIndex\": " + chapterIndex + ",\n"
                + "  \"startingCharOffset\": " + state.startingCharOffset + ",\n"
                + "  \"chapterCharCount\": " + state.chapterCharCount + ",\n"
                + "  \"mirroredChunkFiles\": " + countChunks(target) + ",\n"
                + "  \"copiedBytesThisPass\": " + copiedBytes + ",\n"
                + "  \"updatedAtEpochMs\": " + System.currentTimeMillis() + "\n"
                + "}\n";
        writeAtomically(chapterManifest, json);

        File status = new File(target, "EXPORT_STATUS.txt");
        String statusText = "ElevenReader offline chunk mirror\n"
                + "Read ID: " + state.readId + "\n"
                + "Voice ID: " + state.voiceId + "\n"
                + "Last chapter marked ready: " + chapterIndex + "\n"
                + "Chunk files mirrored: " + countChunks(target) + "\n"
                + "Files copied in this pass: " + copied + "\n"
                + "Bytes copied in this pass: " + copiedBytes + "\n"
                + "Last update: " + System.currentTimeMillis() + "\n"
                + "This is a chunk cache, not a completed M4B audiobook.\n";
        writeAtomically(status, statusText);

        Log.i(TAG, "Mirrored chapter " + chapterIndex + "; new/updated files="
                + copied + ", bytes=" + copiedBytes + ", destination=" + target);
    }

    private static int countChunks(File directory) {
        File[] files = directory.listFiles();
        if (files == null) return 0;
        int count = 0;
        for (File file : files) {
            if (file.isFile() && isAudioChunk(file.getName())) count++;
        }
        return count;
    }

    private static boolean isAudioChunk(String name) {
        return name.endsWith("_chunk.json") || name.endsWith(".preroll.mp3");
    }

    private static void copyAtomically(File source, File destination) throws IOException {
        File temporary = new File(destination.getParentFile(), destination.getName() + ".partial");
        try (BufferedInputStream input = new BufferedInputStream(new FileInputStream(source));
             BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(temporary))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            output.flush();
        }
        if (destination.exists() && !destination.delete()) {
            throw new IOException("Could not replace " + destination);
        }
        if (!temporary.renameTo(destination)) {
            throw new IOException("Could not atomically rename " + temporary + " to " + destination);
        }
        destination.setLastModified(source.lastModified());
    }

    private static void writeAtomically(File destination, String value) throws IOException {
        File temporary = new File(destination.getParentFile(), destination.getName() + ".partial");
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(bytes);
            output.getFD().sync();
        }
        if (destination.exists() && !destination.delete()) {
            throw new IOException("Could not replace " + destination);
        }
        if (!temporary.renameTo(destination)) {
            throw new IOException("Could not atomically rename " + temporary + " to " + destination);
        }
    }

    private static Context findContext(Object owner) {
        Class<?> type = owner.getClass();
        while (type != null) {
            for (Field field : type.getDeclaredFields()) {
                if (!Context.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(owner);
                    if (value instanceof Context) return ((Context) value).getApplicationContext();
                } catch (Throwable error) {
                    Log.w(TAG, "Unable to read context field " + field.getName(), error);
                }
            }
            type = type.getSuperclass();
        }
        return null;
    }

    private static String safe(String value) {
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static boolean empty(String value) {
        return value == null || value.length() == 0;
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static final class ExportState {
        final Context context;
        final String readId;
        final String voiceId;
        volatile int chapterIndex;
        volatile long startingCharOffset;
        volatile long chapterCharCount;

        ExportState(Context context, String readId, String voiceId) {
            this.context = context;
            this.readId = readId;
            this.voiceId = voiceId;
        }

        boolean matches(String otherReadId, String otherVoiceId) {
            return readId.equals(otherReadId) && voiceId.equals(otherVoiceId);
        }

        void setChapter(int index, long start, long count) {
            chapterIndex = index;
            startingCharOffset = start;
            chapterCharCount = count;
        }
    }
}
