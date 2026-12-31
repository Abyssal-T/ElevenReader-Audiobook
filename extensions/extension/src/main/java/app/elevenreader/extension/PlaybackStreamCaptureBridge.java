package app.elevenreader.extension;

import android.content.Context;
import android.util.Base64;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;

/**
 * Non-blocking handoff from an accepted normal-generation audio event to the
 * patch-owned cache. All decoding and disk writes happen on a background
 * writer; this bridge never requests generation or touches player buffers.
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

    /** Preferred adapter for ElevenReader's decoded byte[] audio event. */
    public static boolean enqueueBytes(Context context, String bookId, String voiceId,
                                       int chapterIndex, int chunkIndex, byte[] audio,
                                       long startCharacter, long endCharacter,
                                       boolean finalChunk) {
        if (context == null || audio == null || audio.length == 0) return false;
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final byte[] ownedAudio = audio.clone();
        return submit(app, bookId, voiceId, chapterIndex, chunkIndex, ownedAudio,
                startCharacter, endCharacter, finalChunk);
    }

    /**
     * Durable handoff for a generation collector. Unlike enqueueBytes(), this
     * method does not report success merely because a task entered the queue:
     * it returns true only after the chunk and its metadata have been synced.
     * Call only from the background generation collector, never the UI thread.
     */
    public static boolean enqueueBytesDurable(Context context, String bookId, String voiceId,
                                              int chapterIndex, int chunkIndex, byte[] audio,
                                              long startCharacter, long endCharacter,
                                              boolean finalChunk) {
        if (context == null || audio == null || audio.length == 0) return false;
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final byte[] ownedAudio = audio.clone();
        FutureTask<Boolean> write = new FutureTask<>(() -> {
            try {
                PlaybackAudioChunkCache.store(app, bookId, voiceId, chapterIndex,
                        chunkIndex, ownedAudio, startCharacter, endCharacter, finalChunk);
                CrashLogProvider.recordEvent("playback_chunk_durable book=" + bookId
                        + " chapter=" + chapterIndex + " chunk=" + chunkIndex
                        + " final=" + finalChunk + " bytes=" + ownedAudio.length);
                return true;
            } catch (Throwable failure) {
                recordFailure(chapterIndex, chunkIndex, failure);
                return false;
            }
        });
        try {
            WRITER.execute(write);
            return write.get();
        } catch (java.util.concurrent.RejectedExecutionException full) {
            recordQueueFull(chapterIndex, chunkIndex);
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            recordFailure(chapterIndex, chunkIndex, interrupted);
            return false;
        } catch (ExecutionException failure) {
            recordFailure(chapterIndex, chunkIndex, failure.getCause());
            return false;
        }
    }

    /** Compatibility adapter for serialized EnrichedAudioChunk payloads. */
    public static boolean enqueue(Context context, String bookId, String voiceId,
                                  int chapterIndex, int chunkIndex, String audioBase64,
                                  long startCharacter, long endCharacter,
                                  boolean finalChunk) {
        if (context == null || audioBase64 == null || audioBase64.isEmpty()) return false;
        final Context app = context.getApplicationContext() != null
                ? context.getApplicationContext() : context;
        final String encoded = audioBase64;
        try {
            WRITER.execute(() -> {
                try {
                    byte[] bytes = Base64.decode(encoded, Base64.DEFAULT);
                    persist(app, bookId, voiceId, chapterIndex, chunkIndex, bytes,
                            startCharacter, endCharacter, finalChunk);
                } catch (Throwable failure) {
                    recordFailure(chapterIndex, chunkIndex, failure);
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException full) {
            recordQueueFull(chapterIndex, chunkIndex);
            return false;
        }
    }

    private static boolean submit(Context app, String bookId, String voiceId,
                                  int chapterIndex, int chunkIndex, byte[] audio,
                                  long startCharacter, long endCharacter,
                                  boolean finalChunk) {
        try {
            WRITER.execute(() -> persist(app, bookId, voiceId, chapterIndex, chunkIndex,
                    audio, startCharacter, endCharacter, finalChunk));
            return true;
        } catch (java.util.concurrent.RejectedExecutionException full) {
            recordQueueFull(chapterIndex, chunkIndex);
            return false;
        }
    }

    private static void persist(Context app, String bookId, String voiceId,
                                int chapterIndex, int chunkIndex, byte[] audio,
                                long startCharacter, long endCharacter,
                                boolean finalChunk) {
        try {
            PlaybackAudioChunkCache.store(app, bookId, voiceId, chapterIndex,
                    chunkIndex, audio, startCharacter, endCharacter, finalChunk);
            CrashLogProvider.recordEvent("playback_chunk_cached book=" + bookId
                    + " chapter=" + chapterIndex + " chunk=" + chunkIndex
                    + " final=" + finalChunk + " bytes=" + audio.length);
        } catch (Throwable failure) {
            recordFailure(chapterIndex, chunkIndex, failure);
        }
    }

    private static void recordFailure(int chapterIndex, int chunkIndex, Throwable failure) {
        CrashLogProvider.recordEvent("playback_chunk_cache_failed chapter="
                + chapterIndex + " chunk=" + chunkIndex + " error=" + failure);
    }

    private static void recordQueueFull(int chapterIndex, int chunkIndex) {
        CrashLogProvider.recordEvent("playback_chunk_cache_queue_full chapter="
                + chapterIndex + " chunk=" + chunkIndex);
    }

    public static int pendingWrites() {
        return WRITER.getQueue().size() + WRITER.getActiveCount();
    }
}
