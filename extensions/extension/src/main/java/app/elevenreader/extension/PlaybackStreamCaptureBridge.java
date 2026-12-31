package app.elevenreader.extension;

import android.content.Context;
import android.util.Base64;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Non-blocking handoff from a verified normal-generation stream callback to
 * the patch-owned cache. The app's callback must only enqueue; disk I/O and
 * Base64 decoding happen on this bounded background executor.
 *
 * No generation request is made here and no player buffer is intercepted.
 */
public final class PlaybackStreamCaptureBridge {
    private static final int QUEUE_CAPACITY = 128;
    private static final ThreadPoolExecutor WRITER = new ThreadPoolExecutor(
            1, 1, 30L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            runnable -> {
                Thread thread = new Thread(runnable, "ElevenReader-AudiobookCache");
                thread.setDaemon(true);
                return thread;
            },
            new ThreadPoolExecutor.AbortPolicy()
    );

    private PlaybackStreamCaptureBridge() {}

    /**
     * Enqueues one complete EnrichedAudioChunk payload after the app has
     * accepted it. Caller supplies stable IDs and exact alignment bounds from
     * the generation request/event; do not infer chapter identity from UI state.
     */
    public static boolean enqueue(Context context, String bookId, String voiceId,
                                  int chapterIndex, int chunkIndex, String audioBase64,
                                  long startCharacter, long endCharacter,
                                  boolean finalChunk) {
        if (context == null || audioBase64 == null || audioBase64.isEmpty()) return false;
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final String book = bookId;
        final String voice = voiceId;
        final String encoded = audioBase64;
        try {
            WRITER.execute(() -> {
                try {
                    byte[] bytes = Base64.decode(encoded, Base64.DEFAULT);
                    PlaybackAudioChunkCache.store(app, book, voice, chapterIndex,
                            chunkIndex, bytes, startCharacter, endCharacter, finalChunk);
                    CrashLogProvider.recordEvent("playback_chunk_cached book=" + book
                            + " chapter=" + chapterIndex + " chunk=" + chunkIndex
                            + " final=" + finalChunk + " bytes=" + bytes.length);
                } catch (Throwable failure) {
                    CrashLogProvider.recordEvent("playback_chunk_cache_failed chapter="
                            + chapterIndex + " chunk=" + chunkIndex + " error=" + failure);
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException full) {
            CrashLogProvider.recordEvent("playback_chunk_cache_queue_full chapter="
                    + chapterIndex + " chunk=" + chunkIndex);
            return false;
        }
    }

    /** Wait-free status for diagnostics; does not expose mutable executor state. */
    public static int pendingWrites() {
        return WRITER.getQueue().size() + WRITER.getActiveCount();
    }
}
