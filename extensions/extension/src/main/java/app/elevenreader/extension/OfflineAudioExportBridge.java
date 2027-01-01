package app.elevenreader.extension;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.os.PersistableBundle;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.Resources;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HashMap;
import java.util.UUID;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.lang.reflect.Method;
import java.lang.reflect.Field;
import java.lang.reflect.Constructor;
import java.lang.ref.WeakReference;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Runtime-side M4B exporter that captures audio from an isolated instance of ElevenReader's
 * normal playback stream. It never calls the native offline-download or offline-conversion pipeline.
 */
public final class OfflineAudioExportBridge {
    public interface ExportProgressListener {
        void onProgress(int completed, int total);
        default void onStage(String stage) {}
        default void onAssemblyProgress(int percent) {}
        default void onCopyProgress(long copiedBytes, long totalBytes) {}
        default void onRangeStarted(long totalCharacters) {}
        default void onRangeProgress(long capturedCharacters, long totalCharacters) {}
    }
    private interface CopyProgressListener {
        void onProgress(long copiedBytes, long totalBytes);
    }

    private static final int MAX_CHAPTERS = 100000;
    private static final int COPY_BUFFER = 1024 * 1024;
    private static final long MAX_CAPTURE_SESSION_CHARS = 40_000L;
    private static final int MAX_ALIGNMENT_RETRIES_PER_OFFSET = 2;
    private static final long MAX_PENDING_ALIGNMENT_BYTES = 32L * 1024L * 1024L;
    private static volatile Object currentReadMeta;
    private static volatile Object streamingServiceRef;
    private static volatile String lastPersistedPlaybackConfig;
    private static final Map<String, CaptureState> ACTIVE_STREAM_CAPTURES =
            Collections.synchronizedMap(new HashMap<>());
    private static final Set<String> CAPTURE_HOOK_DIAGNOSTICS =
            Collections.synchronizedSet(new HashSet<>());
    private static volatile WeakReference<Activity> activityReference = new WeakReference<>(null);
    private static volatile boolean lifecycleCallbacksRegistered;
    private static volatile boolean autoExportPending;
    private static volatile boolean autoExportRunning;
    private static volatile String autoExportReadId;
    private static volatile String autoExportVoiceId;
    private static final String PREFS_NAME = "elevenreader_audiobook_export";
    private static final String PREF_STREAM_WS_BASE = "playback_ws_base";
    private static final String PREF_STREAM_EXPRESSIVENESS = "playback_expressiveness";
    private static final String PREF_STREAM_READ_ID = "playback_stream_read_id";
    private static final String PREF_PENDING = "pending";
    private static final String PREF_READ_ID = "read_id";
    private static final String PREF_VOICE_ID = "voice_id";
    private static final String PREF_PAUSED = "paused";
    private static final String PREF_PAUSED_READ_ID = "paused_read_id";
    private static final String PREF_PAUSED_VOICE_ID = "paused_voice_id";
    private static final String PREF_REQUEST_PATH = "request_path";
    private static final String PREF_WORK_NAME = "work_name";
    private static final String PREF_LAST_CHECKPOINT_REQUEST = "last_checkpoint_request";
    private static final String PREF_LAST_CHECKPOINT_WORK_NAME = "last_checkpoint_work_name";
    private static final String PREF_LAST_OUTPUT_URI = "last_output_uri";
    private static final String PREF_LAST_OUTPUT_TITLE = "last_output_title";
    private static final String PREF_LAST_OUTPUT_TIME = "last_output_time";
    private static final String PREF_LAST_OUTPUT_BYTES = "last_output_bytes";
    private static final String PREF_LAST_COMPLETED_REQUEST_ID = "last_completed_request_id";
    private static final String PREF_INFLIGHT_REQUEST_ID = "inflight_request_id";
    private static final String PREF_INFLIGHT_OUTPUT_URI = "inflight_output_uri";
    private static final String PREF_INFLIGHT_EXPECTED_BYTES = "inflight_expected_bytes";
    private static final String PREF_UIDT_JOB_ID = "uidt_job_id";
    private static final String PREF_UIDT_STATE = "uidt_state";
    private static final String PREF_UIDT_STAGE = "uidt_stage";
    private static final String PREF_UIDT_ERROR = "uidt_error";
    private static final String PREF_UIDT_RUNNING = "uidt_running";
    private static final String PREF_UIDT_HEARTBEAT = "uidt_heartbeat";
    private static final String PREF_UIDT_PROCESS_ID = "uidt_process_id";
    private static final String PREF_UIDT_GENERATION = "uidt_generation";
    private static final String PREF_UIDT_CANCEL_REQUESTED = "uidt_cancel_requested";
    private static final String UIDT_KEY_REQUEST_PATH = "request_path";
    private static final String UIDT_KEY_WORK_NAME = "work_name";
    private static final class ExportSelection {
        final Set<Integer> chapters;
        final String key;
        ExportSelection(Set<Integer> selected, int total) {
            if (selected == null || selected.isEmpty() || selected.size() == total) {
                chapters = null;
                key = "all";
            } else {
                chapters = new HashSet<>(selected);
                List<Integer> ordered = new ArrayList<>(chapters);
                Collections.sort(ordered);
                StringBuilder signature = new StringBuilder();
                for (Integer index : ordered) signature.append(index).append(',');
                key = sha256(signature.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .substring(0, 16);
            }
        }
        boolean includes(int index) { return chapters == null || chapters.contains(index); }
    }


    private static final ReentrantLock EXPORT_EXECUTION_LOCK = new ReentrantLock();

    private OfflineAudioExportBridge() {}

    /** Captures the real ReadsStreamingService supplied to the player ViewModel. */
        /** Captures the app-owned normal playback service from the real PlayerViewModel. */
    public static void capturePlayerViewModel(Object viewModel) {
        if (viewModel == null) return;
        try {
            Field field = findField(viewModel.getClass(), "streamingService");
            field.setAccessible(true);
            Object service = field.get(viewModel);
            if (service != null && "io.elevenlabs.data.services.ReadsStreamingService".equals(
                    service.getClass().getName())) {
                Object previous = streamingServiceRef;
                streamingServiceRef = service;
                ExportLogStore.recordEvent("normal_playback_streaming_service_captured");
                if (previous == null) tryAutoExport(getCurrentActivity(), true);
                else tryAutoExport(getCurrentActivity(), false);
            }
        } catch (Throwable failure) {
            ExportLogStore.recordEvent("normal_playback_service_capture_failed="
                    + failure.getClass().getSimpleName());
        }
    }

    /**
     * Hooked at WssStreamingSession's normal playback audio-event collector.
     * It is a no-op for the visible player; only a session carrying our private
     * per-export tag is captured. Audio and alignment are synced before the
     * original player collector continues.
     */
    public static void captureEnrichedAudioChunk(Object collector, Object enrichedChunk) {
        recordCaptureHookDiagnostic("normal_playback_chunk_hook_seen");
        if (collector == null || enrichedChunk == null) return;
        CaptureState state = null;
        try {
            Object session = findOwningStreamingSession(collector);
            if (session != null) captureNormalPlaybackStreamConfiguration(session);
            if (session == null) {
                recordCaptureHookDiagnostic("normal_playback_chunk_session_missing");
                return;
            }
            Field tagField = findField(session.getClass(), "tag");
            tagField.setAccessible(true);
            Object tagValue = tagField.get(session);
            if (tagValue == null) {
                recordCaptureHookDiagnostic("normal_playback_chunk_session_tag_missing");
                return;
            }
            state = ACTIVE_STREAM_CAPTURES.get(tagValue.toString());
            if (state == null) {
                recordCaptureHookDiagnostic("normal_playback_chunk_session_tag_unregistered");
                return;
            }
            recordCaptureHookDiagnostic("normal_playback_chunk_capture_session_matched");

            synchronized (state) {
                if (state.failure != null || state.nextPosition >= state.endPosition) return;
                Object audioValue = invokeNoArg(enrichedChunk, "getAudio");
                boolean finalChunk = Boolean.TRUE.equals(invokeNoArg(enrichedChunk, "isFinal"));
                Object alignment = invokeNoArg(enrichedChunk, "getAlignment");
                if (alignment == null) {
                    String audioType = audioValue == null ? "null" : audioValue.getClass().getSimpleName();
                    int audioLength = audioValue instanceof String ? ((String) audioValue).length() : -1;
                    ExportLogStore.recordEvent("normal_playback_chunk_alignment_missing chunkClass="
                            + enrichedChunk.getClass().getName()
                            + " audioType=" + audioType + " audioLength=" + audioLength
                            + " final=" + finalChunk + " shape=" + describeChunkShape(enrichedChunk)
                            + " payload=" + describeAlignmentlessPayload(enrichedChunk, audioValue));
                    // Empty alignment-less events contain no audio and are safe control items.
                    // A non-empty payload is persisted privately and retried from the exact
                    // last aligned character boundary; it is never appended without timing.
                    if (audioValue == null || (audioValue instanceof String
                            && ((String) audioValue).trim().isEmpty())) {
                        ExportLogStore.recordEvent("normal_playback_empty_control_chunk_ignored final="
                                + finalChunk);
                        return;
                    }
                    if (audioValue instanceof String) {
                        long offset = state.nextPosition;
                        String audioHash = persistPendingUnalignedChunk(
                                state, enrichedChunk, (String) audioValue, finalChunk, offset);
                        throw new UnalignedAudioChunkException(offset, audioHash, audioLength);
                    }
                    throw new IOException("Playback chunk has no character alignment and an unsupported audio value type ("
                            + audioType + "); refusing to save unaligned audio.");
                }
                Object charsValue = invokeNoArg(alignment, "getChars");
                Object durationsValue = invokeNoArg(alignment, "getCharDurationsMs");
                if (!(charsValue instanceof List) || !(durationsValue instanceof List)
                        || !(audioValue instanceof String)) {
                    recordCaptureHookDiagnostic("normal_playback_chunk_payload_types chars="
                            + (charsValue == null ? "null" : charsValue.getClass().getSimpleName())
                            + " durations=" + (durationsValue == null ? "null" : durationsValue.getClass().getSimpleName())
                            + " audio=" + (audioValue == null ? "null" : audioValue.getClass().getSimpleName()));
                    throw new IOException("Playback chunk has unsupported audio or alignment value types.");
                }
                List<?> chars = (List<?>) charsValue;
                List<?> durations = (List<?>) durationsValue;
                String audio = (String) audioValue;
                if (chars.isEmpty() || chars.size() != durations.size() || audio.trim().isEmpty()) {
                    throw new IOException("Playback chunk has empty or mismatched audio alignment.");
                }

                JSONObject payload = new JSONObject();
                payload.put("audio", audio);
                JSONObject aligned = new JSONObject();
                JSONArray charArray = new JSONArray();
                JSONArray durationArray = new JSONArray();
                for (int i = 0; i < chars.size(); i++) {
                    Object character = chars.get(i);
                    Object duration = durations.get(i);
                    if (character == null || !(duration instanceof Number)
                            || ((Number) duration).longValue() < 0L) {
                        throw new IOException("Playback chunk contains invalid character timing.");
                    }
                    charArray.put(String.valueOf(character));
                    durationArray.put(((Number) duration).longValue());
                }
                aligned.put("chars", charArray);
                aligned.put("charDurationsMs", durationArray);
                try {
                    Object starts = invokeNoArg(alignment, "getCharStartTimesMs");
                    if (starts instanceof List) {
                        JSONArray startArray = new JSONArray();
                        for (Object value : (List<?>) starts) startArray.put(value);
                        aligned.put("charStartTimesMs", startArray);
                    }
                } catch (Throwable ignored) {
                    // The assembler only requires per-character durations.
                }
                payload.put("alignment", aligned);
                payload.put("isFinal", Boolean.TRUE.equals(invokeNoArg(enrichedChunk, "isFinal")));

                long persistStartedAt = System.currentTimeMillis();
                long position = state.nextPosition;
                File target = new File(state.directory, Long.toString(position) + "_chunk.json");
                File temporary = new File(state.directory, target.getName() + ".tmp");
                if (target.exists()) throw new IOException("Duplicate playback character offset " + position);
                byte[] serialized = payload.toString().getBytes("UTF-8");
                try (FileOutputStream output = new FileOutputStream(temporary)) {
                    output.write(serialized);
                    output.getFD().sync();
                }
                moveReplacing(temporary, target);
                resolvePendingUnalignedPayload(state.pendingDirectory, position, audio);
                state.nextPosition = Math.addExact(position, chars.size());
                state.chunkCount++;
                state.totalPersistMs += Math.max(0L, System.currentTimeMillis() - persistStartedAt);
                state.totalPersistBytes += serialized.length;
                state.totalAudioPayloadChars += audio.length();
                state.finalSeen = finalChunk;
                ExportLogStore.recordEvent("audio_chunk_checkpoint_saved chunk=" + state.chunkCount
                        + " offset=" + position + " chars=" + chars.size()
                        + " nextOffset=" + state.nextPosition + " final=" + finalChunk
                        + " fileBytes=" + target.length());
            }
        } catch (Throwable failure) {
            if (state != null) {
                synchronized (state) { state.failure = failure; }
            }
            ExportLogStore.recordEvent("normal_playback_chunk_capture_failed="
                    + failure.getClass().getSimpleName());
            Log.e("ElevenReaderExport", "Could not persist normal playback audio chunk", failure);
        }
    }

    private static Object findOwningStreamingSession(Object collector) throws ReflectiveOperationException {
        Object current = collector;
        // WssStreamingSession$1$4 is nested inside an intermediate synthetic
        // class on some compiler builds. Walk the synthetic outer chain instead
        // of assuming collector.this$0 is the actual session.
        for (int depth = 0; depth < 6 && current != null; depth++) {
            if ("io.elevenlabs.data.services.WssStreamingSession".equals(
                    current.getClass().getName())) {
                return current;
            }
            Field outerField;
            try {
                outerField = findField(current.getClass(), "this$0");
            } catch (NoSuchFieldException noOuter) {
                return null;
            }
            outerField.setAccessible(true);
            Object outer = outerField.get(current);
            if (outer == current) return null;
            current = outer;
        }
        return null;
    }

    private static String describeChunkShape(Object value) {
        if (value == null) return "null";
        StringBuilder shape = new StringBuilder();
        try {
            Method[] methods = value.getClass().getMethods();
            int count = 0;
            for (Method method : methods) {
                if (method.getParameterTypes().length != 0) continue;
                String name = method.getName();
                if (!(name.startsWith("get") || name.startsWith("is"))) continue;
                if (count++ > 0) shape.append(',');
                shape.append(name);
                if (count >= 24) break;
            }
        } catch (Throwable ignored) {}
        shape.append(";fields=");
        try {
            Class<?> type = value.getClass();
            int count = 0;
            while (type != null && count < 24) {
                for (Field field : type.getDeclaredFields()) {
                    if (count++ > 0) shape.append(',');
                    shape.append(field.getName());
                    if (count >= 24) break;
                }
                type = type.getSuperclass();
            }
        } catch (Throwable ignored) {}
        String result = shape.toString();
        return result.length() > 700 ? result.substring(0, 700) : result;
    }

    /**
     * Adds non-content diagnostics for audio-bearing events that arrive without text
     * alignment. Never logs the encoded audio itself: only its encoding shape,
     * decoded byte count, container signature, moderation flag, and speaker shape.
     */
    private static String persistPendingUnalignedChunk(CaptureState state, Object chunk,
            String audio, boolean finalChunk, long offset) throws IOException {
        if (state == null || state.pendingDirectory == null || audio == null || audio.isEmpty()) {
            throw new IOException("Cannot preserve an empty or unavailable unaligned audio payload.");
        }
        if (!state.pendingDirectory.isDirectory() && !state.pendingDirectory.mkdirs()) {
            throw new IOException("Could not create the private pending-alignment directory.");
        }
        if (audio.length() > MAX_PENDING_ALIGNMENT_BYTES) {
            throw new IOException("Pending unaligned audio payload exceeds the 32 MiB safety limit; refusing to continue without preserving it.");
        }
        byte[] audioBytes = audio.getBytes("UTF-8");
        String audioHash = sha256(audioBytes);
        String fileName = offset + "-" + audioHash.substring(0, 16) + ".json";
        File target = new File(state.pendingDirectory, fileName);
        if (!target.isFile()) {
            long existingBytes = directoryFileBytes(state.pendingDirectory);
            if (existingBytes + audioBytes.length > MAX_PENDING_ALIGNMENT_BYTES) {
                throw new IOException("Pending unaligned audio storage reached its 32 MiB safety limit; refusing to continue rather than dropping this payload.");
            }
            JSONObject pending = new JSONObject();
            try {
                pending.put("characterOffset", offset);
                pending.put("audio", audio);
                pending.put("audioSha256", audioHash);
                pending.put("audioLength", audio.length());
                pending.put("isFinal", finalChunk);
                pending.put("moderatedText", safeInvokeNoArg(chunk, "isModeratedText"));
                Object speakers = safeInvokeNoArg(chunk, "getSpeakers");
                pending.put("speakersShape", speakers == null ? "null" : describeChunkShape(speakers));
            } catch (JSONException failure) {
                throw new IOException("Could not serialize pending unaligned audio metadata.", failure);
            }
            byte[] serialized = pending.toString().getBytes("UTF-8");
            if (existingBytes + serialized.length > MAX_PENDING_ALIGNMENT_BYTES) {
                throw new IOException("Pending unaligned audio storage reached its 32 MiB safety limit; no audio was discarded.");
            }
            File temporary = new File(state.pendingDirectory, fileName + ".tmp");
            try {
                try (FileOutputStream output = new FileOutputStream(temporary)) {
                    output.write(serialized);
                    output.getFD().sync();
                }
                moveReplacing(temporary, target);
            } finally {
                if (temporary.exists()) temporary.delete();
            }
            ExportLogStore.recordEvent("unaligned_audio_payload_preserved offset=" + offset
                    + " audioLength=" + audio.length() + " bytes=" + target.length()
                    + " sha256=" + audioHash);
        } else {
            ExportLogStore.recordEvent("unaligned_audio_payload_already_preserved offset=" + offset
                    + " sha256=" + audioHash);
        }
        return audioHash;
    }

    private static long directoryFileBytes(File directory) throws IOException {
        if (directory == null || !directory.isDirectory()) return 0L;
        File[] files = directory.listFiles();
        if (files == null) throw new IOException("Could not inspect pending unaligned audio storage.");
        long total = 0L;
        for (File file : files) {
            if (file.isFile()) {
                long length = file.length();
                if (length > 0L && total <= Long.MAX_VALUE - length) total += length;
            }
        }
        return total;
    }

    private static void resolvePendingUnalignedPayload(File pendingDirectory, long offset, String audio) {
        if (pendingDirectory == null || audio == null || !pendingDirectory.isDirectory()) return;
        String hash = sha256(audio.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        File pending = new File(pendingDirectory, offset + "-" + hash.substring(0, 16) + ".json");
        if (pending.isFile()) {
            if (pending.delete()) {
                ExportLogStore.recordEvent("unaligned_audio_payload_recovered_by_aligned_retry offset="
                        + offset + " sha256=" + hash);
            } else {
                ExportLogStore.recordEvent("unaligned_audio_payload_recovery_cleanup_failed offset=" + offset);
            }
        }
    }

    private static void cleanupPendingAlignmentPayloads(File bookDirectory, long start, long end) {
        File pendingDirectory = new File(bookDirectory, "pending-unaligned");
        File[] pending = pendingDirectory.listFiles();
        if (pending == null) return;
        int removed = 0;
        for (File file : pending) {
            if (!file.isFile() || !file.getName().endsWith(".json")) continue;
            int separator = file.getName().indexOf('-');
            if (separator <= 0) continue;
            try {
                long offset = Long.parseLong(file.getName().substring(0, separator));
                if (offset >= start && offset < end && file.delete()) removed++;
            } catch (NumberFormatException ignored) {}
        }
        if (removed > 0) {
            ExportLogStore.recordEvent("unaligned_audio_payloads_superseded_by_verified_chapter count="
                    + removed + " start=" + start + " end=" + end);
        }
    }

    private static String describeAlignmentlessPayload(Object chunk, Object audioValue) {
        StringBuilder result = new StringBuilder();
        Object moderated = safeInvokeNoArg(chunk, "isModeratedText");
        result.append("moderatedText=").append(moderated == null ? "unknown" : moderated);
        Object speakers = safeInvokeNoArg(chunk, "getSpeakers");
        result.append(" speakersType=")
                .append(speakers == null ? "null" : speakers.getClass().getSimpleName());
        if (speakers instanceof List) {
            List<?> speakerList = (List<?>) speakers;
            result.append(" speakersCount=").append(speakerList.size());
            if (!speakerList.isEmpty() && speakerList.get(0) != null) {
                Object firstSpeaker = speakerList.get(0);
                result.append(" firstSpeakerType=").append(firstSpeaker.getClass().getSimpleName())
                        .append(" firstSpeakerShape=").append(describeChunkShape(firstSpeaker));
            }
        } else if (speakers != null && speakers.getClass().isArray()) {
            result.append(" speakersCount=").append(java.lang.reflect.Array.getLength(speakers));
        }
        if (audioValue instanceof String) {
            String encoded = (String) audioValue;
            result.append(" base64Shape=")
                    .append(encoded.matches("[A-Za-z0-9+/=_\\r\\n-]+")
                            && encoded.replaceAll("\\s", "").length() % 4 != 1);
            if (encoded.length() > 64 * 1024) {
                result.append(" decodeSkipped=diagnostic-size-limit");
            } else {
                try {
                    byte[] decoded = Base64.decode(encoded, Base64.DEFAULT);
                    result.append(" decodedBytes=").append(decoded.length)
                            .append(" audioSignature=").append(describeAudioSignature(decoded));
                } catch (Throwable decodeFailure) {
                    result.append(" decodeError=").append(decodeFailure.getClass().getSimpleName());
                }
            }
        }
        String value = result.toString();
        return value.length() > 500 ? value.substring(0, 500) : value;
    }

    private static String describeAudioSignature(byte[] bytes) {
        if (bytes == null || bytes.length < 2) return "too-short";
        if (bytes.length >= 3 && bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') {
            return "id3";
        }
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        if (first == 0xff && (second & 0xe0) == 0xe0) return "mpeg-frame-sync";
        if (first == 'O' && second == 'g') return "ogg";
        if (bytes.length >= 4 && first == 'R' && second == 'I'
                && bytes[2] == 'F' && bytes[3] == 'F') return "riff";
        return "unknown";
    }

    private static Object safeInvokeNoArg(Object target, String methodName) {
        try {
            return target == null ? null : invokeNoArg(target, methodName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void reportExportStage(ExportProgressListener listener, String stage) {
        if (stage == null || stage.trim().isEmpty()) return;
        ExportLogStore.recordEvent("export_stage " + stage);
        if (listener != null) listener.onStage(stage);
    }

    private static void recordCaptureHookDiagnostic(String event) {
        // Deduplicate by event kind, not by total callback count: normal playback
        // may emit many "hook seen" events before a later tag/payload diagnostic.
        int separator = event == null ? -1 : event.indexOf(' ');
        String key = separator < 0 ? event : event.substring(0, separator);
        if (key != null && CAPTURE_HOOK_DIAGNOSTICS.add(key)) {
            ExportLogStore.recordEvent(event);
        }
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object invokeNoArg(Object target, String name) throws ReflectiveOperationException {
        if (target == null) throw new IllegalArgumentException("Cannot invoke " + name + " on null.");
        Method method = target.getClass().getMethod(name);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static Object fieldValue(Object target, String name) throws ReflectiveOperationException {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setFieldValue(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object createNoOpDependencyProvider(Object original, String fieldName,
            String dependencyInterfaceName, String label) throws ReflectiveOperationException {
        ClassLoader loader = original.getClass().getClassLoader();
        Class<?> dependencyType = Class.forName(dependencyInterfaceName, false, loader);
        Object dependency = java.lang.reflect.Proxy.newProxyInstance(
                loader, new Class<?>[]{dependencyType}, (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) return label;
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length > 0 && proxy == args[0];
                    return defaultProxyValue(method.getReturnType());
                });
        Field providerField = findField(original.getClass(), fieldName);
        Class<?> providerType = providerField.getType();
        return java.lang.reflect.Proxy.newProxyInstance(
                providerType.getClassLoader(), new Class<?>[]{providerType}, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) return dependency;
                    if ("toString".equals(method.getName())) return label + "Factory";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length > 0 && proxy == args[0];
                    return defaultProxyValue(method.getReturnType());
                });
    }

    private static Object createSilentSoundscapeIntentProvider(Object original)
            throws ReflectiveOperationException {
        ClassLoader loader = original.getClass().getClassLoader();
        Class<?> layersType = Class.forName(
                "io.elevenlabs.domain.model.smartsoundscape.SoundscapeLayers", false, loader);
        Constructor<?> layersConstructor = layersType.getDeclaredConstructor(
                boolean.class, boolean.class, boolean.class);
        layersConstructor.setAccessible(true);
        Object disabledLayers = layersConstructor.newInstance(false, false, false);

        Class<?> intentType = Class.forName(
                "io.elevenlabs.domain.model.smartsoundscape.SoundscapeIntent", false, loader);
        Constructor<?> intentConstructor = intentType.getDeclaredConstructor(boolean.class, layersType);
        intentConstructor.setAccessible(true);
        Object disabledIntent = intentConstructor.newInstance(false, disabledLayers);

        Class<?> intentProviderType = Class.forName(
                "io.elevenlabs.domain.services.player.SoundscapeIntentProvider", false, loader);
        Object silentIntentProvider = java.lang.reflect.Proxy.newProxyInstance(
                loader, new Class<?>[]{intentProviderType}, (proxy, method, args) -> {
                    if ("toString".equals(method.getName())) return "SilentSoundscapeIntentProvider";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length > 0 && proxy == args[0];
                    if ("soundscapeIntent".equals(method.getName())) return disabledIntent;
                    return defaultProxyValue(method.getReturnType());
                });
        Field providerField = findField(original.getClass(), "soundscapeIntentProvider");
        Class<?> providerType = providerField.getType();
        return java.lang.reflect.Proxy.newProxyInstance(
                providerType.getClassLoader(), new Class<?>[]{providerType}, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) return silentIntentProvider;
                    if ("toString".equals(method.getName())) return "SilentSoundscapeIntentProviderFactory";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return args != null && args.length > 0 && proxy == args[0];
                    return defaultProxyValue(method.getReturnType());
                });
    }

    private static Object defaultProxyValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    private static Object cloneStreamingService(Object original, Context context) throws IOException {
        if (original == null || !"io.elevenlabs.data.services.ReadsStreamingService".equals(
                original.getClass().getName())) {
            throw new IOException("ElevenReader's normal playback streaming service is not available yet.");
        }
        String[] names = {
                "appContext", "logger", "dispatcherFactory", "appCheckTokenService",
                "anonCaptchaTokenService", "mp3ChunkDurationExtractor", "streamingAPI",
                "analytics", "json", "playerVisibilityService", "exploreOriginService",
                "readsService", "voicesService", "connectivityService", "userConfigService",
                "soundscapeFrameSink", "soundscapeIntentProvider", "soundscapeDeliveryProvider"
        };
        Object[] arguments = new Object[names.length];
        try {
            for (int i = 0; i < names.length; i++) {
                arguments[i] = fieldValue(original, names[i]);
                if (arguments[i] == null) throw new IOException("Playback dependency is unavailable: " + names[i]);
            }
            // The WSS flow can open a separate soundscape socket. Supply a disabled
            // intent and a no-op frame sink so the isolated export captures narration
            // only and cannot emit ambient/soundscape audio.
            arguments[15] = createNoOpDependencyProvider(original, "soundscapeFrameSink",
                    "io.elevenlabs.domain.services.player.SoundscapeFrameSink", "SilentSoundscapeFrameSink");
            arguments[16] = createSilentSoundscapeIntentProvider(original);
            if (context != null && context.getApplicationContext() != null) {
                arguments[0] = context.getApplicationContext();
            }
            Constructor<?> constructor = null;
            List<String> constructorDiagnostics = new ArrayList<>();
            for (Constructor<?> candidate : original.getClass().getDeclaredConstructors()) {
                Class<?>[] parameterTypes = candidate.getParameterTypes();
                if (parameterTypes.length != arguments.length) continue;
                boolean compatible = true;
                for (int i = 0; i < parameterTypes.length; i++) {
                    Object argument = arguments[i];
                    if (argument == null || !parameterTypes[i].isInstance(argument)) {
                        compatible = false;
                        break;
                    }
                }
                constructorDiagnostics.add(candidate.toGenericString()
                        + " compatible=" + compatible);
                if (compatible) {
                    if (constructor != null) {
                        throw new IOException("ElevenReader exposes multiple compatible playback service constructors; refusing an ambiguous clone.");
                    }
                    constructor = candidate;
                }
            }
            if (constructor == null) {
                ExportLogStore.recordEvent("playback_service_constructor_mismatch fields="
                        + Arrays.toString(names) + " candidates=" + constructorDiagnostics);
                throw new IOException("Could not find a playback service constructor compatible with the captured ElevenReader dependencies.");
            }
            constructor.setAccessible(true);
            ExportLogStore.recordEvent("playback_service_constructor_verified parameters="
                    + Arrays.toString(constructor.getParameterTypes()));
            return constructor.newInstance(arguments);
        } catch (IOException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IOException("Could not create an isolated normal-playback streaming session.", failure);
        }
    }

            /**
     * One isolated playback session feeds a contiguous chapter range. Each
     * chapter is exported and checkpointed as soon as its final aligned
     * character arrives, so interruption only loses the in-flight chapter.
     */
    private static void captureAndExportRange(
            Object service, String readId, String voiceId, String wsBase, String expressiveness, List<ChapterRow> chapters,
            File chunkDirectory, File bookDirectory, File manifestFile,
            String bookTitle, String author, String narrator, String language, String genre,
            String publicationDate, String description, int totalChapters,
            java.util.SortedMap<Integer, ChapterResult> completed,
            ExportProgressListener progressListener, AtomicBoolean cancelSignal
    ) throws IOException {
        if (chapters == null || chapters.isEmpty()) return;
        if (chunkDirectory.exists()) deleteDirectoryTree(chunkDirectory);
        if (!chunkDirectory.mkdirs()) throw new IOException("Could not create playback range capture directory.");
        ChapterRow first = chapters.get(0);
        ChapterRow last = chapters.get(chapters.size() - 1);
        final long rangeStart = first.start;
        final long rangeEnd = last.end;
        final long rangeLength = rangeEnd - rangeStart;
        long sessionStart = rangeStart;
        int chapterCursor = 0;
        long lastReportedPosition = Long.MIN_VALUE;
        long lastReportAt = 0L;
        long lastUnalignedRetryOffset = Long.MIN_VALUE;
        int unalignedRetriesAtOffset = 0;
        reportExportStage(progressListener, "Preparing chapters "
                + (first.index + 1) + "–" + (last.index + 1) + " of " + totalChapters);
        if (progressListener != null) progressListener.onRangeStarted(rangeLength);
        ExportLogStore.recordEvent("chapter_range_prepared first=" + (first.index + 1)
                + " last=" + (last.index + 1) + " characters=" + rangeLength);

        // Long books use bounded normal-playback WSS sessions. A chapter may
        // span multiple windows; it is assembled only after all its characters
        // have verified audio coverage.
        while (sessionStart < rangeEnd) {
            if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
            long sessionEnd = Math.min(rangeEnd, sessionStart + MAX_CAPTURE_SESSION_CHARS);
            String tag = "m4b-export-" + UUID.randomUUID().toString();
            CaptureState state = new CaptureState(chunkDirectory,
                    new File(bookDirectory, "pending-unaligned"), sessionStart, sessionEnd);
            Object session = null;
            ACTIVE_STREAM_CAPTURES.put(tag, state);
            long sessionStartedAt = System.currentTimeMillis();
            long lastBottleneckSampleAt = sessionStartedAt;
            long idleWaitMs = 0L;
            long getNextChunkMs = 0L;
            long capturedUntil = sessionStart;
            try {
                reportExportStage(progressListener, "Connecting playback stream at character offset " + sessionStart);
                setFieldValue(service, "tag", tag);
                try { service.getClass().getMethod("setLoadingAllowed", boolean.class).invoke(service, true); }
                catch (Throwable ignored) {}
                Method open = service.getClass().getMethod("open", String.class, long.class, String.class);
                Uri.Builder streamUri = Uri.parse(wsBase).buildUpon()
                        .appendPath("v1").appendPath("reader").appendPath("reads")
                        .appendPath("stream").appendPath("v2").appendPath(readId)
                        .appendQueryParameter("read_id", readId)
                        .appendQueryParameter("offset", Long.toString(sessionStart))
                        .appendQueryParameter("voice_id", voiceId);
                if (expressiveness != null && !expressiveness.trim().isEmpty()) {
                    streamUri.appendQueryParameter("expressiveness", expressiveness);
                }
                String streamUrl = streamUri.build().toString();
                ExportLogStore.recordEvent("playback_stream_open_url_built voice_id_present=true expressiveness_present="
                        + (expressiveness != null && !expressiveness.trim().isEmpty()));
                session = open.invoke(service, streamUrl, sessionStart, readId);
                if (session == null) throw new IOException("ElevenReader did not open a playback stream.");
                reportExportStage(progressListener, "Playback stream connected; fetching audio for chapters "
                        + (first.index + 1) + "–" + (last.index + 1));
                ExportLogStore.recordEvent("playback_stream_connected offset=" + sessionStart
                        + " windowEnd=" + sessionEnd);
                try { service.getClass().getMethod("setLoadingAllowed", boolean.class).invoke(service, true); }
                catch (Throwable ignored) {}
                // ReadsStreamingService.open() creates the WSS session independently of
                // the service instance. On current ElevenReader builds its session tag
                // is not reliably copied from the service tag, so bind the private
                // capture identity directly to the returned session before any chunk
                // can be requested. The WSS collector reads this exact session field.
                try {
                    setFieldValue(session, "tag", tag);
                } catch (Throwable identityFailure) {
                    throw new IOException(
                            "Could not bind the isolated playback session to its audio capture.", identityFailure);
                }
                Object sessionTag = fieldValue(session, "tag");
                if (!tag.equals(String.valueOf(sessionTag))) {
                    throw new IOException("The isolated playback stream rejected its capture identity.");
                }
                ExportLogStore.recordEvent("playback_capture_identity_bound");
                Method hasMoreBytes = session.getClass().getMethod("hasMoreBytes");
                Method hasEnded = session.getClass().getMethod("hasEnded");
                Method getNextChunk = session.getClass().getMethod("getNextChunk");
                Method getError = session.getClass().getMethod("getError");
                while (true) {
                    if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
                    Object streamError = getError.invoke(session);
                    if (streamError instanceof Throwable) {
                        throw new IOException("ElevenReader playback stream failed.", (Throwable) streamError);
                    }
                    boolean hasBytes = Boolean.TRUE.equals(hasMoreBytes.invoke(session));
                    if (hasBytes) {
                        int chunksBefore;
                        synchronized (state) { chunksBefore = state.chunkCount; }
                        long getChunkStartedAt = System.currentTimeMillis();
                        getNextChunk.invoke(session);
                        getNextChunkMs += Math.max(0L, System.currentTimeMillis() - getChunkStartedAt);
                        int chunksAfter;
                        long nextOffset;
                        synchronized (state) {
                            chunksAfter = state.chunkCount;
                            nextOffset = state.nextPosition;
                        }
                        if (chunksAfter > chunksBefore) {
                            reportExportStage(progressListener, "Saved audio chunk " + chunksAfter
                                    + "; captured through character " + nextOffset);
                        }
                    }
                    Throwable captureFailure;
                    synchronized (state) {
                        captureFailure = state.failure;
                        capturedUntil = state.nextPosition;
                    }
                    if (captureFailure != null) {
                        String detail = captureFailure.getMessage();
                        throw new IOException("A playback audio chunk could not be saved"
                                + (detail == null || detail.trim().isEmpty() ? "." : ": " + detail),
                                captureFailure);
                    }
                    if (capturedUntil >= sessionEnd) break;
                    if (!hasBytes && Boolean.TRUE.equals(hasEnded.invoke(session))) {
                        throw new IOException("Playback stream ended before the requested character range was complete.");
                    }
                    if (!hasBytes) {
                        long idleStartedAt = System.currentTimeMillis();
                        if (idleStartedAt - sessionStartedAt > 6L * 60L * 60L * 1000L) {
                            throw new IOException("Playback generation timed out while capturing a character window.");
                        }
                        try { Thread.sleep(20L); }
                        catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Playback generation was interrupted.", interrupted);
                        } finally {
                            idleWaitMs += Math.max(0L, System.currentTimeMillis() - idleStartedAt);
                        }
                    }
                    long diagnosticNow = System.currentTimeMillis();
                    if (diagnosticNow - lastBottleneckSampleAt >= 30000L) {
                        int diagnosticChunks;
                        long diagnosticOffset;
                        long persistMs;
                        long persistBytes;
                        long audioChars;
                        synchronized (state) {
                            diagnosticChunks = state.chunkCount;
                            diagnosticOffset = state.nextPosition;
                            persistMs = state.totalPersistMs;
                            persistBytes = state.totalPersistBytes;
                            audioChars = state.totalAudioPayloadChars;
                        }
                        long elapsedMs = Math.max(1L, diagnosticNow - sessionStartedAt);
                        long advancedChars = Math.max(0L, diagnosticOffset - sessionStart);
                        ExportLogStore.recordEvent("playback_bottleneck_sample elapsedMs=" + elapsedMs
                                + " idleWaitMs=" + idleWaitMs
                                + " getNextChunkMs=" + getNextChunkMs
                                + " persistMs=" + persistMs
                                + " chunksSaved=" + diagnosticChunks
                                + " capturedChars=" + advancedChars
                                + " charsPerMinute=" + (advancedChars * 60000L / elapsedMs)
                                + " audioPayloadChars=" + audioChars
                                + " checkpointBytes=" + persistBytes
                                + " idlePercent=" + (idleWaitMs * 100L / elapsedMs)
                                + " receivePercent=" + (getNextChunkMs * 100L / elapsedMs)
                                + " persistPercent=" + (persistMs * 100L / elapsedMs));
                        lastBottleneckSampleAt = diagnosticNow;
                    }
                    if (progressListener != null) {
                        long now = System.currentTimeMillis();
                        if (capturedUntil != lastReportedPosition && now - lastReportAt >= 350L) {
                            progressListener.onRangeProgress(
                                    Math.max(0L, Math.min(rangeLength, capturedUntil - rangeStart)), rangeLength);
                            lastReportedPosition = capturedUntil;
                            lastReportAt = now;
                        }
                    }
                }
                synchronized (state) { capturedUntil = state.nextPosition; }
                if (capturedUntil <= sessionStart) {
                    throw new IOException("Playback session produced no character-aligned audio.");
                }
                long sessionElapsedMs = Math.max(1L, System.currentTimeMillis() - sessionStartedAt);
                ExportLogStore.recordEvent("playback_capture_window_complete chars="
                        + Math.min(rangeEnd, capturedUntil) + "/" + rangeEnd
                        + " chunks=" + state.chunkCount
                        + " elapsedMs=" + sessionElapsedMs
                        + " charsPerMinute=" + ((Math.max(0L, capturedUntil - sessionStart) * 60000L) / sessionElapsedMs)
                        + " idleWaitMs=" + idleWaitMs
                        + " getNextChunkMs=" + getNextChunkMs
                        + " persistMs=" + state.totalPersistMs
                        + " checkpointBytes=" + state.totalPersistBytes);
            } catch (IOException failure) {
                Throwable captureFailure = state == null ? null : state.failure;
                if (captureFailure instanceof UnalignedAudioChunkException) {
                    UnalignedAudioChunkException unaligned = (UnalignedAudioChunkException) captureFailure;
                    if (unaligned.offset != lastUnalignedRetryOffset) {
                        lastUnalignedRetryOffset = unaligned.offset;
                        unalignedRetriesAtOffset = 0;
                    }
                    if (unalignedRetriesAtOffset < MAX_ALIGNMENT_RETRIES_PER_OFFSET) {
                        unalignedRetriesAtOffset++;
                        sessionStart = unaligned.offset;
                        ExportLogStore.recordEvent("playback_alignment_retry offset=" + unaligned.offset
                                + " attempt=" + unalignedRetriesAtOffset
                                + " maxRetries=" + MAX_ALIGNMENT_RETRIES_PER_OFFSET
                                + " audioLength=" + unaligned.audioLength
                                + " sha256=" + unaligned.audioHash);
                        reportExportStage(progressListener, "Recovering missing audio alignment at character "
                                + unaligned.offset + " (retry " + unalignedRetriesAtOffset + ")");
                        continue;
                    }
                    failure = new IOException("Playback audio at character offset " + unaligned.offset
                            + " remained unaligned after " + MAX_ALIGNMENT_RETRIES_PER_OFFSET
                            + " retries. The unaligned audio is preserved privately; no unaligned audio was added to the M4B.",
                            unaligned);
                }
                ExportLogStore.recordEvent("playback_capture_window_failed start=" + sessionStart
                        + " end=" + sessionEnd + " error=" + failure.getClass().getSimpleName());
                throw failure;
            } catch (Throwable failure) {
                Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException
                        && ((java.lang.reflect.InvocationTargetException) failure).getCause() != null
                        ? ((java.lang.reflect.InvocationTargetException) failure).getCause() : failure;
                ExportLogStore.recordEvent("playback_capture_window_failed start=" + sessionStart
                        + " end=" + sessionEnd + " error=" + cause.getClass().getSimpleName());
                throw new IOException("Could not generate selected chapters through ElevenReader's normal playback stream.", cause);
            } finally {
                ACTIVE_STREAM_CAPTURES.remove(tag);
                try { service.getClass().getMethod("setLoadingAllowed", boolean.class).invoke(service, false); }
                catch (Throwable ignored) {}
                if (session != null) {
                    try { session.getClass().getMethod("close").invoke(session); }
                    catch (Throwable ignored) {}
                }
            }

            // A final chunk can cross the window boundary. Resume from its
            // aligned end so the next session cannot duplicate or skip text.
            sessionStart = Math.min(rangeEnd, capturedUntil);
            while (chapterCursor < chapters.size() && chapters.get(chapterCursor).end <= sessionStart) {
                ChapterRow currentChapter = chapters.get(chapterCursor);
                reportExportStage(progressListener, "Building chapter " + (currentChapter.index + 1)
                        + ": " + currentChapter.title);
                ExportLogStore.recordEvent("chapter_audio_build_started chapter=" + (currentChapter.index + 1)
                        + " title=" + currentChapter.title);
                List<ChunkFile> chunks = listChunks(chunkDirectory);
                ChapterResult result = exportChapter(bookDirectory, currentChapter, chunks, cancelSignal);
                reportExportStage(progressListener, "Verifying chapter " + (currentChapter.index + 1)
                        + ": " + currentChapter.title);
                writeChapterSidecar(bookDirectory, result);
                cleanupPendingAlignmentPayloads(bookDirectory, currentChapter.start, currentChapter.end);
                completed.put(currentChapter.index, result);
                ExportLogStore.recordEvent("chapter_checkpoint_verified chapter=" + (currentChapter.index + 1)
                        + " title=" + currentChapter.title + " bytes=" + result.bytes
                        + " sha256=" + result.sha256 + " durationMs=" + result.durationMs);
                if (completed.size() % 50 == 0 || completed.size() == totalChapters) {
                    writeManifest(manifestFile, bookTitle, author, narrator, language, genre,
                            publicationDate, description, readId, voiceId, totalChapters, completed);
                }
                if (progressListener != null) progressListener.onProgress(completed.size(), totalChapters);
                chapterCursor++;
                if (chapterCursor < chapters.size()) pruneChunksBefore(chunkDirectory, chapters.get(chapterCursor).start);
            }
        }
        if (chapterCursor != chapters.size()) {
            throw new IOException("Playback capture finished before all selected chapter boundaries were covered.");
        }
        reportExportStage(progressListener, "All chapters in this range are verified");
        if (progressListener != null) progressListener.onRangeProgress(rangeLength, rangeLength);
        deleteDirectoryTree(chunkDirectory);
    }

    /** Retain the last chunk at/before the next chapter start and every later chunk. */
    private static void pruneChunksBefore(File directory, long nextChapterStart) throws IOException {
        List<ChunkFile> chunks = listChunks(directory);
        if (chunks.size() < 3) return;
        int keepFrom = 0;
        for (int i = 0; i < chunks.size(); i++) {
            if (chunks.get(i).position <= nextChapterStart) keepFrom = i;
            else break;
        }
        for (int i = 0; i < keepFrom; i++) {
            File file = chunks.get(i).file;
            if (file.exists() && !file.delete()) {
                throw new IOException("Could not prune a completed playback chunk checkpoint.");
            }
        }
    }

    private static void deleteDirectoryTree(File directory) {
        if (directory == null || !directory.exists()) return;
        File[] children = directory.listFiles();
        if (children != null) for (File child : children) deleteDirectoryTree(child);
        directory.delete();
    }


    /** Receives the real Activity from the target app's MainActivity lifecycle. */
    public static void setActivity(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        // onCreate entry can run before Activity.super.onCreate(). Only capture
        // the instance here; setCurrentReadMeta() triggers deferred work once the
        // Compose player content is available and the Activity is initialized.
        activityReference = new WeakReference<>(activity);
        // Clean up any persisted jobs from the previous WorkManager exporter
        // before Android can dispatch them into the obsolete worker path.
        cancelLegacyWorkManagerExports(activity.getApplicationContext());
    }

    private static Activity getCurrentActivity() {
        Activity activity = activityReference.get();
        return activity == null || activity.isFinishing() ? null : activity;
    }

    public static void setCurrentReadMeta(Object readMeta) {
        if (readMeta == null || !hasReadMetaShape(readMeta)) return;
        currentReadMeta = readMeta;
        Activity activity = getCurrentActivity();
        registerLifecycleCallbacks(activity);
        tryAutoExport(activity);
    }

    /**
     * Register against the actual Application lifecycle instead of fingerprinting
     * androidx.activity.ComponentActivity.onResume, which is inherited and may
     * not exist as a concrete method in the target APK's DEX.
     */
    private static void registerLifecycleCallbacks(Activity activity) {
        if (activity == null || lifecycleCallbacksRegistered) return;
        synchronized (OfflineAudioExportBridge.class) {
            if (lifecycleCallbacksRegistered) return;
            Application application = activity.getApplication();
            if (application == null) return;
            application.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(Activity a, Bundle state) {}
                @Override public void onActivityStarted(Activity a) {}
                @Override public void onActivityResumed(Activity a) {
                    if (a.getApplication() == application) tryAutoExport(a);
                }
                @Override public void onActivityPaused(Activity a) {}
                @Override public void onActivityStopped(Activity a) {}
                @Override public void onActivitySaveInstanceState(Activity a, Bundle state) {}
                @Override public void onActivityDestroyed(Activity a) {}
            });
            lifecycleCallbacksRegistered = true;
        }
    }

    public static void onActivityResumed() {
        tryAutoExport(getCurrentActivity());
    }

                private static void tryAutoExport(Activity activity) {
        tryAutoExport(activity, false);
    }

    private static void tryAutoExport(Activity activity, boolean replaceExisting) {
        if (activity == null || activity.isFinishing() || streamingServiceRef == null) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        reconcileInterruptedUserInitiatedExport(activity.getApplicationContext(), preferences);
        // Automatic lifecycle recovery must never override an explicit user cancel or
        // a failed request. Only the Resume action clears this latch.
        if (!preferences.getBoolean(PREF_PENDING, false)
                || preferences.getBoolean(PREF_PAUSED, false)
                || preferences.getBoolean(PREF_UIDT_CANCEL_REQUESTED, false)
                || "PAUSED".equals(preferences.getString(PREF_UIDT_STATE, ""))
                || "FAILED".equals(preferences.getString(PREF_UIDT_STATE, ""))) {
            return;
        }
        String requestPath = preferences.getString(PREF_REQUEST_PATH, null);
        String workName = preferences.getString(PREF_WORK_NAME, null);
        if (requestPath == null || workName == null || !new File(requestPath).isFile()) return;
        try {
            enqueueExportWork(activity.getApplicationContext(), new File(requestPath), workName, replaceExisting);
        } catch (Throwable failure) {
            ExportLogStore.recordEvent("pending_export_requeue_failed=" + failure.getClass().getSimpleName());
        }
    }

        private static void resumePendingExport(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String requestPath = preferences.getString(PREF_REQUEST_PATH,
                preferences.getString(PREF_LAST_CHECKPOINT_REQUEST, null));
        String workName = preferences.getString(PREF_WORK_NAME,
                preferences.getString(PREF_LAST_CHECKPOINT_WORK_NAME, null));
        if (requestPath == null || workName == null || !new File(requestPath).isFile()) {
            showExportStartOptions(activity);
            return;
        }
        new Thread(() -> {
            try {
                int uidtJobId = preferences.getInt(PREF_UIDT_JOB_ID, -1);
                if (isUserInitiatedExportActive(activity.getApplicationContext(), preferences, uidtJobId)) {
                    activity.runOnUiThread(() -> Toast.makeText(activity,
                            "The audiobook export is already queued or running.", Toast.LENGTH_SHORT).show());
                    return;
                }
                // Resume means continue generation, not remain in assemble-only mode.
                JSONObject resumeRequest = new JSONObject(readUtf8(new File(requestPath)));
                if (resumeRequest.optBoolean("assembleOnly", false)) {
                    resumeRequest.put("assembleOnly", false);
                    File resumeFile = new File(requestPath);
                    File temporary = new File(resumeFile.getParentFile(), resumeFile.getName() + ".tmp");
                    try (FileOutputStream output = new FileOutputStream(temporary)) {
                        output.write(resumeRequest.toString().getBytes("UTF-8"));
                        output.getFD().sync();
                    }
                    moveReplacing(temporary, resumeFile);
                }
                JSONObject resumeMetadata = new JSONObject(readUtf8(new File(requestPath)));
                preferences.edit().putBoolean(PREF_PENDING, true)
                        .putString(PREF_REQUEST_PATH, requestPath)
                        .putString(PREF_WORK_NAME, workName)
                        .putString(PREF_READ_ID, resumeMetadata.optString("readId", ""))
                        .putString(PREF_VOICE_ID, resumeMetadata.optString("voiceId", ""))
                        .putBoolean(PREF_PAUSED, false)
                        .putBoolean(PREF_UIDT_CANCEL_REQUESTED, false)
                        .putInt(PREF_UIDT_GENERATION,
                                preferences.getInt(PREF_UIDT_GENERATION, 0) + 1)
                        .remove(PREF_PAUSED_READ_ID).remove(PREF_PAUSED_VOICE_ID).commit();
                enqueueExportWork(activity.getApplicationContext(), new File(requestPath), workName, true);
                activity.runOnUiThread(() -> Toast.makeText(activity,
                        "Resuming from verified chapter checkpoints.", Toast.LENGTH_LONG).show());
            } catch (Throwable failure) {
                activity.runOnUiThread(() -> {
                    if (activity.isFinishing()) return;
                    new AlertDialog.Builder(activity).setTitle("Could not resume export")
                            .setMessage(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                            .setPositiveButton("OK", null).show();
                });
            }
        }, "ElevenReader-Export-Resume").start();
    }

    private static void persistPendingExport(Context context, String readId, String voiceId) {
        autoExportReadId = readId;
        autoExportVoiceId = voiceId;
        autoExportPending = readId != null;
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(PREF_PENDING, autoExportPending)
                .putString(PREF_READ_ID, readId)
                .putString(PREF_VOICE_ID, voiceId)
                .putBoolean(PREF_PAUSED, false)
                .remove(PREF_PAUSED_READ_ID)
                .remove(PREF_PAUSED_VOICE_ID)
                .apply();
    }

    /**
     * A failed export must pause only the exact book/voice pair that failed.
     * Older builds stored one global boolean; bind that legacy state to the
     * currently persisted request so it cannot block unrelated books.
     */
    private static boolean isPausedFor(SharedPreferences preferences, String readId, String voiceId) {
        if (!preferences.getBoolean(PREF_PAUSED, false)) return false;
        String pausedReadId = preferences.getString(PREF_PAUSED_READ_ID, null);
        String pausedVoiceId = preferences.getString(PREF_PAUSED_VOICE_ID, null);
        if (pausedReadId == null || pausedVoiceId == null) {
            pausedReadId = preferences.getString(PREF_READ_ID, null);
            pausedVoiceId = preferences.getString(PREF_VOICE_ID, null);
        }
        return readId != null && voiceId != null
                && readId.equals(pausedReadId) && voiceId.equals(pausedVoiceId);
    }

    private static void clearPendingExport(Context context, File requestFile) {
        if (context == null || requestFile == null) return;
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String savedPath = preferences.getString(PREF_REQUEST_PATH, null);
        if (savedPath == null || !savedPath.equals(requestFile.getAbsolutePath())) return;
        clearPendingExport(context);
    }

    private static void clearPendingExport(Context context) {
        autoExportPending = false;
        autoExportReadId = null;
        autoExportVoiceId = null;
        if (context != null) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .remove(PREF_PENDING).remove(PREF_READ_ID).remove(PREF_VOICE_ID).remove(PREF_PAUSED)
                    .remove(PREF_PAUSED_READ_ID).remove(PREF_PAUSED_VOICE_ID)
                    .remove(PREF_REQUEST_PATH).remove(PREF_WORK_NAME).apply();
        }
    }

    /** Forwards normal actions, offers one-tap download-and-export, and intercepts removal. */
        /** Leave ElevenReader's native download actions untouched; export is started from its settings row. */
        /** Routes the player Download action to the independent M4B exporter, never OfflineReadsService. */
    public static Object dispatchDownloadAction(Object callback, Object action) {
        String actionName = action instanceof Enum
                ? ((Enum<?>) action).name()
                : String.valueOf(action);
        Activity activity = getCurrentActivity();
        if ("DOWNLOAD".equals(actionName) || "RETRY_DOWNLOAD".equals(actionName)) {
            ExportLogStore.recordEvent("m4b_export_download_action_received");
            if (activity != null && !activity.isFinishing()) {
                showExportStartOptions(activity);
            } else {
                ExportLogStore.recordEvent("m4b_export_download_action_without_activity");
            }
            return unitValue();
        }
        if ("CANCEL_DOWNLOAD".equals(actionName)) {
            if (activity != null && !activity.isFinishing()) cancelExport(activity);
            return unitValue();
        }
        return invokeOriginalCallback(callback, action);
    }

        /**
     * Learn the real playback endpoint and expressiveness from an ordinary WSS
     * session before checking whether the session belongs to an export. The
     * background job cannot safely invent the host or playback settings.
     */
    private static void captureNormalPlaybackStreamConfiguration(Object session) {
        try {
            Object rawUri = fieldValue(session, "uri");
            if (rawUri == null) return;
            Uri uri = rawUri instanceof Uri ? (Uri) rawUri : Uri.parse(String.valueOf(rawUri));
            if (!uri.isHierarchical()) return;
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || host.isEmpty()) return;
            String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
            if (!"ws".equals(normalizedScheme) && !"wss".equals(normalizedScheme)
                    && !"http".equals(normalizedScheme) && !"https".equals(normalizedScheme)) return;
            // Rebuild authority from host + port; never persist user-info credentials.
            String authority = host.indexOf(':') >= 0 && !host.startsWith("[")
                    ? "[" + host + "]" : host;
            if (uri.getPort() >= 0) authority += ":" + uri.getPort();
            String wsBase = normalizedScheme + "://" + authority;
            String expressiveness = uri.getQueryParameter("expressiveness");
            Activity activity = getCurrentActivity();
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
            String readId = uri.getQueryParameter("read_id");
            if (readId == null || readId.trim().isEmpty()) {
                List<String> pathSegments = uri.getPathSegments();
                for (int i = 0; i + 1 < pathSegments.size(); i++) {
                    if ("v2".equals(pathSegments.get(i))) {
                        readId = pathSegments.get(i + 1);
                        break;
                    }
                }
            }
            if (readId == null || readId.trim().isEmpty()) readId = readIdOf(currentReadMeta);
            if (readId == null || readId.trim().isEmpty()) return;
            String configKey = readId + "|" + wsBase + "|" + String.valueOf(expressiveness);
            if (configKey.equals(lastPersistedPlaybackConfig)) return;
            SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            SharedPreferences.Editor editor = preferences.edit()
                    .putString(PREF_STREAM_WS_BASE, wsBase)
                    .putString(PREF_STREAM_READ_ID, readId);
            if (expressiveness == null || expressiveness.trim().isEmpty()) {
                editor.remove(PREF_STREAM_EXPRESSIVENESS);
            } else {
                editor.putString(PREF_STREAM_EXPRESSIVENESS, expressiveness);
            }
            if (editor.commit()) {
                lastPersistedPlaybackConfig = configKey;
                ExportLogStore.recordEvent("normal_playback_stream_config_saved scheme="
                        + normalizedScheme + " expressiveness_present="
                        + (expressiveness != null && !expressiveness.isEmpty()));
            }
        } catch (Throwable failure) {
            recordCaptureHookDiagnostic("normal_playback_stream_config_capture_failed="
                    + failure.getClass().getSimpleName());
        }
    }

    private static JSONObject buildExportRequest(Object readMeta, ExportSelection selection)
            throws IOException, JSONException {
        try {
            String readId = readIdOf(readMeta);
            String title = (String) readMeta.getClass().getMethod("getTitle").invoke(readMeta);
            String voiceId = lastUsedVoiceIdOf(readMeta);
            boolean drm = ((Boolean) readMeta.getClass().getMethod("getUseDrm").invoke(readMeta)).booleanValue();
            if (drm) throw new IOException("DRM-protected books cannot be exported.");
            if (readId == null || readId.trim().isEmpty() || voiceId == null || voiceId.trim().isEmpty()) {
                throw new IOException("A book ID and selected playback voice are required.");
            }
            Object chapterValue = readMeta.getClass().getMethod("getChapters").invoke(readMeta);
            if (!(chapterValue instanceof List)) throw new IOException("ElevenReader chapter metadata is unavailable.");
            JSONArray chapters = new JSONArray();
            for (Object chapter : (List<?>) chapterValue) {
                JSONObject row = new JSONObject();
                row.put("index", ((Number) chapter.getClass().getMethod("getIndex").invoke(chapter)).intValue());
                row.put("title", chapter.getClass().getMethod("getChapterName").invoke(chapter));
                row.put("startingCharOffset", ((Number) chapter.getClass().getMethod("getStartingCharOffset").invoke(chapter)).longValue());
                row.put("charCount", ((Number) chapter.getClass().getMethod("getCharCount").invoke(chapter)).longValue());
                chapters.put(row);
            }
            JSONObject request = new JSONObject();
            request.put("readId", readId);
            request.put("voiceId", voiceId);
            request.put("title", title == null ? "ElevenReader audiobook" : title);
            request.put("author", stringGetter(readMeta, "getAuthor"));
            request.put("narrator", listGetter(readMeta, "getNarrators"));
            request.put("language", stringGetter(readMeta, "getLanguage"));
            request.put("genre", listGetter(readMeta, "getGenre"));
            request.put("publicationDate", stringGetter(readMeta, "getPublicationDate"));
            request.put("description", stringGetter(readMeta, "getDescription"));
            request.put("coverUrl", coverUrlOf(readMeta));
            request.put("chapters", chapters);
            request.put("selectionKey", selection == null ? "all" : selection.key);
            JSONArray selected = new JSONArray();
            if (selection != null && selection.chapters != null) {
                List<Integer> ordered = new ArrayList<>(selection.chapters);
                Collections.sort(ordered);
                for (Integer index : ordered) selected.put(index);
            }
            request.put("selectedChapterIndices", selected);
            return request;
        } catch (IOException | JSONException failure) {
            throw failure;
        } catch (ReflectiveOperationException failure) {
            throw new IOException("Could not read the selected book's export metadata.", failure);
        }
    }

    private static String workNameFor(String readId, String selectionKey) {
        return "elevenreader-m4b-export";
    }

    private static boolean isUserInitiatedExportActive(Context context,
                                                               SharedPreferences preferences,
                                                               int jobId) {
        if (context == null || preferences == null || jobId < 0
                || preferences.getBoolean(PREF_UIDT_CANCEL_REQUESTED, false)) return false;
        try {
            JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler != null && scheduler.getPendingJob(jobId) != null) return true;
        } catch (Throwable ignored) {}
        if (!preferences.getBoolean(PREF_UIDT_RUNNING, false)) return false;
        int ownerPid = preferences.getInt(PREF_UIDT_PROCESS_ID, -1);
        if (ownerPid != android.os.Process.myPid()) return false;
        long heartbeat = preferences.getLong(PREF_UIDT_HEARTBEAT, 0L);
        return heartbeat > 0L && System.currentTimeMillis() - heartbeat <= 60_000L;
    }

    /**
     * A Task Manager stop kills the process without calling JobService.onStopJob.
     * A persisted PID lets the next app launch distinguish that from a still-live
     * job; pending jobs are left alone so system recovery can restart them.
     */
    private static void reconcileInterruptedUserInitiatedExport(Context context,
                                                                 SharedPreferences preferences) {
        if (Build.VERSION.SDK_INT < 34 || context == null || preferences == null
                || !"RUNNING".equals(preferences.getString(PREF_UIDT_STATE, ""))) return;
        int jobId = preferences.getInt(PREF_UIDT_JOB_ID, -1);
        if (isUserInitiatedExportActive(context, preferences, jobId)) return;
        preferences.edit().putBoolean(PREF_UIDT_RUNNING, false)
                .putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)
                .putBoolean(PREF_PAUSED, true)
                .putLong(PREF_UIDT_HEARTBEAT, 0L)
                .putInt(PREF_UIDT_PROCESS_ID, -1)
                .putString(PREF_UIDT_STATE, "PAUSED")
                .putString(PREF_UIDT_STAGE, "Android stopped the export. Resume manually to continue from verified chapters.")
                .commit();
        ExportLogStore.recordEvent("uidt_export_interrupted_process_death_marked_paused");
    }

    public static void cancelExportFromNotification(Context context) {
        if (context == null) return;
        if (Build.VERSION.SDK_INT >= 34) cancelUserInitiatedExport(context);
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        preferences.edit().putBoolean(PREF_PAUSED, true).commit();
        markExportPaused(context, null, null);
        ExportLogStore.recordEvent("uidt_export_cancelled_from_notification");
    }

    /**
     * Android 14+ user-initiated data-transfer jobs avoid the long-running JobScheduler
     * quotas that can interrupt WorkManager foreground workers on Android 16+.
     * ElevenReader audio is generated through a user-requested network WSS session,
     * so this job is explicitly user initiated and requires an active network.
     */
    private static synchronized void scheduleUserInitiatedExport(Context context, File requestFile,
                                                     String workName, boolean replace) throws IOException {
        if (Build.VERSION.SDK_INT < 34) throw new IOException("User-initiated transfer jobs require Android 14 or newer.");
        JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) throw new IOException("Android JobScheduler is unavailable.");
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!replace && preferences.getBoolean(PREF_UIDT_CANCEL_REQUESTED, false)) {
            ExportLogStore.recordEvent("uidt_export_auto_schedule_blocked_user_cancel");
            throw new IOException("This export was cancelled. Choose Resume to start it again.");
        }
        int generation = preferences.getInt(PREF_UIDT_GENERATION, 0);
        int jobId = 10000 + ((requestFile.getName().hashCode()
                ^ (generation * 0x9e3779b9)) & 0x3fffffff);
        int previousJobId = preferences.getInt(PREF_UIDT_JOB_ID, -1);
        if (previousJobId == jobId && isUserInitiatedExportActive(context, preferences, jobId)) return;
        if (previousJobId >= 0 && previousJobId != jobId
                && isUserInitiatedExportActive(context, preferences, previousJobId)) {
            ExportLogStore.recordEvent("uidt_export_schedule_blocked_active_job previous_id=" + previousJobId
                    + " requested_id=" + jobId);
            throw new IOException("Another audiobook export is already running. Resume or cancel it before starting a new export.");
        }
        PersistableBundle extras = new PersistableBundle();
        extras.putString(UIDT_KEY_REQUEST_PATH, requestFile.getAbsolutePath());
        extras.putString(UIDT_KEY_WORK_NAME, workName);
        SharedPreferences.Editor scheduleEditor = preferences.edit()
                .putInt(PREF_UIDT_JOB_ID, jobId)
                .putBoolean(PREF_UIDT_RUNNING, false)
                .putLong(PREF_UIDT_HEARTBEAT, 0L)
                .putInt(PREF_UIDT_PROCESS_ID, -1)
                .putString(PREF_UIDT_STATE, "ENQUEUED")
                .putString(PREF_UIDT_STAGE, "Waiting for network")
                .putInt("uidt_attempt", 0)
                .remove(PREF_UIDT_ERROR);
        // Automatic recovery must preserve a concurrent user-cancel latch. Only
        // an explicit user action (new export or Resume) may clear that latch.
        if (replace) scheduleEditor.putBoolean(PREF_UIDT_CANCEL_REQUESTED, false);
        boolean saved = scheduleEditor.commit();
        if (!saved) throw new IOException("Could not persist the user-initiated export job.");
        // Never cancel an active export to make room for a different request.
        // A stale, inactive JobScheduler entry may be cleaned up safely.
        if (previousJobId >= 0 && previousJobId != jobId) scheduler.cancel(previousJobId);
        JobInfo info = UserInitiatedJobApi34.build(context, jobId, extras);
        int result = scheduler.schedule(info);
        if (result != JobScheduler.RESULT_SUCCESS) {
            preferences.edit().putString(PREF_UIDT_STATE, "FAILED")
                    .putString(PREF_UIDT_ERROR, "Android rejected the user-initiated export job. Start the export while ElevenReader is visible.")
                    .commit();
            throw new IOException("Android could not schedule the user-initiated export. Keep ElevenReader visible and try again.");
        }
        ExportLogStore.recordEvent("uidt_export_job_scheduled id=" + jobId);
    }

    private static synchronized void cancelUserInitiatedExport(Context context) {
        if (context == null) return;
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int jobId = preferences.getInt(PREF_UIDT_JOB_ID, -1);
        if (Build.VERSION.SDK_INT >= 34) {
            // Persist the user pause and scheduler cancellation latch atomically.
            // Previously PREF_PAUSED was written by a second caller after cancelling
            // JobScheduler; an Activity resume in that gap could enqueue the same
            // request and clear uidt_cancel_requested again.
            preferences.edit().putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)
                    .putBoolean(PREF_PAUSED, true)
                    .putBoolean(PREF_UIDT_RUNNING, false)
                    .putLong(PREF_UIDT_HEARTBEAT, 0L)
                    .putInt(PREF_UIDT_PROCESS_ID, -1)
                    .putString(PREF_UIDT_STATE, "PAUSED")
                    .putString(PREF_UIDT_STAGE, "Export paused; verified chapters are kept.")
                    .commit();
            JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler != null) {
                if (jobId >= 0) scheduler.cancel(jobId);
                try {
                    List<JobInfo> pending = scheduler.getAllPendingJobs();
                    ComponentName ownedService = new ComponentName(context, PlaybackExportJobService.class);
                    for (JobInfo info : pending) {
                        if (ownedService.equals(info.getService())) scheduler.cancel(info.getId());
                    }
                } catch (Throwable failure) {
                    ExportLogStore.recordEvent("uidt_export_legacy_job_cancel_failed="
                            + failure.getClass().getSimpleName());
                }
            }
        }
        cancelLegacyWorkManagerExports(context);
    }

    /** Early-startup entry point used before any persisted legacy job can run. */
    public static void cancelLegacyWorkManagerJobs(Context context) {
        cancelLegacyWorkManagerExports(context);
    }

    /**
     * Cancel only old WorkManager jobs created by this patch. WorkManager's
     * database maps our worker class to its scheduled job IDs; other
     * ElevenReader WorkManager tasks are deliberately left untouched.
     */
    private static void cancelLegacyWorkManagerExports(Context context) {
        try {
            File databaseFile = context.getDatabasePath("androidx.work.workdb");
            if (databaseFile == null || !databaseFile.isFile()) return;
            Set<String> exportWorkIds = new HashSet<>();
            SQLiteDatabase database = SQLiteDatabase.openDatabase(
                    databaseFile.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            try {
                try (Cursor cursor = database.rawQuery(
                        "SELECT id FROM WorkSpec WHERE worker_class_name = ?",
                        new String[]{"app.elevenreader.extension.PlaybackExportWorker"})) {
                    while (cursor.moveToNext()) exportWorkIds.add(cursor.getString(0));
                }
            } finally {
                database.close();
            }
            if (exportWorkIds.isEmpty()) return;
            JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return;
            for (JobInfo info : scheduler.getAllPendingJobs()) {
                ComponentName service = info.getService();
                if (service == null || !"androidx.work.impl.background.systemjob.SystemJobService"
                        .equals(service.getClassName())) continue;
                String workSpecId = info.getExtras() == null
                        ? null : info.getExtras().getString("EXTRA_WORK_SPEC_ID");
                if (workSpecId != null && exportWorkIds.contains(workSpecId)) {
                    scheduler.cancel(info.getId());
                    ExportLogStore.recordEvent("legacy_workmanager_export_job_cancelled");
                }
            }
        } catch (Throwable failure) {
            ExportLogStore.recordEvent("legacy_workmanager_export_cancel_failed="
                    + failure.getClass().getSimpleName());
        }
    }

    public static void markExportFailed(Context context, String message) {
        if (context == null) return;
        String safeMessage = message == null || message.trim().isEmpty()
                ? "Audiobook export failed." : message;
        try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(PREF_PAUSED, true)
                    .putBoolean(PREF_UIDT_RUNNING, false)
                    .putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)
                    .putLong(PREF_UIDT_HEARTBEAT, 0L)
                    .putInt(PREF_UIDT_PROCESS_ID, -1)
                    .putString(PREF_UIDT_STATE, "FAILED")
                    .putString(PREF_UIDT_STAGE, "Export failed; verified chapter checkpoints are kept.")
                    .putString(PREF_UIDT_ERROR, safeMessage)
                    .commit();
        } catch (Throwable failure) {
            ExportLogStore.recordException("Could not persist failed export state", failure);
        }
    }

    @android.annotation.TargetApi(34)
    private static final class UserInitiatedJobApi34 {
        static JobInfo build(Context context, int jobId, PersistableBundle extras) {
            return new JobInfo.Builder(jobId,
                    new ComponentName(context, PlaybackExportJobService.class))
                    .setUserInitiated(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setBackoffCriteria(30L * 1000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .setExtras(extras)
                    .build();
        }
    }

    private static void enqueueExportWork(Context context, File requestFile, String workName, boolean replace) {
        if (context == null || requestFile == null || !requestFile.isFile()
                || workName == null || workName.trim().isEmpty()) {
            throw new IllegalArgumentException("The saved export request is unavailable.");
        }
        // The supported target is Android 14+ and uses JobScheduler's user-initiated
        // data-transfer execution path. Do not fall back to WorkManager: its AAR
        // resources cannot be merged reliably into a Morphe extension, and the old
        // fallback caused a host-resource getBoolean() crash on this device.
        if (Build.VERSION.SDK_INT < 34) {
            throw new IllegalStateException(
                    "Background audiobook export requires Android 14 or newer on this build.");
        }
        try {
            scheduleUserInitiatedExport(context.getApplicationContext(), requestFile, workName, replace);
        } catch (IOException failure) {
            throw new IllegalStateException(failure.getMessage(), failure);
        }
    }

    public static boolean isPlaybackServiceAvailable() {
        return streamingServiceRef != null;
    }

    /**
     * Reacquire the singleton playback service from ElevenReader's Hilt component.
     * This lets a JobScheduler retry resume after Android recreates the app process,
     * without requiring the user to reopen the reader or recreate its ViewModel.
     */
    public static boolean ensurePlaybackServiceAvailable(Context context) {
        if (streamingServiceRef != null) return true;
        if (context == null) return false;
        try {
            Object application = context.getApplicationContext();
            Object component = invokeNoArg(application, "generatedComponent");
            if (component == null) {
                Object manager = invokeNoArg(application, "componentManager");
                component = invokeNoArg(manager, "generatedComponent");
            }
            Object provider = fieldValue(component, "readsStreamingServiceProvider");
            Object service = invokeNoArg(provider, "get");
            if (service != null && "io.elevenlabs.data.services.ReadsStreamingService".equals(
                    service.getClass().getName())) {
                streamingServiceRef = service;
                return true;
            }
        } catch (Throwable ignored) {}
        return streamingServiceRef != null;
    }

        public static void markExportPaused(Context context, File requestFile, String readId, String voiceId) {
        if (context == null || requestFile == null) return;
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String savedPath = preferences.getString(PREF_REQUEST_PATH, null);
        if (savedPath == null || !savedPath.equals(requestFile.getAbsolutePath())) return;
        markExportPaused(context, readId, voiceId);
    }

    public static void markExportPaused(Context context, String readId, String voiceId) {
        if (context == null) return;
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (readId == null) readId = preferences.getString(PREF_READ_ID, null);
        if (voiceId == null) voiceId = preferences.getString(PREF_VOICE_ID, null);
        preferences.edit()
                .putBoolean(PREF_PAUSED, true)
                .putString(PREF_PAUSED_READ_ID, readId)
                .putString(PREF_PAUSED_VOICE_ID, voiceId)
                .apply();
    }

    public static void cancelExport(Activity activity) {
        if (activity == null) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        cancelUserInitiatedExport(activity.getApplicationContext());
        preferences.edit().putBoolean(PREF_PAUSED, true)
                .putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)
                .putBoolean(PREF_UIDT_RUNNING, false)
                .putLong(PREF_UIDT_HEARTBEAT, 0L)
                .putString(PREF_UIDT_STATE, "PAUSED")
                .putString(PREF_UIDT_STAGE, "Export paused; verified chapters are kept.")
                .commit();
        ExportLogStore.recordEvent("uidt_export_cancel_requested_from_dashboard");
        Toast.makeText(activity, "Export stopped. Completed chapter checkpoints are kept; it will not restart until you choose Resume.", Toast.LENGTH_LONG).show();
    }

    public static Uri runExportRequest(Context context, File requestFile,
                                       ExportProgressListener progressListener,
                                       AtomicBoolean cancelSignal) throws IOException, JSONException {
        long waitStarted = System.currentTimeMillis();
        boolean locked = false;
        while (!locked) {
            if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
            try {
                locked = EXPORT_EXECUTION_LOCK.tryLock(250L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Waiting for the previous audiobook export was interrupted.", interrupted);
            }
            if (!locked && System.currentTimeMillis() - waitStarted > 10L * 60L * 1000L) {
                throw new IOException("Another audiobook export is still stopping; retrying from verified checkpoints.");
            }
        }
        try {
            return runExportRequestInternal(context, requestFile, progressListener, cancelSignal);
        } finally {
            EXPORT_EXECUTION_LOCK.unlock();
        }
    }

    private static Uri runExportRequestInternal(Context context, File requestFile,
                                                ExportProgressListener progressListener,
                                                AtomicBoolean cancelSignal) throws IOException, JSONException {
        if (context == null || requestFile == null || !requestFile.isFile()) {
            throw new IOException("The saved export request is missing.");
        }
        JSONObject request = new JSONObject(readUtf8(requestFile));
        String requestId = requestIdentity(requestFile);
        String readId = request.getString("readId");
        String voiceId = request.getString("voiceId");
        String title = request.optString("title", "ElevenReader audiobook");
        Uri recoveredOutput = recoverPublishedOutput(context, requestId);
        if (recoveredOutput != null) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(PREF_LAST_OUTPUT_TITLE, title)
                    .putLong(PREF_LAST_OUTPUT_TIME, System.currentTimeMillis())
                    .commit();
            clearPendingExport(context, requestFile);
            requestFile.delete();
            return recoveredOutput;
        }
        JSONArray chapters = request.getJSONArray("chapters");
        JSONArray selectedValues = request.optJSONArray("selectedChapterIndices");
        Set<Integer> selected = new HashSet<>();
        if (selectedValues != null) {
            for (int i = 0; i < selectedValues.length(); i++) selected.add(selectedValues.getInt(i));
        }
        ExportSelection selection = selected.isEmpty() ? null : new ExportSelection(selected, chapters.length());
        ExportLogStore.recordEvent("m4b_export_request_loaded selected=" + selected.size()
                + " total=" + chapters.length()
                + " key=" + safeLogValue(request.optString("selectionKey", "all")));
        reportExportStage(progressListener, "Reading export request and selected chapters");
        File outputDirectory = new File(context.getFilesDir(), "elevenreader-exports");
        String wsBase = request.optString("wsBase", "");
        String expressiveness = request.optString("expressiveness", null);
        boolean assembleOnly = request.optBoolean("assembleOnly", false);
        if (wsBase.isEmpty() && !assembleOnly) {
            throw new IOException("Please play the book once first, then retry the export.");
        }
        File chapterDirectory = exportPlaybackBook(context, readId, voiceId, wsBase, expressiveness, title,
                request.optString("author", ""), request.optString("narrator", ""),
                request.optString("language", ""), request.optString("genre", ""),
                request.optString("publicationDate", ""), request.optString("description", ""),
                request.optString("coverUrl", ""), chapters, outputDirectory,
                progressListener, cancelSignal, selection, assembleOnly,
                request.optString("checkpointSelectionKey", request.optString("selectionKey", "all")));
        if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
        reportExportStage(progressListener, "Chapter audio ready; preparing M4B assembly");
        String selectionKey = request.optString("selectionKey", "all");
        String outputBase = safeBookName(title) + "-" + safeBookName(readId) + "-"
                + safeBookName(voiceId) + "-" + safeBookName(selectionKey);
        File m4b = new File(outputDirectory, outputBase + ".m4b");
        reportExportStage(progressListener, "Assembling chapter audio and writing M4B chapter navigation");
        M4bAssembler.assemble(context, chapterDirectory, m4b, new M4bAssembler.StageListener() {
            @Override public void onStage(String stage) {
                reportExportStage(progressListener, stage);
            }
            @Override public void onProgress(int percent) {
                if (progressListener != null) progressListener.onAssemblyProgress(percent);
            }
        }, cancelSignal == null ? () -> false : cancelSignal::get);
        if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
        reportExportStage(progressListener, "Saving completed M4B to Downloads/ElevenReader");
        Uri downloadsUri = copyToDownloads(context, m4b,
                cancelSignal == null ? new AtomicBoolean(false) : cancelSignal, requestId,
                (copied, total) -> {
                    if (progressListener != null) progressListener.onCopyProgress(copied, total);
                });
        if (downloadsUri == null) {
            throw new IOException("M4B assembly completed, but Android could not save it to Downloads. The private checkpoint was kept for retry.");
        }
        boolean receiptSaved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(PREF_LAST_OUTPUT_URI, downloadsUri.toString())
                .putString(PREF_LAST_OUTPUT_TITLE, title)
                .putLong(PREF_LAST_OUTPUT_TIME, System.currentTimeMillis())
                .putLong(PREF_LAST_OUTPUT_BYTES, m4b.length())
                .putString(PREF_LAST_COMPLETED_REQUEST_ID, requestId)
                .remove(PREF_INFLIGHT_REQUEST_ID)
                .remove(PREF_INFLIGHT_OUTPUT_URI)
                .remove(PREF_INFLIGHT_EXPECTED_BYTES)
                .commit();
        if (!receiptSaved) throw new IOException("The M4B was published, but its completion receipt could not be saved. Retry to recover the published file without generating it again.");
        cleanupPrivateWorkspace(chapterDirectory, m4b);
        clearPendingExport(context, requestFile);
        SharedPreferences.Editor savedSelectionCleanup = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit();
        if (requestFile.getAbsolutePath().equals(
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .getString(PREF_LAST_CHECKPOINT_REQUEST, null))) {
            savedSelectionCleanup.remove(PREF_LAST_CHECKPOINT_REQUEST)
                    .remove(PREF_LAST_CHECKPOINT_WORK_NAME).apply();
        }
        requestFile.delete();
        return downloadsUri;
    }

    private static int settingsDp(Activity activity, float value) {
        return (int) (value * activity.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static void showExportStartOptions(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        ExportLogStore.initialize(activity);
        new AlertDialog.Builder(activity)
                .setTitle("Create audiobook")
                .setMessage("Choose what to export. Nothing is downloaded until you confirm the selection.")
                .setItems(new String[]{"Full audiobook", "Choose chapters"}, (dialog, which) -> {
                    if (which == 0) beginExport(activity, null, true);
                    else if (which == 1) showChapterSelection(activity);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void showExportChoices(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        ExportLogStore.initialize(activity);
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean pending = preferences.getBoolean(PREF_PENDING, false);
        String state = preferences.getString(PREF_UIDT_STATE, pending ? "PENDING" : "IDLE");
        String stage = preferences.getString(PREF_UIDT_STAGE, "");
        String title = preferences.getString(PREF_LAST_OUTPUT_TITLE, "");
        String lastOutput = preferences.getString(PREF_LAST_OUTPUT_URI, null);
        String savedSelectionPath = preferences.getString(PREF_REQUEST_PATH,
                preferences.getString(PREF_LAST_CHECKPOINT_REQUEST, null));
        boolean hasSavedSelection = savedSelectionPath != null && new File(savedSelectionPath).isFile();

        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        android.widget.LinearLayout panel = new android.widget.LinearLayout(activity);
        panel.setOrientation(android.widget.LinearLayout.VERTICAL);
        int outer = settingsDp(activity, 18);
        panel.setPadding(outer, settingsDp(activity, 8), outer, settingsDp(activity, 16));
        scroll.addView(panel);

        android.widget.TextView intro = new android.widget.TextView(activity);
        intro.setText("Create a single chaptered M4B from ElevenReader playback. Choose the scope before capture starts.");
        intro.setTextSize(14f);
        intro.setLineSpacing(settingsDp(activity, 3), 1f);
        intro.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary, android.graphics.Color.LTGRAY));
        intro.setPadding(settingsDp(activity, 4), settingsDp(activity, 4), settingsDp(activity, 4), settingsDp(activity, 16));
        panel.addView(intro);

        android.widget.LinearLayout statusCard = new android.widget.LinearLayout(activity);
        statusCard.setOrientation(android.widget.LinearLayout.VERTICAL);
        statusCard.setPadding(settingsDp(activity, 16), settingsDp(activity, 14), settingsDp(activity, 16), settingsDp(activity, 14));
        android.graphics.drawable.GradientDrawable cardBg = new android.graphics.drawable.GradientDrawable();
        cardBg.setColor(resolveThemeColor(activity, android.R.attr.colorBackground, 0xff202124));
        cardBg.setCornerRadius(settingsDp(activity, 14));
        cardBg.setStroke(Math.max(1, settingsDp(activity, 1)), resolveThemeColor(activity, android.R.attr.listDivider, 0x33808080));
        statusCard.setBackground(cardBg);
        android.widget.TextView statusHeading = new android.widget.TextView(activity);
        statusHeading.setText("EXPORT STATUS");
        statusHeading.setTextSize(11f);
        statusHeading.setLetterSpacing(0.08f);
        statusHeading.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        statusHeading.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary, android.graphics.Color.LTGRAY));
        statusCard.addView(statusHeading);
        android.widget.TextView statusValue = new android.widget.TextView(activity);
        statusValue.setText(pending ? ("Export " + state.toLowerCase(Locale.ROOT).replace('_', ' ')) : "No active export");
        statusValue.setTextSize(18f);
        statusValue.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        statusValue.setTextColor(resolveThemeColor(activity, android.R.attr.textColorPrimary, android.graphics.Color.WHITE));
        statusValue.setPadding(0, settingsDp(activity, 7), 0, settingsDp(activity, 3));
        statusCard.addView(statusValue);
        android.widget.TextView statusDetail = new android.widget.TextView(activity);
        String detail = stage == null || stage.trim().isEmpty()
                ? (lastOutput == null ? "Start a new audiobook export to begin." : "Last M4B: " + (title == null ? "" : title))
                : stage;
        statusDetail.setText(detail);
        statusDetail.setTextSize(13f);
        statusDetail.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary, android.graphics.Color.LTGRAY));
        statusCard.addView(statusDetail);
        panel.addView(statusCard);

        addDashboardSection(activity, panel, "CREATE");
        addDashboardAction(activity, panel, "Create audiobook", "Choose the full book or selected chapters before capture begins.", "＋",
                () -> showExportStartOptions(activity));
        addDashboardAction(activity, panel, "Choose chapters", "Select individual chapters or an inclusive range.", "☷",
                () -> showChapterSelection(activity));

        addDashboardSection(activity, panel, "MANAGE");
        addDashboardAction(activity, panel, "Export progress", "Verify saved chapters, resume an interrupted export, or open the M4B.", "◷",
                () -> showExportStatus(activity));
        if (pending) {
            addDashboardAction(activity, panel, "Cancel generation", "Stop the active job and keep every verified chapter checkpoint.", "Ⅱ",
                    () -> cancelExport(activity));
            addDashboardAction(activity, panel, "Change selection", "Discard the current request but keep completed chapter audio.", "↻",
                    () -> discardPendingRequest(activity));
        }
        if (hasSavedSelection) {
            addDashboardAction(activity, panel, "Assemble saved chapters", "Build one M4B from verified saved audio without generating it again.", "♫",
                    () -> assembleSavedAudio(activity));
            addDashboardAction(activity, panel, "Manage saved chapters", "Inspect verified chapter files and delete individual chapters.", "☷",
                    () -> showSavedChapterManager(activity));
            addDashboardAction(activity, panel, "Delete saved chapter audio", "Permanently delete the checkpoints for this selection.", "⌫",
                    () -> deleteSavedCheckpoints(activity));
        }
        if (lastOutput != null && !lastOutput.isEmpty()) {
            addDashboardAction(activity, panel, "Open last audiobook", "Open " + (title == null || title.isEmpty() ? "the completed M4B" : title), "♫",
                    () -> openLastExport(activity));
        }

        addDashboardSection(activity, panel, "DIAGNOSTICS");
        addDashboardAction(activity, panel, "Audiobook export log", "View recent events or save the complete .txt log to Downloads.", "≡",
                () -> ExportLogStore.showLogDialog(activity));

        new AlertDialog.Builder(activity)
                .setTitle("Audiobook Export")
                .setView(scroll)
                .setNegativeButton("Close", null)
                .show();
    }

    private static void addDashboardSection(Activity activity, android.widget.LinearLayout parent, String label) {
        android.widget.TextView heading = new android.widget.TextView(activity);
        heading.setText(label);
        heading.setTextSize(11f);
        heading.setLetterSpacing(0.09f);
        heading.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        heading.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary, android.graphics.Color.GRAY));
        heading.setPadding(settingsDp(activity, 4), settingsDp(activity, 20), 0, settingsDp(activity, 7));
        parent.addView(heading);
    }

    private static void addDashboardAction(Activity activity, android.widget.LinearLayout parent,
            String titleText, String summaryText, String symbol, Runnable action) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(activity);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(settingsDp(activity, 66));
        row.setPadding(settingsDp(activity, 12), settingsDp(activity, 10), settingsDp(activity, 10), settingsDp(activity, 10));
        row.setBackgroundResource(android.R.drawable.list_selector_background);
        row.setClickable(true);
        row.setFocusable(true);
        android.widget.TextView icon = new android.widget.TextView(activity);
        icon.setText(symbol);
        icon.setTextSize(20f);
        icon.setGravity(android.view.Gravity.CENTER);
        icon.setTextColor(resolveThemeColor(activity, android.R.attr.colorAccent, 0xff80cbc4));
        row.addView(icon, new android.widget.LinearLayout.LayoutParams(settingsDp(activity, 36), android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        android.widget.LinearLayout labels = new android.widget.LinearLayout(activity);
        labels.setOrientation(android.widget.LinearLayout.VERTICAL);
        labels.setPadding(settingsDp(activity, 10), 0, settingsDp(activity, 6), 0);
        android.widget.TextView title = new android.widget.TextView(activity);
        title.setText(titleText);
        title.setTextSize(15f);
        title.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        title.setTextColor(resolveThemeColor(activity, android.R.attr.textColorPrimary, android.graphics.Color.WHITE));
        android.widget.TextView summary = new android.widget.TextView(activity);
        summary.setText(summaryText);
        summary.setTextSize(12f);
        summary.setLineSpacing(settingsDp(activity, 1), 1f);
        summary.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary, android.graphics.Color.LTGRAY));
        labels.addView(title);
        labels.addView(summary);
        row.addView(labels, new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        android.widget.TextView chevron = new android.widget.TextView(activity);
        chevron.setText("›");
        chevron.setTextSize(24f);
        chevron.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary, android.graphics.Color.LTGRAY));
        row.addView(chevron);
        row.setOnClickListener(v -> action.run());
        parent.addView(row);
    }

    private static void addPatchSettingsRow(Activity activity, android.widget.LinearLayout parent,
            String titleText, String summaryText, String symbol, Runnable action) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(activity);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(settingsDp(activity, 68));
        row.setPadding(settingsDp(activity, 24), settingsDp(activity, 10),
                settingsDp(activity, 20), settingsDp(activity, 10));
        row.setBackgroundResource(android.R.drawable.list_selector_background);
        row.setClickable(true);
        row.setFocusable(true);

        android.widget.TextView icon = new android.widget.TextView(activity);
        icon.setText(symbol);
        icon.setTextSize(19f);
        icon.setGravity(android.view.Gravity.CENTER);
        icon.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary,
                android.graphics.Color.LTGRAY));
        row.addView(icon, new android.widget.LinearLayout.LayoutParams(
                settingsDp(activity, 34), android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        android.widget.LinearLayout labels = new android.widget.LinearLayout(activity);
        labels.setOrientation(android.widget.LinearLayout.VERTICAL);
        labels.setPadding(settingsDp(activity, 12), 0, settingsDp(activity, 8), 0);
        android.widget.TextView title = new android.widget.TextView(activity);
        title.setText(titleText);
        title.setTextSize(15f);
        title.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.NORMAL);
        title.setTextColor(resolveThemeColor(activity, android.R.attr.textColorPrimary,
                android.graphics.Color.WHITE));
        android.widget.TextView summary = new android.widget.TextView(activity);
        summary.setText(summaryText);
        summary.setTextSize(12f);
        summary.setLineSpacing(settingsDp(activity, 1), 1f);
        summary.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary,
                android.graphics.Color.LTGRAY));
        labels.addView(title);
        labels.addView(summary);
        row.addView(labels, new android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.TextView chevron = new android.widget.TextView(activity);
        chevron.setText("›");
        chevron.setTextSize(25f);
        chevron.setGravity(android.view.Gravity.CENTER);
        chevron.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary,
                android.graphics.Color.LTGRAY));
        row.addView(chevron, new android.widget.LinearLayout.LayoutParams(
                settingsDp(activity, 20), android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setOnClickListener(v -> action.run());
        parent.addView(row);
    }

    private static void addPatchSettingsDivider(Activity activity, android.widget.LinearLayout parent) {
        android.view.View divider = new android.view.View(activity);
        divider.setBackgroundColor(resolveThemeColor(activity, android.R.attr.listDivider,
                0x33000000));
        android.widget.LinearLayout.LayoutParams params = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, settingsDp(activity, 0.5f)));
        params.leftMargin = settingsDp(activity, 70);
        parent.addView(divider, params);
    }

    private static void showChapterSelection(Activity activity) {
        Object readMeta = currentReadMeta;
        if (activity == null || activity.isFinishing() || readMeta == null) return;
        try {
            Object value = readMeta.getClass().getMethod("getChapters").invoke(readMeta);
            if (!(value instanceof List) || ((List<?>) value).isEmpty()) {
                throw new IOException("Chapter list is not available.");
            }
            List<?> chapters = (List<?>) value;
            List<String> labels = new ArrayList<>();
            long[] characterCounts = new long[chapters.size()];
            for (int i = 0; i < chapters.size(); i++) {
                Object chapter = chapters.get(i);
                characterCounts[i] = Math.max(0L,
                        ((Number) chapter.getClass().getMethod("getCharCount").invoke(chapter)).longValue());
                Object title = chapter.getClass().getMethod("getChapterName").invoke(chapter);
                labels.add(String.format(Locale.ROOT, "%04d  %s", i + 1,
                        title == null || title.toString().trim().isEmpty() ? "Chapter " + (i + 1) : title));
            }
            android.widget.LinearLayout layout = new android.widget.LinearLayout(activity);
            layout.setOrientation(android.widget.LinearLayout.VERTICAL);
            int pad = (int) (16 * activity.getResources().getDisplayMetrics().density);
            layout.setPadding(pad, pad, pad, 0);
            android.widget.TextView hint = new android.widget.TextView(activity);
            hint.setText("Check the chapters you want, or enter an inclusive start/end range. An empty selection is not treated as the full book. Use the separate Full audiobook option when you want every chapter.");
            layout.addView(hint);
            android.widget.LinearLayout range = new android.widget.LinearLayout(activity);
            range.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            android.widget.EditText start = new android.widget.EditText(activity);
            start.setSingleLine(true);
            start.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            start.setHint("Start #");
            start.setEms(5);
            android.widget.EditText end = new android.widget.EditText(activity);
            end.setSingleLine(true);
            end.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            end.setHint("End #");
            end.setEms(5);
            range.addView(start, new android.widget.LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            range.addView(end, new android.widget.LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            layout.addView(range);
            android.widget.LinearLayout selectionControls = new android.widget.LinearLayout(activity);
            selectionControls.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            android.widget.Button selectAll = new android.widget.Button(activity);
            selectAll.setText("Select all");
            android.widget.Button deselectAll = new android.widget.Button(activity);
            deselectAll.setText("Deselect all");
            selectionControls.addView(selectAll, new android.widget.LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            selectionControls.addView(deselectAll, new android.widget.LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            android.widget.ListView list = new android.widget.ListView(activity);
            list.setChoiceMode(android.widget.ListView.CHOICE_MODE_MULTIPLE);
            list.setAdapter(new android.widget.ArrayAdapter<String>(activity,
                    android.R.layout.simple_list_item_multiple_choice, labels));
            selectAll.setOnClickListener(v -> {
                for (int i = 0; i < labels.size(); i++) list.setItemChecked(i, true);
            });
            deselectAll.setOnClickListener(v -> {
                for (int i = 0; i < labels.size(); i++) list.setItemChecked(i, false);
            });
            layout.addView(selectionControls);
            list.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    (int) (Math.min(420, Math.max(180, chapters.size() * 44)) *
                            activity.getResources().getDisplayMetrics().density)));
            layout.addView(list);
            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setTitle("Choose audiobook chapters")
                    .setView(layout)
                    .setPositiveButton("Preview selection", null)
                    .setNeutralButton("All chapters", null)
                    .setNegativeButton("Cancel", null)
                    .create();
            dialog.setOnShowListener(ignored -> {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                    try {
                        Set<Integer> selected = new HashSet<>();
                        for (int i = 0; i < chapters.size(); i++) if (list.isItemChecked(i)) selected.add(i);
                        String firstText = start.getText().toString().trim();
                        String lastText = end.getText().toString().trim();
                        int first = firstText.isEmpty() ? 1 : Integer.parseInt(firstText);
                        int last = lastText.isEmpty() ? chapters.size() : Integer.parseInt(lastText);
                        if (!firstText.isEmpty() || !lastText.isEmpty()) {
                            if (first < 1 || last > chapters.size() || first > last) {
                                throw new IllegalArgumentException("Enter a valid inclusive range from 1 to " + chapters.size() + ".");
                            }
                            for (int i = first - 1; i < last; i++) selected.add(i);
                        }
                        if (selected.isEmpty() && (!firstText.isEmpty() || !lastText.isEmpty())) {
                            throw new IllegalArgumentException("The selected range contains no chapters.");
                        }
                        if (selected.isEmpty()) {
                            throw new IllegalArgumentException("Select at least one chapter, or go back and choose Full audiobook.");
                        }
                        ExportSelection choice = new ExportSelection(selected, chapters.size());
                        dialog.dismiss();
                        showSelectionPreview(activity, labels, characterCounts, selected, choice);
                    } catch (Throwable failure) {
                        new AlertDialog.Builder(activity).setTitle("Invalid chapter selection")
                                .setMessage(failure.getMessage()).setPositiveButton("OK", null).show();
                    }
                });
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                    dialog.dismiss();
                    showSelectionPreview(activity, labels, characterCounts, null, null);
                });
            });
            dialog.show();
        } catch (Throwable failure) {
            new AlertDialog.Builder(activity).setTitle("Chapter selection unavailable")
                    .setMessage(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                    .setPositiveButton("OK", null).show();
        }
    }

    private static void showSelectionPreview(Activity activity, List<String> labels, long[] characterCounts,
                                             Set<Integer> selected, ExportSelection choice) {
        List<Integer> indices = new ArrayList<>();
        if (selected == null) {
            for (int i = 0; i < labels.size(); i++) indices.add(i);
        } else {
            indices.addAll(selected);
            Collections.sort(indices);
        }
        long selectedCharacters = 0L;
        StringBuilder summary = new StringBuilder();
        int shown = 0;
        for (Integer index : indices) {
            if (index < 0 || index >= labels.size()) continue;
            if (shown < 40) summary.append(labels.get(index)).append('\n');
            shown++;
            if (index < characterCounts.length) selectedCharacters += characterCounts[index];
        }
        if (shown > 40) summary.append("… and ").append(shown - 40).append(" more chapters\n");
        long estimatedMinutes = Math.max(1L, Math.round((selectedCharacters / 5d) / 150d));
        long estimatedBytes = estimatedMinutes * 60L * 96000L / 8L;
        summary.append("\nIncluded chapters: ").append(shown).append(" / ").append(labels.size())
                .append("\nPlanning estimate: about ").append(estimatedMinutes).append(" minutes of audio")
                .append("\nEstimated M4B size at 96 kb/s: ")
                .append(android.text.format.Formatter.formatFileSize(activity, estimatedBytes))
                .append("\n\nPreview: this list is the exact chapter selection. Audio is captured in a separate silent session using ElevenReader’s normal playback stream. The exporter does not invoke native offline downloads or consume the monthly offline conversion quota.")
                .append("\n\nPerformance: CPU-threaded AAC encoding with bounded memory. GPU acceleration is not applicable to this audio-only encode.");
        new AlertDialog.Builder(activity).setTitle("Export preview")
                .setMessage(summary.toString())
                .setPositiveButton("Export selected chapters", (d, w) -> beginExport(activity, choice))
                .setNegativeButton("Back", (d, w) -> showChapterSelection(activity))
                .show();
    }

    private static final class EtaTracker {
        private double smoothedSecondsPerUnit = -1d;
        private int lastCompleted = -1;
        private long lastSampleMs;
        String update(int completed, int total, long startedAt) {
            if (total <= 0 || completed <= 0 || completed >= total) return completed >= total ? "Finishing…" : "";
            long now = android.os.SystemClock.elapsedRealtime();
            if (lastCompleted >= 0 && completed > lastCompleted && lastSampleMs > 0) {
                double rate = (now - lastSampleMs) / 1000d / (completed - lastCompleted);
                if (rate > 0d && rate < 3600d) {
                    smoothedSecondsPerUnit = smoothedSecondsPerUnit < 0d
                            ? rate : smoothedSecondsPerUnit * 0.65d + rate * 0.35d;
                }
            }
            lastCompleted = completed;
            lastSampleMs = now;
            double secondsPerUnit = smoothedSecondsPerUnit > 0d
                    ? smoothedSecondsPerUnit
                    : ((now - startedAt) / 1000d) / completed;
            if (secondsPerUnit <= 0d || Double.isInfinite(secondsPerUnit)) return "";
            long remaining = Math.max(1L, Math.round((total - completed) * secondsPerUnit));
            return formatEta(remaining);
        }
        private static String formatEta(long seconds) {
            long hours = seconds / 3600L;
            long minutes = (seconds % 3600L) / 60L;
            long secs = seconds % 60L;
            if (hours > 0) return hours + "h " + minutes + "m remaining";
            if (minutes > 0) return minutes + "m " + secs + "s remaining";
            return secs + "s remaining";
        }
    }

    private static void previewFirstChapter(Activity activity, File chapterDirectory) {
        File[] files = chapterDirectory.listFiles((dir, name) -> name.matches("0000-.*\\.(mp3|m4a|aac|ogg|wav)"));
        if (files == null || files.length == 0) {
            files = chapterDirectory.listFiles((dir, name) -> name.matches("0001-.*\\.(mp3|m4a|aac|ogg|wav)"));
        }
        if (files == null || files.length == 0) {
            new AlertDialog.Builder(activity).setTitle("Audio preview unavailable")
                    .setMessage("No reconstructed chapter audio file was found yet.").setPositiveButton("OK", null).show();
            return;
        }
        final android.media.MediaPlayer player = new android.media.MediaPlayer();
        try {
            player.setDataSource(files[0].getAbsolutePath());
            player.setOnPreparedListener(mp -> mp.start());
            player.setOnCompletionListener(mp -> { try { mp.release(); } catch (Throwable ignored) {} });
            player.prepareAsync();
            new AlertDialog.Builder(activity).setTitle("Audio preview")
                    .setMessage("Playing the beginning of " + files[0].getName() + ".")
                    .setPositiveButton("Stop", (d, w) -> { try { player.stop(); } catch (Throwable ignored) {} player.release(); })
                    .setOnCancelListener(d -> { try { player.stop(); } catch (Throwable ignored) {} player.release(); })
                    .show();
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                try { if (player.isPlaying()) { player.stop(); player.release(); } } catch (Throwable ignored) {}
            }, 30000L);
        } catch (Throwable failure) {
            try { player.release(); } catch (Throwable ignored) {}
            new AlertDialog.Builder(activity).setTitle("Audio preview failed")
                    .setMessage(failure.getMessage()).setPositiveButton("OK", null).show();
        }
    }

    /** Hash verification is performed off the UI thread; large books may contain many gigabytes. */
        private static void assembleSavedAudio(Activity activity) {
        showSavedChapterManager(activity);
    }

    private static void startSavedAudioAssembly(Activity activity, JSONObject sourceRequest,
            Set<Integer> selectedIndices) throws Exception {
        if (selectedIndices == null || selectedIndices.isEmpty()) {
            throw new IOException("Select at least one verified saved chapter to assemble.");
        }
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (isUserInitiatedExportActive(activity.getApplicationContext(), preferences,
                preferences.getInt(PREF_UIDT_JOB_ID, -1))) {
            throw new IOException("Cancel or wait for the current generation before assembling saved audio.");
        }
        JSONArray selected = new JSONArray();
        List<Integer> ordered = new ArrayList<>(selectedIndices);
        Collections.sort(ordered);
        StringBuilder signature = new StringBuilder();
        for (Integer index : ordered) {
            selected.put(index);
            signature.append(index).append(',');
        }
        String subsetKey = sha256(signature.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .substring(0, 16);
        JSONObject request = new JSONObject(sourceRequest.toString());
        request.put("requestId", UUID.randomUUID().toString());
        request.put("selectedChapterIndices", selected);
        request.put("checkpointSelectionKey", sourceRequest.optString("checkpointSelectionKey",
                sourceRequest.optString("selectionKey", "all")));
        request.put("selectionKey", "saved-" + subsetKey);
        request.put("assembleOnly", true);
        File requestDirectory = new File(activity.getFilesDir(), "elevenreader-export-requests");
        if (!requestDirectory.isDirectory() && !requestDirectory.mkdirs()) {
            throw new IOException("Could not create saved-audio assembly request directory.");
        }
        File requestFile = new File(requestDirectory, request.getString("requestId") + ".json");
        try (FileOutputStream output = new FileOutputStream(requestFile)) {
            output.write(request.toString().getBytes("UTF-8"));
            output.getFD().sync();
        }
        String baseWorkName = preferences.getString(PREF_WORK_NAME,
                preferences.getString(PREF_LAST_CHECKPOINT_WORK_NAME, "elevenreader-export"));
        String workName = baseWorkName + "-saved-" + subsetKey;
        preferences.edit().putBoolean(PREF_PENDING, true)
                .putString(PREF_REQUEST_PATH, requestFile.getAbsolutePath())
                .putString(PREF_WORK_NAME, workName)
                .putString(PREF_READ_ID, request.optString("readId", ""))
                .putString(PREF_VOICE_ID, request.optString("voiceId", ""))
                .putBoolean(PREF_PAUSED, false)
                .putBoolean(PREF_UIDT_CANCEL_REQUESTED, false)
                .putInt(PREF_UIDT_GENERATION, preferences.getInt(PREF_UIDT_GENERATION, 0) + 1)
                .remove(PREF_PAUSED_READ_ID).remove(PREF_PAUSED_VOICE_ID).commit();
        enqueueExportWork(activity.getApplicationContext(), requestFile, workName, true);
        ExportLogStore.recordEvent("saved_audio_assembly_requested selected=" + ordered.size()
                + " checkpointKey=" + safeLogValue(request.optString("checkpointSelectionKey", "all")));
        Toast.makeText(activity, "Assembling " + ordered.size()
                + " verified saved chapter(s) into one M4B. No audio will be regenerated.",
                Toast.LENGTH_LONG).show();
    }

    private static void discardPendingRequest(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String requestPath = preferences.getString(PREF_REQUEST_PATH, null);
        if (requestPath == null) {
            Toast.makeText(activity, "There is no active selection to discard.", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(activity).setTitle("Change audiobook selection?")
                .setMessage("This stops the current request and removes its saved selection. Verified chapter audio is kept, so you can choose a different selection without losing completed work.")
                .setPositiveButton("Discard selection", (dialog, which) -> {
                    cancelUserInitiatedExport(activity.getApplicationContext());
                    // Keep the request JSON as the durable handle for its selection.
                    // It is no longer active, but the saved audio can still be assembled
                    // or managed after the user chooses a different selection.
                    String oldWorkName = preferences.getString(PREF_WORK_NAME, null);
                    preferences.edit().putString(PREF_LAST_CHECKPOINT_REQUEST, requestPath)
                            .putString(PREF_LAST_CHECKPOINT_WORK_NAME, oldWorkName).commit();
                    clearPendingExport(activity.getApplicationContext());
                    preferences.edit().putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)
                            .putBoolean(PREF_UIDT_RUNNING, false)
                            .putString(PREF_UIDT_STATE, "IDLE")
                            .putString(PREF_UIDT_STAGE, "Selection discarded; saved chapter audio was kept.")
                            .remove(PREF_UIDT_ERROR).commit();
                    ExportLogStore.recordEvent("export_selection_discarded_saved_audio_preserved");
                    Toast.makeText(activity, "Selection cleared. Your verified chapter audio was kept.", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Keep selection", null).show();
    }

    private static void showSavedChapterManager(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String requestPath = preferences.getString(PREF_REQUEST_PATH,
                preferences.getString(PREF_LAST_CHECKPOINT_REQUEST, null));
        if (requestPath == null || !new File(requestPath).isFile()) {
            Toast.makeText(activity, "No saved chapter selection is available.", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            JSONObject request = new JSONObject(readUtf8(new File(requestPath)));
            String key = request.optString("checkpointSelectionKey",
                    request.optString("selectionKey", "all"));
            String suffix = "all".equals(key) ? "" : "-sel-" + safeBookName(key);
            File root = new File(activity.getFilesDir(), "elevenreader-exports").getCanonicalFile();
            File directory = new File(root, safeBookName(request.getString("readId")) + "-"
                    + safeBookName(request.getString("voiceId")) + "-playback" + suffix).getCanonicalFile();
            if (!directory.toPath().startsWith(root.toPath())) throw new IOException("Invalid checkpoint directory.");
            File[] sidecars = directory.listFiles((parent, name) ->
                    name.matches("chapter-[0-9]{5}\\.meta\\.json"));
            String resolvedKey = key;
            // A request can outlive a changed selection or a partially migrated
            // checkpoint directory. Search only this book+voice's own checkpoint
            // directories and select the one with the most durable chapter sidecars.
            if (sidecars == null || sidecars.length == 0) {
                String prefix = safeBookName(request.getString("readId")) + "-"
                        + safeBookName(request.getString("voiceId")) + "-playback";
                File[] candidates = root.listFiles((parent, name) ->
                        name.equals(prefix) || name.startsWith(prefix + "-sel-"));
                File bestDirectory = null;
                File[] bestSidecars = null;
                if (candidates != null) {
                    for (File candidate : candidates) {
                        if (!candidate.isDirectory()) continue;
                        File[] found = candidate.listFiles((parent, name) ->
                                name.matches("chapter-[0-9]{5}\\.meta\\.json"));
                        if (found != null && found.length > (bestSidecars == null ? 0 : bestSidecars.length)) {
                            bestDirectory = candidate;
                            bestSidecars = found;
                        }
                    }
                }
                if (bestDirectory != null && bestSidecars != null) {
                    directory = bestDirectory.getCanonicalFile();
                    sidecars = bestSidecars;
                    String base = prefix + "-sel-";
                    resolvedKey = directory.getName().startsWith(base)
                            ? directory.getName().substring(base.length()) : "all";
                    request.put("selectionKey", resolvedKey);
                    request.put("checkpointSelectionKey", resolvedKey);
                    ExportLogStore.recordEvent("saved_chapter_manager_recovered_directory key="
                            + safeLogValue(resolvedKey) + " sidecarCount=" + sidecars.length);
                }
            }
            ExportLogStore.recordEvent("saved_chapter_manager_source key=" + safeLogValue(resolvedKey)
                    + " directoryExists=" + directory.isDirectory()
                    + " sidecarCount=" + (sidecars == null ? -1 : sidecars.length));
            List<File> validSidecars = new ArrayList<>();
            List<File> audioFiles = new ArrayList<>();
            List<Integer> chapterIndices = new ArrayList<>();
            Set<Integer> mappedChapterIndices = new HashSet<>();
            JSONArray requestChapters = request.optJSONArray("chapters");
            List<String> labels = new ArrayList<>();
            if (sidecars != null) {
                Arrays.sort(sidecars, Comparator.comparing(File::getName));
                for (File sidecar : sidecars) {
                    try {
                        JSONObject json = new JSONObject(readUtf8(sidecar));
                        String fileName = json.getString("fileName");
                        long bytes = json.getLong("bytes");
                        String digest = json.getString("sha256").toLowerCase(Locale.ROOT);
                        File audio = new File(directory, fileName).getCanonicalFile();
                        if (!fileName.equals(audio.getName()) || !audio.toPath().startsWith(directory.toPath())
                                || bytes <= 0 || !digest.matches("[0-9a-f]{64}")
                                || !audio.isFile() || audio.length() != bytes || !digest.equals(sha256(audio))) continue;
                        int index = json.getInt("index");
                        String title = json.optString("title", "Chapter " + (index + 1));
                        validSidecars.add(sidecar);
                        audioFiles.add(audio);
                        int sourceChapterIndex = resolveSavedChapterSourceIndex(
                                requestChapters, index, title, mappedChapterIndices);
                        if (sourceChapterIndex < 0) continue;
                        mappedChapterIndices.add(sourceChapterIndex);
                        chapterIndices.add(sourceChapterIndex);
                        labels.add(String.format(Locale.ROOT, "%04d  %s  ·  %s",
                                sourceChapterIndex + 1, title, android.text.format.Formatter.formatFileSize(activity, bytes)));
                    } catch (Throwable ignored) {}
                }
            }
            if (labels.isEmpty()) {
                new AlertDialog.Builder(activity).setTitle("Saved chapters")
                        .setMessage("No verified chapter audio files were found for this selection.")
                        .setPositiveButton("OK", null).show();
                return;
            }
            android.widget.ListView list = new android.widget.ListView(activity);
            list.setChoiceMode(android.widget.ListView.CHOICE_MODE_MULTIPLE);
            list.setAdapter(new android.widget.ArrayAdapter<>(activity,
                    android.R.layout.simple_list_item_multiple_choice, labels));
            android.widget.LinearLayout selectionControls = new android.widget.LinearLayout(activity);
            selectionControls.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            android.widget.Button selectAll = new android.widget.Button(activity);
            selectAll.setText("Select all");
            android.widget.Button deselectAll = new android.widget.Button(activity);
            deselectAll.setText("Deselect all");
            selectionControls.addView(selectAll, new android.widget.LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            selectionControls.addView(deselectAll, new android.widget.LinearLayout.LayoutParams(0,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            selectAll.setOnClickListener(v -> {
                for (int i = 0; i < labels.size(); i++) list.setItemChecked(i, true);
            });
            deselectAll.setOnClickListener(v -> {
                for (int i = 0; i < labels.size(); i++) list.setItemChecked(i, false);
            });
            android.widget.TextView hint = new android.widget.TextView(activity);
            hint.setText("Select any combination of verified chapters. Assemble creates one M4B containing only the selected saved chapters.");
            hint.setPadding(settingsDp(activity, 18), settingsDp(activity, 12),
                    settingsDp(activity, 18), settingsDp(activity, 8));
            android.widget.LinearLayout content = new android.widget.LinearLayout(activity);
            content.setOrientation(android.widget.LinearLayout.VERTICAL);
            content.addView(hint);
            content.addView(selectionControls);
            content.addView(list, new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, settingsDp(activity, 380)));
            AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("Manage saved chapters")
                    .setView(content).setPositiveButton("Assemble selected", null)
                    .setNeutralButton("Delete selected", null)
                    .setNegativeButton("Close", null).create();
            dialog.setOnShowListener(ignored -> {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                    android.util.SparseBooleanArray checked = list.getCheckedItemPositions();
                    Set<Integer> selected = new HashSet<>();
                    for (int i = 0; i < labels.size(); i++) if (checked.get(i)) selected.add(chapterIndices.get(i));
                    if (selected.isEmpty()) {
                        Toast.makeText(activity, "Select at least one verified chapter to assemble.", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    try {
                        startSavedAudioAssembly(activity, request, selected);
                        dialog.dismiss();
                    } catch (Throwable failure) {
                        ExportLogStore.recordException("Could not start selected saved-audio assembly", failure);
                        new AlertDialog.Builder(activity).setTitle("Could not assemble saved chapters")
                                .setMessage(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                                .setPositiveButton("OK", null).show();
                    }
                });
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                    android.util.SparseBooleanArray checked = list.getCheckedItemPositions();
                    List<Integer> selectedPositions = new ArrayList<>();
                    for (int i = 0; i < labels.size(); i++) if (checked.get(i)) selectedPositions.add(i);
                    if (selectedPositions.isEmpty()) {
                        Toast.makeText(activity, "Select at least one saved chapter to delete.", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    new AlertDialog.Builder(activity).setTitle("Delete selected saved chapters?")
                            .setMessage("Permanently delete " + selectedPositions.size()
                                    + " verified chapter(s)? Other saved chapters and completed M4Bs will be kept.")
                            .setPositiveButton("Delete chapters", (d, w) -> {
                                dialog.dismiss();
                                new Thread(() -> {
                                    boolean locked = false;
                                    try {
                                        locked = EXPORT_EXECUTION_LOCK.tryLock(60L, TimeUnit.SECONDS);
                                        if (!locked) throw new IOException("The exporter is still stopping. Try again in a moment.");
                                        for (Integer position : selectedPositions) {
                                            File audio = audioFiles.get(position);
                                            File sidecar = validSidecars.get(position);
                                            if (audio.exists() && !audio.delete()) throw new IOException("Could not delete " + audio.getName());
                                            if (sidecar.exists() && !sidecar.delete()) throw new IOException("Could not delete " + sidecar.getName());
                                            ExportLogStore.recordEvent("saved_chapter_deleted index=" + (chapterIndices.get(position) + 1));
                                        }
                                        activity.runOnUiThread(() -> Toast.makeText(activity,
                                                "Deleted " + selectedPositions.size() + " saved chapter(s).",
                                                Toast.LENGTH_LONG).show());
                                    } catch (Throwable failure) {
                                        ExportLogStore.recordException("Could not delete selected saved chapters", failure);
                                        activity.runOnUiThread(() -> new AlertDialog.Builder(activity)
                                                .setTitle("Could not delete chapters")
                                                .setMessage(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                                                .setPositiveButton("OK", null).show());
                                    } finally {
                                        if (locked) EXPORT_EXECUTION_LOCK.unlock();
                                    }
                                }, "ElevenReader-Delete-Chapters").start();
                            }).setNegativeButton("Keep chapters", null).show();
                });
            });
            dialog.show();
        } catch (Throwable failure) {
            new AlertDialog.Builder(activity).setTitle("Saved chapters unavailable")
                    .setMessage(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                    .setPositiveButton("OK", null).show();
        }
    }

    private static void deleteSavedCheckpoints(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String requestPath = preferences.getString(PREF_REQUEST_PATH,
                preferences.getString(PREF_LAST_CHECKPOINT_REQUEST, null));
        if (requestPath == null || !new File(requestPath).isFile()) {
            Toast.makeText(activity, "No saved selection is available to delete.", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(activity).setTitle("Delete saved chapter audio?")
                .setMessage("This permanently deletes the verified chapter audio for the current selection. It does not delete any M4B already saved in Downloads.")
                .setPositiveButton("Delete saved audio", (dialog, which) -> {
                    String activePath = preferences.getString(PREF_REQUEST_PATH, null);
                    if (requestPath.equals(activePath)) {
                        cancelUserInitiatedExport(activity.getApplicationContext());
                    }
                    new Thread(() -> {
                        boolean locked = false;
                        try {
                            locked = EXPORT_EXECUTION_LOCK.tryLock(60L, TimeUnit.SECONDS);
                            if (!locked) throw new IOException("The exporter is still stopping. Try again in a moment.");
                            File requestFile = new File(requestPath).getCanonicalFile();
                            File requestRoot = new File(activity.getFilesDir(), "elevenreader-export-requests").getCanonicalFile();
                            if (!requestFile.toPath().startsWith(requestRoot.toPath())) {
                                throw new IOException("The saved request is outside the exporter request directory.");
                            }
                            JSONObject request = new JSONObject(readUtf8(requestFile));
                            String readId = request.getString("readId");
                            String voiceId = request.getString("voiceId");
                            String key = request.optString("selectionKey", "all");
                            String suffix = "all".equals(key) ? "" : "-sel-" + safeBookName(key);
                            File root = new File(activity.getFilesDir(), "elevenreader-exports").getCanonicalFile();
                            File book = new File(root, safeBookName(readId) + "-" + safeBookName(voiceId)
                                    + "-playback" + suffix).getCanonicalFile();
                            if (!book.toPath().startsWith(root.toPath())) {
                                throw new IOException("The checkpoint directory is outside the exporter storage directory.");
                            }
                            deleteDirectoryTree(book);
                            requestFile.delete();
                            if (requestPath.equals(preferences.getString(PREF_REQUEST_PATH, null))) {
                                clearPendingExport(activity.getApplicationContext());
                            }
                            preferences.edit().remove(PREF_LAST_CHECKPOINT_REQUEST)
                                    .remove(PREF_LAST_CHECKPOINT_WORK_NAME)
                                    .putBoolean(PREF_UIDT_CANCEL_REQUESTED, true)
                                    .putBoolean(PREF_UIDT_RUNNING, false)
                                    .putString(PREF_UIDT_STATE, "IDLE")
                                    .putString(PREF_UIDT_STAGE, "Saved chapter audio deleted.")
                                    .remove(PREF_UIDT_ERROR).commit();
                            ExportLogStore.recordEvent("saved_chapter_checkpoints_deleted selection=" + safeLogValue(key));
                            activity.runOnUiThread(() -> Toast.makeText(activity,
                                    "Saved chapter audio deleted. Existing Downloads M4Bs were not changed.",
                                    Toast.LENGTH_LONG).show());
                        } catch (Throwable failure) {
                            ExportLogStore.recordException("Could not delete saved chapter audio", failure);
                            activity.runOnUiThread(() -> new AlertDialog.Builder(activity)
                                    .setTitle("Could not delete saved audio")
                                    .setMessage(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                                    .setPositiveButton("OK", null).show());
                        } finally {
                            if (locked) EXPORT_EXECUTION_LOCK.unlock();
                        }
                    }, "ElevenReader-Delete-Checkpoints").start();
                })
                .setNegativeButton("Keep saved audio", null).show();
    }

    private static void openLastExport(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String value = preferences.getString(PREF_LAST_OUTPUT_URI, null);
        if (value == null || value.trim().isEmpty()) {
            Toast.makeText(activity, "No completed M4B export is recorded yet.", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(Uri.parse(value), "audio/mp4");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            activity.startActivity(Intent.createChooser(intent, "Open M4B audiobook"));
        } catch (Throwable failure) {
            Toast.makeText(activity, "Could not open the saved M4B. Find it in Downloads.", Toast.LENGTH_LONG).show();
        }
    }

    private static void showExportStatus(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        Object readMeta = currentReadMeta;
        SharedPreferences initialPreferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        reconcileInterruptedUserInitiatedExport(activity.getApplicationContext(), initialPreferences);
        boolean pendingAtOpen = initialPreferences.getBoolean(PREF_PENDING, false);
        String currentReadId = readMeta == null ? null : readIdOf(readMeta);
        String currentVoiceId = readMeta == null ? null : voiceIdOf(readMeta);
        String savedReadId = initialPreferences.getString(PREF_READ_ID, null);
        String savedVoiceId = initialPreferences.getString(PREF_VOICE_ID, null);
        final String readId = pendingAtOpen && savedReadId != null ? savedReadId
                : (currentReadId != null ? currentReadId : savedReadId);
        final String voiceId = pendingAtOpen && savedVoiceId != null ? savedVoiceId
                : (currentVoiceId != null ? currentVoiceId : savedVoiceId);
        if (readId == null || voiceId == null) {
            String lastUri = initialPreferences.getString(PREF_LAST_OUTPUT_URI, null);
            String lastTitle = initialPreferences.getString(PREF_LAST_OUTPUT_TITLE, "Audiobook");
            if (lastUri != null && !lastUri.isEmpty()) {
                new AlertDialog.Builder(activity).setTitle("Export progress")
                        .setMessage("Last completed M4B: " + lastTitle)
                        .setPositiveButton("Open last M4B", (dialog, which) -> openLastExport(activity))
                        .setNegativeButton("Close", null).show();
            } else {
                new AlertDialog.Builder(activity).setTitle("Export progress")
                        .setMessage("Open a book in ElevenReader to start or resume an export.")
                        .setPositiveButton("OK", null).show();
            }
            return;
        }
        ProgressDialog checking = new ProgressDialog(activity);
        checking.setTitle("Checking export progress");
        checking.setMessage("Verifying saved chapter files…");
        checking.setIndeterminate(true);
        checking.setCancelable(false);
        checking.show();
        Thread verifier = new Thread(() -> {
            int completed = 0;
            int total = 0;
            int damaged = 0;
            long verifiedBytes = 0L;
            int pendingAlignmentPayloads = 0;
            long pendingAlignmentBytes = 0L;
            String warning = "";
            String workerState = "Not queued";
            String workerStage = "";
            String workerError = "";
            try {
                File outputRoot = new File(activity.getFilesDir(), "elevenreader-exports");
                String prefix = safeBookName(readId) + "-" + safeBookName(voiceId) + "-playback";
                File bookDirectory = null;
                SharedPreferences savedPreferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                // A partial export has its own selection-keyed checkpoint directory.
                // Prefer the directory named by the persisted request; choosing the
                // newest book/voice directory can accidentally show an older full-book
                // manifest (for example, 3 / 3241 for a three-chapter request).
                String activeRequestPath = savedPreferences.getString(PREF_REQUEST_PATH, null);
                boolean resolvedFromRequest = false;
                if (activeRequestPath != null) {
                    File activeRequestFile = new File(activeRequestPath);
                    if (activeRequestFile.isFile()) {
                        try {
                            JSONObject activeRequest = new JSONObject(readUtf8(activeRequestFile));
                            if (readId.equals(activeRequest.optString("readId", ""))
                                    && voiceId.equals(activeRequest.optString("voiceId", ""))) {
                                String activeSelectionKey = activeRequest.optString("selectionKey", "all");
                                String selectionSuffix = "all".equals(activeSelectionKey)
                                        ? "" : "-sel-" + safeBookName(activeSelectionKey);
                                bookDirectory = new File(outputRoot, prefix + selectionSuffix);
                                resolvedFromRequest = true;
                                ExportLogStore.recordEvent("export_status_checkpoint_directory_resolved selection="
                                        + safeBookName(activeSelectionKey));
                            }
                        } catch (Throwable failure) {
                            ExportLogStore.recordEvent("export_status_request_read_failed="
                                    + failure.getClass().getSimpleName());
                        }
                    }
                }
                if (!resolvedFromRequest) {
                    File[] candidates = outputRoot.listFiles();
                    if (candidates != null) {
                        for (File candidate : candidates) {
                            if (candidate.isDirectory() && candidate.getName().startsWith(prefix)
                                    && (bookDirectory == null || candidate.lastModified() > bookDirectory.lastModified())) {
                                bookDirectory = candidate;
                            }
                        }
                    }
                }
                String savedWorkName = savedPreferences.getString(PREF_WORK_NAME, null);
                if (savedWorkName != null) {
                    workerState = savedPreferences.getString(PREF_UIDT_STATE, "ENQUEUED");
                    workerStage = savedPreferences.getString(PREF_UIDT_STAGE, "");
                    workerError = savedPreferences.getString(PREF_UIDT_ERROR, "");
                    long heartbeat = savedPreferences.getLong(PREF_UIDT_HEARTBEAT, 0L);
                    boolean terminalState = "FAILED".equals(workerState)
                            || "PAUSED".equals(workerState) || "COMPLETED".equals(workerState);
                    boolean freshHeartbeat = "RUNNING".equals(workerState)
                            && savedPreferences.getBoolean(PREF_UIDT_RUNNING, false)
                            && heartbeat > 0L && System.currentTimeMillis() - heartbeat <= 60_000L;
                    boolean active = !terminalState && isUserInitiatedExportActive(
                            activity.getApplicationContext(), savedPreferences,
                            savedPreferences.getInt(PREF_UIDT_JOB_ID, -1));
                    // A stale heartbeat or scheduler record must never mask a terminal
                    // failure/paused/completed state with a false RUNNING/ENQUEUED label.
                    if (!terminalState && freshHeartbeat) workerState = "RUNNING";
                    else if (!terminalState && active) workerState = "ENQUEUED";
                    else if (!terminalState && ("RUNNING".equals(workerState) || "ENQUEUED".equals(workerState))) {
                        workerState = "INTERRUPTED";
                    }
                }
                if (bookDirectory != null) {
                    File pendingAlignmentDirectory = new File(bookDirectory, "pending-unaligned");
                    File[] pendingAlignmentFiles = pendingAlignmentDirectory.listFiles();
                    if (pendingAlignmentFiles != null) {
                        for (File pendingFile : pendingAlignmentFiles) {
                            if (pendingFile.isFile() && pendingFile.getName().endsWith(".json")) {
                                pendingAlignmentPayloads++;
                                pendingAlignmentBytes += Math.max(0L, pendingFile.length());
                            }
                        }
                    }
                    File manifestFile = new File(bookDirectory, "export-manifest.properties");
                    if (manifestFile.isFile()) {
                        Properties manifest = new Properties();
                        try (FileInputStream input = new FileInputStream(manifestFile)) {
                            manifest.load(input);
                        }
                        if (!readId.equals(manifest.getProperty("readId", ""))
                                || !voiceId.equals(manifest.getProperty("voiceId", ""))) {
                            throw new IOException("Checkpoint identity does not match this book and voice.");
                        }
                        int declaredCompleted = Integer.parseInt(manifest.getProperty("completedCount", "0"));
                        total = Integer.parseInt(manifest.getProperty("totalChapters", "0"));
                        if (total < 0 || total > MAX_CHAPTERS || declaredCompleted < 0 || declaredCompleted > total) {
                            throw new IOException("Checkpoint chapter counts are invalid.");
                        }
                        File canonicalDirectory = bookDirectory.getCanonicalFile();
                        for (int i = 0; i < total; i++) {
                            String entry = manifest.getProperty("completed." + i);
                            if (entry == null) continue;
                            String[] fields = entry.split("\\|", -1);
                            if (fields.length != 7) { damaged++; continue; }
                            try {
                                int chapterIndex = Integer.parseInt(fields[0]);
                                long expectedBytes = Long.parseLong(fields[2]);
                                String expectedHash = fields[4].toLowerCase(Locale.ROOT);
                                if (chapterIndex != i || expectedBytes <= 0
                                        || !expectedHash.matches("[0-9a-f]{64}")) { damaged++; continue; }
                                File chapterFile = new File(bookDirectory, fields[1]);
                                if (!chapterFile.getName().equals(fields[1])
                                        || !chapterFile.getCanonicalFile().toPath().startsWith(canonicalDirectory.toPath())
                                        || !chapterFile.isFile() || chapterFile.length() != expectedBytes
                                        || !expectedHash.equals(sha256(chapterFile))) { damaged++; continue; }
                                completed++;
                                verifiedBytes += expectedBytes;
                            } catch (Exception ignored) {
                                damaged++;
                            }
                        }
                        int sidecarCount = countVerifiedChapterSidecars(bookDirectory);
                        completed = Math.max(completed, sidecarCount);
                        verifiedBytes = Math.max(verifiedBytes, sumVerifiedChapterSidecarBytes(bookDirectory));
                        damaged = total - completed;
                    }
                }
                if (total == 0) {
                    SharedPreferences requestPreferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                    String requestPath = requestPreferences.getString(PREF_REQUEST_PATH, null);
                    if (requestPath != null && new File(requestPath).isFile()) {
                        try {
                            JSONObject request = new JSONObject(readUtf8(new File(requestPath)));
                            JSONArray requestedChapters = request.optJSONArray("chapters");
                            JSONArray selectedChapters = request.optJSONArray("selectedChapterIndices");
                            total = selectedChapters != null && selectedChapters.length() > 0
                                    ? selectedChapters.length()
                                    : (requestedChapters == null ? 0 : requestedChapters.length());
                        } catch (Throwable ignored) {}
                    }
                    if (bookDirectory != null) {
                        completed = Math.max(completed, countVerifiedChapterSidecars(bookDirectory));
                        verifiedBytes = Math.max(verifiedBytes, sumVerifiedChapterSidecarBytes(bookDirectory));
                    }
                    damaged = Math.max(0, total - completed);
                }
            } catch (Throwable failure) {
                warning = "The saved checkpoint could not be fully checked: "
                        + (failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
                completed = 0;
                total = 0;
                verifiedBytes = 0L;
            }
            final int verified = completed;
            final int chapters = total;
            final int invalid = damaged;
            final long bytes = verifiedBytes;
            final int pendingPayloadCount = pendingAlignmentPayloads;
            final long pendingPayloadBytes = pendingAlignmentBytes;
            final String issue = warning;
            final String stateText = workerState;
            final String stageText = workerStage;
            final String errorText = workerError;
            activity.runOnUiThread(() -> {
                if (checking.isShowing()) checking.dismiss();
                if (activity.isFinishing()) return;
                SharedPreferences preferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                boolean paused = isPausedFor(preferences, readId, voiceId);
                boolean pending = preferences.getBoolean(PREF_PENDING, false)
                        && readId.equals(preferences.getString(PREF_READ_ID, ""));
                StringBuilder message = new StringBuilder();
                if (!issue.isEmpty()) message.append(issue).append("\n\n");
                if (chapters > 0) {
                    message.append("Verified chapters: ").append(verified).append(" / ").append(chapters)
                            .append("\nCheckpoint audio: ").append(android.text.format.Formatter.formatFileSize(activity, bytes))
                            .append("\nDamaged or missing checkpoints: ").append(Math.max(invalid, chapters - verified));
                } else {
                    message.append("No verified playback-stream chapter checkpoints have been saved for this book and voice yet.");
                }
                if (pendingPayloadCount > 0) {
                    message.append("\nPending unaligned audio preserved for retry: ")
                            .append(pendingPayloadCount).append(" payload(s) (")
                            .append(android.text.format.Formatter.formatFileSize(activity, pendingPayloadBytes))
                            .append(").");
                }
                message.append("\n\nNormal playback stream: ")
                        .append(streamingServiceRef == null ? "Not initialized — open the book in the player first." : "Available");
                message.append("\nExport request: ").append(paused ? "Paused — waiting for your retry"
                        : pending ? "Pending / resumable" : "None");
                message.append("\n\nBackground worker: ").append(stateText);
                if (stageText != null && !stageText.isEmpty()) message.append(" — ").append(stageText);
                if (errorText != null && !errorText.isEmpty()) message.append("\nLast worker error: ").append(errorText);
                message.append("\n\nCompleted chapter files are rechecked with SHA-256 before they are reused.");
                String lastOutputUri = preferences.getString(PREF_LAST_OUTPUT_URI, null);
                String lastOutputTitle = preferences.getString(PREF_LAST_OUTPUT_TITLE, null);
                if (lastOutputUri != null && !lastOutputUri.isEmpty()) {
                    message.append("\n\nLast completed M4B: ")
                            .append(lastOutputTitle == null || lastOutputTitle.isEmpty() ? "Audiobook" : lastOutputTitle);
                }
                AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle("Export progress")
                        .setMessage(message.toString());
                if (pending) builder.setPositiveButton("Resume export", (dialog, which) -> resumePendingExport(activity));
                else if (lastOutputUri != null && !lastOutputUri.isEmpty()) {
                    builder.setPositiveButton("Open last M4B", (dialog, which) -> openLastExport(activity));
                } else builder.setPositiveButton("New export", (dialog, which) -> showExportStartOptions(activity));
                if (pending) builder.setNeutralButton("Cancel export", (dialog, which) -> cancelExport(activity));
                builder.setNegativeButton("Close", null).show();
            });
        }, "ElevenReader-Export-Status");
        verifier.setDaemon(true);
        verifier.start();
    }

    private static String safeLogValue(String value) {
        if (value == null) return "null";
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** Adds a diagnostics entry while the account/settings screen is composed. */
        /** Adds the exporter as a normal settings row above the existing Compose settings content. */
    public static void showSettingsDiagnosticsEntry() {
        Activity activity = getCurrentActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            try {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                android.view.View content = activity.findViewById(android.R.id.content);
                if (!(content instanceof android.view.ViewGroup)) return;
                android.view.ViewGroup root = (android.view.ViewGroup) content;
                final int entryId = 0x0e11d1a6;
                if (root.findViewById(entryId) != null) return;

                // Keep the Compose hierarchy intact; render a restrained, theme-aware
                // settings row as a sibling until a stable native Compose insertion point exists.
                android.widget.LinearLayout container = new android.widget.LinearLayout(activity);
                container.setId(entryId);
                container.setOrientation(android.widget.LinearLayout.VERTICAL);
                container.setBackgroundColor(resolveThemeColor(activity,
                        android.R.attr.colorBackground, android.graphics.Color.BLACK));

                android.view.View divider = new android.view.View(activity);
                divider.setBackgroundColor(resolveThemeColor(activity, android.R.attr.listDivider,
                        0x33000000));
                container.addView(divider, new android.widget.LinearLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, settingsDp(activity, 0.5f))));

                android.widget.LinearLayout row = new android.widget.LinearLayout(activity);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                row.setPadding(settingsDp(activity, 24), settingsDp(activity, 12),
                        settingsDp(activity, 20), settingsDp(activity, 12));
                row.setMinimumHeight(settingsDp(activity, 64));
                android.util.TypedValue selectableBackground = new android.util.TypedValue();
                if (activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground,
                        selectableBackground, true) && selectableBackground.resourceId != 0) {
                    row.setBackgroundResource(selectableBackground.resourceId);
                } else {
                    row.setBackgroundResource(android.R.drawable.list_selector_background);
                }
                row.setClickable(true);
                row.setContentDescription("Audiobook exporter settings");
                row.setFocusable(true);

                android.widget.ImageView icon = new android.widget.ImageView(activity);
                icon.setImageResource(android.R.drawable.ic_menu_manage);
                android.util.TypedValue iconTint = new android.util.TypedValue();
                if (activity.getTheme().resolveAttribute(android.R.attr.textColorSecondary, iconTint, true)) {
                    icon.setColorFilter(iconTint.data, android.graphics.PorterDuff.Mode.SRC_IN);
                }
                icon.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
                row.addView(icon, new android.widget.LinearLayout.LayoutParams(
                        settingsDp(activity, 24), settingsDp(activity, 24)));

                android.widget.LinearLayout labels = new android.widget.LinearLayout(activity);
                labels.setOrientation(android.widget.LinearLayout.VERTICAL);
                labels.setPadding(settingsDp(activity, 16), 0, settingsDp(activity, 8), 0);
                android.widget.TextView title = new android.widget.TextView(activity);
                title.setText("Audiobook exporter");
                title.setTextSize(16f);
                title.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.NORMAL);
                title.setTextColor(resolveThemeColor(activity, android.R.attr.textColorPrimary,
                        android.graphics.Color.WHITE));
                android.widget.TextView subtitle = new android.widget.TextView(activity);
                subtitle.setText("Create M4B audiobooks and view diagnostics");
                subtitle.setTextSize(13f);
                subtitle.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary,
                        android.graphics.Color.LTGRAY));
                labels.addView(title);
                labels.addView(subtitle);
                row.addView(labels, new android.widget.LinearLayout.LayoutParams(
                        0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                android.widget.TextView chevron = new android.widget.TextView(activity);
                chevron.setText("›");
                chevron.setTextSize(24f);
                chevron.setGravity(android.view.Gravity.CENTER);
                chevron.setTextColor(resolveThemeColor(activity, android.R.attr.textColorSecondary,
                        android.graphics.Color.LTGRAY));
                row.addView(chevron, new android.widget.LinearLayout.LayoutParams(
                        settingsDp(activity, 20), android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
                row.setOnClickListener(v -> showExportChoices(activity));
                container.addView(row);

                android.widget.FrameLayout.LayoutParams params =
                        new android.widget.FrameLayout.LayoutParams(
                                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                                android.view.Gravity.BOTTOM);
                root.addView(container, params);
                ExportLogStore.recordEvent("settings_patch_tools_row_attached");
            } catch (Throwable failure) {
                ExportLogStore.recordException("settings_patch_tools_row_attach_failed", failure);
                ExportLogStore.recordEvent("settings_patch_tools_row_failed="
                        + failure.getClass().getName());
                Log.e("ElevenReaderExport", "Settings patch tools row attachment failed", failure);
            }
        });
    }

    private static int resolveThemeColor(Context context, int attribute, int fallback) {
        try {
            android.util.TypedValue value = new android.util.TypedValue();
            if (context.getTheme().resolveAttribute(attribute, value, true)) {
                if (value.resourceId != 0) return context.getResources().getColor(value.resourceId);
                return value.data;
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static void showPatchSettings(Activity activity) {
        showExportChoices(activity);
    }

    private static void beginExport(Activity activity) {
        beginExport(activity, null, true);
    }

    private static void beginExport(Activity activity, ExportSelection selection) {
        beginExport(activity, selection, true);
    }

        private static void beginExport(Activity activity, ExportSelection selection, boolean previewBeforeAssembly) {
        if (activity == null || activity.isFinishing()) return;
        ExportLogStore.initialize(activity);
        SharedPreferences existing = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (existing.getBoolean(PREF_PENDING, false)) {
            String existingState = existing.getString(PREF_UIDT_STATE, "PENDING");
            ExportLogStore.recordEvent("new_export_blocked_existing_request state=" + safeLogValue(existingState));
            new AlertDialog.Builder(activity).setTitle("An export is already pending")
                    .setMessage("The existing audiobook export must be resumed or cancelled before starting another one. Its verified chapter files will be kept.")
                    .setPositiveButton("View export progress", (dialog, which) -> showExportStatus(activity))
                    .setNegativeButton("Cancel", null).show();
            return;
        }
        final Object readMetaForExport = currentReadMeta;
        if (readMetaForExport == null || !hasReadMetaShape(readMetaForExport)) {
            new AlertDialog.Builder(activity).setTitle("Export unavailable")
                    .setMessage("Book information is not ready yet. Open the book in ElevenReader's player and try again.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        try {
            ExportLogStore.recordEvent("m4b_export_begin_entered");
            JSONObject request = buildExportRequest(readMetaForExport, selection);
            JSONArray requestedSelection = request.optJSONArray("selectedChapterIndices");
            ExportLogStore.recordEvent("m4b_export_selection_built selected="
                    + (requestedSelection == null ? 0 : requestedSelection.length())
                    + " total=" + request.optJSONArray("chapters").length()
                    + " key=" + safeLogValue(request.optString("selectionKey", "all")));
            SharedPreferences streamPreferences = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String wsBase = streamPreferences.getString(PREF_STREAM_WS_BASE, null);
            String streamReadId = streamPreferences.getString(PREF_STREAM_READ_ID, null);
            if (wsBase == null || wsBase.trim().isEmpty() || !request.getString("readId").equals(streamReadId)) {
                throw new IOException("Please play the book once first, then start the audiobook export again.");
            }
            request.put("wsBase", wsBase);
            String expressiveness = streamPreferences.getString(PREF_STREAM_EXPRESSIVENESS, null);
            if (expressiveness != null && !expressiveness.trim().isEmpty()) {
                request.put("expressiveness", expressiveness);
            }
            ExportLogStore.recordEvent("m4b_export_request_metadata_built stream_config_present=true");
            String readId = request.getString("readId");
            String voiceId = request.getString("voiceId");
            String selectionKey = request.optString("selectionKey", "all");
            File requestDirectory = new File(activity.getFilesDir(), "elevenreader-export-requests");
            if (!requestDirectory.isDirectory() && !requestDirectory.mkdirs()) {
                throw new IOException("Could not create the persistent export request directory.");
            }
            File requestFile = new File(requestDirectory, UUID.randomUUID().toString() + ".json");
            byte[] bytes = request.toString().getBytes("UTF-8");
            try (FileOutputStream output = new FileOutputStream(requestFile)) {
                output.write(bytes);
                output.getFD().sync();
            }
            String workName = workNameFor(readId, selectionKey);
            // Do not cancel a different request here. The single-request guard above
            // and the scheduler guard below ensure an active worker is never replaced.
            persistPendingExport(activity, readId, voiceId);
            activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putString(PREF_REQUEST_PATH, requestFile.getAbsolutePath())
                    .putString(PREF_WORK_NAME, workName)
                    .commit();
            ExportLogStore.recordEvent("m4b_export_request_persisted request=" + requestFile.getName()
                    + " selection=" + safeLogValue(selectionKey)
                    + " selected_count=" + (requestedSelection == null ? 0 : requestedSelection.length()));
            enqueueExportWork(activity.getApplicationContext(), requestFile, workName, true);
            ExportLogStore.recordEvent("m4b_export_enqueue_returned");
            Toast.makeText(activity, "M4B export started. Progress is shown in the notification.", Toast.LENGTH_LONG).show();
        } catch (Throwable failure) {
            ExportLogStore.recordException("m4b_export_begin_failed", failure);
            ExportLogStore.recordEvent("m4b_export_begin_failed=" + failure.getClass().getName());
            try {
                new AlertDialog.Builder(activity).setTitle("Export could not start")
                        .setMessage(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage())
                        .setPositiveButton("OK", null).show();
            } catch (Throwable dialogFailure) {
                ExportLogStore.recordException("m4b_export_error_dialog_failed", dialogFailure);
                Log.e("ElevenReaderExport", "Could not show export failure dialog", dialogFailure);
            }
        }
    }

    private static boolean awaitPreviewDecision(Activity activity, File chapterDirectory) throws IOException {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean proceed = new AtomicBoolean(false);
        activity.runOnUiThread(() -> {
            if (activity.isFinishing()) { latch.countDown(); return; }
            AlertDialog dialog = new AlertDialog.Builder(activity)
                    .setTitle("Preview reconstructed audio")
                    .setMessage("The selected chapter audio has been reconstructed and checkpointed. Play a 30-second sample before assembling the M4B?")
                    .setPositiveButton("Continue to M4B", (d, w) -> { proceed.set(true); latch.countDown(); })
                    .setNeutralButton("Play 30-second sample", null)
                    .setNegativeButton("Cancel export", (d, w) -> latch.countDown())
                    .create();
            dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                    .setOnClickListener(v -> previewFirstChapter(activity, chapterDirectory)));
            dialog.setOnCancelListener(d -> latch.countDown());
            dialog.show();
        });
        try {
            if (!latch.await(30, java.util.concurrent.TimeUnit.MINUTES)) {
                throw new IOException("Timed out waiting for preview confirmation.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Export was interrupted while waiting for preview.", interrupted);
        }
        return proceed.get();
    }

    private static boolean hasReadMetaShape(Object value) {
        try {
            value.getClass().getMethod("getReadId");
            value.getClass().getMethod("getChapters");
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String stringGetter(Object target, String method) {
        try {
            Object value = target.getClass().getMethod(method).invoke(target);
            return value == null ? "" : value.toString().trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String listGetter(Object target, String method) {
        try {
            Object value = target.getClass().getMethod(method).invoke(target);
            if (!(value instanceof List)) return "";
            List<?> items = (List<?>) value;
            List<String> values = new ArrayList<>();
            for (Object item : items) {
                if (item != null && !item.toString().trim().isEmpty()) values.add(item.toString().trim());
            }
            return android.text.TextUtils.join(", ", values);
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String encodeMetadata(String value) throws IOException {
        return Base64.encodeToString((value == null ? "" : value).getBytes("UTF-8"), Base64.NO_WRAP);
    }

    private static String coverUrlOf(Object readMeta) {
        try {
            Object value = readMeta.getClass().getMethod("getCoverImageUrls").invoke(readMeta);
            if (value instanceof Map) {
                Map<?, ?> urls = (Map<?, ?>) value;
                String selected = null;
                int bestScore = -1;
                for (Map.Entry<?, ?> entry : urls.entrySet()) {
                    if (entry.getValue() == null) continue;
                    String url = entry.getValue().toString().trim();
                    String key = entry.getKey() == null ? "" : entry.getKey().toString().toLowerCase(Locale.ROOT);
                    int score = key.contains("original") ? 4 : key.contains("large") ? 3
                            : key.contains("high") ? 2 : key.contains("medium") ? 1 : 0;
                    if (!url.isEmpty() && score > bestScore) {
                        selected = url;
                        bestScore = score;
                    }
                }
                if (selected != null) return selected;
            }
        } catch (Throwable ignored) {
            // Some imported reads do not have remote cover variants.
        }
        return stringGetter(readMeta, "getArticleImageUrl");
    }

    private static boolean isTrustedCoverUrl(URL url) {
        String host = url.getHost().toLowerCase(Locale.ROOT);
        return "https".equalsIgnoreCase(url.getProtocol())
                && (url.getPort() == -1 || url.getPort() == 443)
                && (host.equals("elevenlabs.io") || host.endsWith(".elevenlabs.io")
                || host.equals("elevenreader.io") || host.endsWith(".elevenreader.io")
                || host.equals("storage.googleapis.com"));
    }

    private static File downloadCover(Context context, String coverUrl, File directory) {
        if (coverUrl == null || coverUrl.trim().isEmpty()) return null;
        File jpg = new File(directory, "cover.jpg");
        File png = new File(directory, "cover.png");
        if (jpg.isFile() && jpg.length() > 0) return jpg;
        if (png.isFile() && png.length() > 0) return png;
        HttpURLConnection connection = null;
        File temp = new File(directory, "cover.partial");
        if (temp.exists()) temp.delete();
        try {
            URL url = new URL(coverUrl);
            int response = -1;
            for (int redirects = 0; redirects <= 3; redirects++) {
                if (!isTrustedCoverUrl(url)) return null;
                connection = (HttpURLConnection) url.openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(15000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("User-Agent", "ElevenReader-Audiobook-Exporter/1.0");
                response = connection.getResponseCode();
                if (response >= 300 && response < 400) {
                    String location = connection.getHeaderField("Location");
                    connection.disconnect();
                    connection = null;
                    if (location == null || redirects == 3) return null;
                    url = new URL(url, location);
                    continue;
                }
                break;
            }
            if (connection == null || response < 200 || response >= 300) return null;
            String type = connection.getContentType();
            boolean isJpeg = type != null && (type.toLowerCase(Locale.ROOT).contains("image/jpeg")
                    || type.toLowerCase(Locale.ROOT).contains("image/jpg"));
            boolean isPng = type != null && type.toLowerCase(Locale.ROOT).contains("image/png");
            if (!isJpeg && !isPng) return null;
            long length = connection.getContentLengthLong();
            if (length > 10L * 1024L * 1024L) return null;
            try (java.io.InputStream input = connection.getInputStream();
                 FileOutputStream output = new FileOutputStream(temp)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > 10L * 1024L * 1024L) throw new IOException("Cover image exceeds the size limit.");
                    output.write(buffer, 0, count);
                }
                output.flush();
                output.getFD().sync();
            }
            byte[] prefix = readPrefix(temp, 8);
            if (isJpeg && (prefix.length < 3 || (prefix[0] & 0xff) != 0xff
                    || (prefix[1] & 0xff) != 0xd8 || (prefix[2] & 0xff) != 0xff)) {
                temp.delete();
                return null;
            }
            if (isPng && (prefix.length < 8 || prefix[0] != (byte) 0x89 || prefix[1] != 0x50
                    || prefix[2] != 0x4e || prefix[3] != 0x47)) {
                temp.delete();
                return null;
            }
            File target = isJpeg ? jpg : png;
            moveReplacing(temp, target);
            return target;
        } catch (Throwable ignored) {
            temp.delete();
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String lastUsedVoiceIdOf(Object readMeta) {
        try {
            Object value = readMeta.getClass().getMethod("getLastUsedVoiceId").invoke(readMeta);
            return value == null ? null : value.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

        private static String voiceIdOf(Object readMeta) {
        return lastUsedVoiceIdOf(readMeta);
    }

    private static String readIdOf(Object readMeta) {
        try {
            return (String) readMeta.getClass().getMethod("getReadId").invoke(readMeta);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean sameRead(String expected, Object readMeta) {
        return expected != null && expected.equals(readIdOf(readMeta));
    }

    private static Object invokeOriginalCallback(Object callback, Object action) {
        if (callback == null || action == null) return unitValue();
        try {
            ClassLoader loader = callback.getClass().getClassLoader();
            Class<?> sourceType = Class.forName(
                    "io.elevenlabs.domain.Analytics$Event$PlayerActionSource", false, loader);
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object source = Enum.valueOf((Class<? extends Enum>) sourceType, "ActionsSheetMenuItem");
            // Invoke the Kotlin Function2 contract directly. Do not select an
            // arbitrary obfuscated "invoke" overload from the callback class.
            Class<?> function2 = Class.forName("kotlin.jvm.functions.Function2", false, loader);
            Method invoke = function2.getMethod("invoke", Object.class, Object.class);
            return invoke.invoke(callback, action, source);
        } catch (Throwable failure) {
            Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) failure).getCause() != null
                    ? ((java.lang.reflect.InvocationTargetException) failure).getCause() : failure;
            ExportLogStore.recordEvent("original_download_callback_failed=" + cause.getClass().getName()
                    + ":" + String.valueOf(cause.getMessage()));
            Log.e("ElevenReaderExport", "Original download callback failed", cause);
        }
        return unitValue();
    }

    private static Object unitValue() {
        try {
            java.lang.reflect.Field field = Class.forName("vta").getDeclaredField("a");
            field.setAccessible(true);
            return field.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Convenience entry point for the player patch. ReadMeta and its domain
     * models remain owned by ElevenReader; reflection avoids bundling duplicate
     * copies of app classes into the extension APK.
     */
    public static File exportReadMeta(Context context, Object readMeta, File outputDirectory)
            throws IOException, JSONException {
        return exportReadMeta(context, readMeta, outputDirectory, null);
    }

    public static File exportReadMeta(
            Context context, Object readMeta, File outputDirectory, ExportProgressListener progressListener
    ) throws IOException, JSONException {
        return exportReadMeta(context, readMeta, outputDirectory, progressListener, null, null);
    }

        private static File exportReadMeta(
            Context context, Object readMeta, File outputDirectory,
            ExportProgressListener progressListener, AtomicBoolean cancelSignal,
            ExportSelection selection
    ) throws IOException, JSONException {
        if (readMeta == null) throw new IllegalArgumentException("Current book metadata is unavailable.");
        try {
            String readId = (String) readMeta.getClass().getMethod("getReadId").invoke(readMeta);
            String title = (String) readMeta.getClass().getMethod("getTitle").invoke(readMeta);
            String author = stringGetter(readMeta, "getAuthor");
            String narrator = listGetter(readMeta, "getNarrators");
            String language = stringGetter(readMeta, "getLanguage");
            String genre = listGetter(readMeta, "getGenre");
            String publicationDate = stringGetter(readMeta, "getPublicationDate");
            String description = stringGetter(readMeta, "getDescription");
            String coverUrl = coverUrlOf(readMeta);
            boolean drm = ((Boolean) readMeta.getClass().getMethod("getUseDrm").invoke(readMeta)).booleanValue();
            if (drm) throw new IOException("DRM-protected books cannot be exported.");
            String voiceId = lastUsedVoiceIdOf(readMeta);
            if (voiceId == null || voiceId.trim().isEmpty()) {
                throw new IOException("Select a voice in ElevenReader before starting the M4B export.");
            }
            Object chapterValue = readMeta.getClass().getMethod("getChapters").invoke(readMeta);
            if (!(chapterValue instanceof List)) throw new IOException("ElevenReader chapter metadata is unavailable.");

            JSONArray chapters = new JSONArray();
            for (Object chapter : (List<?>) chapterValue) {
                JSONObject row = new JSONObject();
                row.put("index", ((Number) chapter.getClass().getMethod("getIndex").invoke(chapter)).intValue());
                row.put("title", chapter.getClass().getMethod("getChapterName").invoke(chapter));
                row.put("startingCharOffset", ((Number) chapter.getClass().getMethod("getStartingCharOffset").invoke(chapter)).longValue());
                row.put("charCount", ((Number) chapter.getClass().getMethod("getCharCount").invoke(chapter)).longValue());
                row.put("drmProtected", false);
                chapters.put(row);
            }
            if (progressListener != null) progressListener.onProgress(0, chapters.length());
            SharedPreferences streamPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String wsBase = streamPreferences.getString(PREF_STREAM_WS_BASE, null);
            String expressiveness = streamPreferences.getString(PREF_STREAM_EXPRESSIVENESS, null);
            return exportPlaybackBook(context, readId, voiceId, wsBase, expressiveness, title, author, narrator,
                    language, genre, publicationDate, description, coverUrl, chapters,
                    outputDirectory, progressListener, cancelSignal, selection, false, "all");
        } catch (IOException | JSONException failure) {
            throw failure;
        } catch (ReflectiveOperationException | ClassCastException failure) {
            throw new IOException("This ElevenReader version does not expose the expected book metadata.", failure);
        }
    }

            private static File exportPlaybackBook(
            Context context, String readId, String voiceId, String wsBase, String expressiveness, String bookTitle,
            String author, String narrator, String language, String genre,
            String publicationDate, String description, String coverUrl,
            JSONArray chapters, File outputDirectory, ExportProgressListener progressListener,
            AtomicBoolean cancelSignal, ExportSelection selection, boolean assembleOnly,
            String checkpointSelectionKey
    ) throws IOException, JSONException {
        if (context == null || readId == null || voiceId == null
                || bookTitle == null || bookTitle.trim().isEmpty()) {
            throw new IllegalArgumentException("Book, voice, and context are required.");
        }
        requireSafeSegment(readId, "readId");
        requireSafeSegment(voiceId, "voiceId");
        if (chapters == null || chapters.length() < 1 || chapters.length() > MAX_CHAPTERS) {
            throw new IOException("Invalid chapter list.");
        }
        if (!assembleOnly && streamingServiceRef == null) {
            throw new IOException("ElevenReader's normal playback service is not initialized. Open the book in the player and retry.");
        }
        if (!outputDirectory.isDirectory() && !outputDirectory.mkdirs()) {
            throw new IOException("Could not create export directory.");
        }
        reportExportStage(progressListener, assembleOnly
                ? "Checking saved chapter checkpoints"
                : "Preparing selected chapter list");

        List<ChapterRow> allRows = new ArrayList<>(chapters.length());
        Set<Integer> indices = new HashSet<>();
        for (int i = 0; i < chapters.length(); i++) {
            JSONObject item = chapters.getJSONObject(i);
            int index = item.getInt("index");
            long start = item.getLong("startingCharOffset");
            long length = item.getLong("charCount");
            String title = item.optString("title", "Chapter " + (i + 1));
            if (index < 0 || index >= chapters.length() || !indices.add(index)
                    || start < 0 || length <= 0 || start > Long.MAX_VALUE - length) {
                throw new IOException("Chapter " + (i + 1) + " has invalid playback text boundaries.");
            }
            allRows.add(new ChapterRow(index, title, start, start + length));
        }
        Collections.sort(allRows, Comparator.comparingInt(row -> row.index));
        for (int i = 0; i < allRows.size(); i++) {
            ChapterRow row = allRows.get(i);
            if (row.index != i) throw new IOException("Chapter numbering is not contiguous.");
            if (i > 0 && row.start < allRows.get(i - 1).end) {
                throw new IOException("Chapter character ranges overlap; refusing to duplicate or misalign generated audio.");
            }
        }

        List<ChapterRow> rows = new ArrayList<>();
        for (ChapterRow row : allRows) {
            if (selection == null || selection.includes(row.index)) {
                rows.add(new ChapterRow(rows.size(), row.title, row.start, row.end, row.index));
            }
        }
        if (rows.isEmpty()) throw new IOException("Select at least one chapter to export.");

        String directoryKey = selection == null ? "all" : selection.key;
        String selectionSuffix = "all".equals(directoryKey)
                ? "" : "-sel-" + safeBookName(directoryKey);
        File bookDirectory = new File(outputDirectory, safeBookName(readId) + "-"
                + safeBookName(voiceId) + "-playback" + selectionSuffix);
        String sourceKey = checkpointSelectionKey == null || checkpointSelectionKey.isEmpty()
                ? "all" : checkpointSelectionKey;
        String sourceSuffix = "all".equals(sourceKey) ? "" : "-sel-" + safeBookName(sourceKey);
        File sourceBookDirectory = new File(outputDirectory, safeBookName(readId) + "-"
                + safeBookName(voiceId) + "-playback" + sourceSuffix);
        if (!bookDirectory.isDirectory() && !bookDirectory.mkdirs()) {
            throw new IOException("Could not create the book checkpoint directory.");
        }
        if (assembleOnly) {
            File[] sourceSidecars = sourceBookDirectory.listFiles((parent, name) ->
                    name.matches("chapter-[0-9]{5}\\.meta\\.json"));
            ExportLogStore.recordEvent("m4b_saved_source_resolved key=" + safeLogValue(sourceKey)
                    + " directoryExists=" + sourceBookDirectory.isDirectory()
                    + " sidecarCount=" + (sourceSidecars == null ? -1 : sourceSidecars.length));
            if (!sourceBookDirectory.isDirectory()) {
                throw new IOException("The saved chapter checkpoint directory no longer exists.");
            }
        }
        cleanupStaleCaptureDirectories(bookDirectory);
        downloadCover(context, coverUrl, bookDirectory);
        File manifestFile = new File(bookDirectory, "export-manifest.properties");
        Properties manifest = loadManifest(manifestFile, readId, voiceId, rows.size());
        java.util.SortedMap<Integer, ChapterResult> completed = new java.util.TreeMap<>();
        List<ChapterRow> missing = new ArrayList<>();
        if (assembleOnly) {
            Properties sourceManifest = new Properties();
            File sourceManifestFile = new File(sourceBookDirectory, "export-manifest.properties");
            if (sourceManifestFile.isFile()) {
                try (FileInputStream input = new FileInputStream(sourceManifestFile)) {
                    sourceManifest.load(input);
                }
            }
            for (ChapterRow row : rows) {
                if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
                ChapterRow sourceRow = new ChapterRow(row.sourceIndex, row.title, row.start, row.end);
                // The chapter manager verifies SHA-256 sidecars directly. Older and
                // interrupted exports can legitimately have valid sidecars before the
                // periodic manifest flush, so assembly must use the same source of truth
                // instead of treating those chapters as missing.
                ChapterResult saved = verifyExistingChapter(sourceBookDirectory, sourceManifest, sourceRow);
                if (saved == null) {
                    saved = verifyChapterSidecar(sourceBookDirectory, sourceRow);
                }
                if (saved == null) {
                    missing.add(row);
                    continue;
                }
                String extension = saved.file.getName().contains(".")
                        ? saved.file.getName().substring(saved.file.getName().lastIndexOf('.')) : ".m4a";
                File target = new File(bookDirectory, String.format(Locale.ROOT,
                        "chapter-%05d-saved%s", row.index + 1, extension));
                if (!saved.file.getCanonicalFile().equals(target.getCanonicalFile())) {
                    Files.copy(saved.file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                long bytes = target.length();
                String digest = sha256(target);
                if (bytes <= 0 || !digest.equals(saved.sha256)) {
                    throw new IOException("Saved chapter " + (row.sourceIndex + 1) + " failed verification while preparing the selected M4B.");
                }
                ChapterResult outputResult = new ChapterResult(row.index, row.title, target, bytes,
                        saved.chunkCount, digest, saved.durationMs);
                writeChapterSidecar(bookDirectory, outputResult);
                completed.put(row.index, outputResult);
            }
        } else {
            for (ChapterRow row : rows) {
                if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
                ChapterResult existing = verifyExistingChapter(bookDirectory, manifest, row);
                if (existing != null) completed.put(row.index, existing);
                else missing.add(row);
            }
        }
        ExportLogStore.recordEvent("chapter_checkpoint_scan_complete verified=" + completed.size()
                + " missing=" + missing.size() + " selected=" + rows.size()
                + " assembleOnly=" + assembleOnly);
        reportExportStage(progressListener, "Verified " + completed.size() + " of "
                + rows.size() + " selected chapter checkpoints");
        if (progressListener != null) progressListener.onProgress(completed.size(), rows.size());

        if (assembleOnly && !missing.isEmpty()) {
            throw new IOException("Assemble saved audio requires every selected chapter to have a verified checkpoint. "
                    + missing.size() + " selected chapter(s) are not saved; your saved audio has not been changed.");
        }
        if (!missing.isEmpty()) {
            reportExportStage(progressListener, "Generating audio for " + missing.size() + " chapters");
            if (wsBase == null || wsBase.trim().isEmpty()) {
                throw new IOException("Saved audio is incomplete. Play the book once before generating missing chapters.");
            }
            if (streamingServiceRef == null) {
                throw new IOException("ElevenReader's normal playback service is not initialized. Open the book in the player and retry.");
            }
        }
        Object isolatedService = missing.isEmpty() ? null : cloneStreamingService(streamingServiceRef, context);
        List<ChapterRow> group = new ArrayList<>();
        int groupNumber = 0;
        for (int missingIndex = 0; missingIndex <= missing.size(); missingIndex++) {
            ChapterRow next = missingIndex < missing.size() ? missing.get(missingIndex) : null;
            boolean split = next == null;
            if (!split && !group.isEmpty()) {
                ChapterRow previous = group.get(group.size() - 1);
                split = next.index != previous.index + 1 || next.start > previous.end;
            }
            if (split && !group.isEmpty()) {
                ChapterRow first = group.get(0);
                ChapterRow last = group.get(group.size() - 1);
                File captureDirectory = new File(bookDirectory,
                        "capture-range-" + first.index + "-" + last.index + "-" + groupNumber++ + "-" + UUID.randomUUID().toString());
                captureAndExportRange(isolatedService, readId, voiceId, wsBase, expressiveness, group, captureDirectory,
                        bookDirectory, manifestFile, bookTitle, author, narrator, language, genre,
                        publicationDate, description, rows.size(), completed, progressListener, cancelSignal);
                group.clear();
            }
            if (next != null) group.add(next);
        }
        if (completed.size() != rows.size()) {
            throw new IOException("Not every selected chapter has a verified playback checkpoint.");
        }
        writeManifest(manifestFile, bookTitle, author, narrator, language, genre,
                publicationDate, description, readId, voiceId, rows.size(), completed);
        return bookDirectory;
    }

    // Legacy offline-cache export implementation intentionally removed. All export requests
    // are handled by exportPlaybackBook() and the isolated normal-playback streaming service.

    private static Properties loadManifest(File file, String readId, String voiceId, int total)
            throws IOException {
        Properties manifest = new Properties();
        if (!file.exists()) return manifest;
        if (!file.isFile()) throw new IOException("Export manifest is not a regular file.");
        try (FileInputStream input = new FileInputStream(file)) {
            manifest.load(input);
        }
        if (!("2".equals(manifest.getProperty("schema")) || "3".equals(manifest.getProperty("schema")))
                || !readId.equals(manifest.getProperty("readId"))
                || !voiceId.equals(manifest.getProperty("voiceId"))
                || !Integer.toString(total).equals(manifest.getProperty("totalChapters"))) {
            throw new IOException("Saved export belongs to a different book, voice, or chapter count.");
        }
        return manifest;
    }

        private static long sumVerifiedChapterSidecarBytes(File directory) {
        if (directory == null || !directory.isDirectory()) return 0L;
        File[] files = directory.listFiles((parent, name) -> name.matches("chapter-[0-9]{5}\\.meta\\.json"));
        if (files == null) return 0L;
        long total = 0L;
        for (File sidecar : files) {
            try {
                JSONObject json = new JSONObject(readUtf8(sidecar));
                String fileName = json.getString("fileName");
                long bytes = json.getLong("bytes");
                String digest = json.getString("sha256");
                File chapter = new File(directory, fileName);
                if (fileName.equals(chapter.getName()) && bytes > 0 && chapter.isFile()
                        && chapter.length() == bytes && digest.equals(sha256(chapter))) total += bytes;
            } catch (Throwable ignored) {}
        }
        return total;
    }

    private static int countVerifiedChapterSidecars(File directory) {
        if (directory == null || !directory.isDirectory()) return 0;
        File[] files = directory.listFiles((parent, name) ->
                name.matches("chapter-[0-9]{5}\\.meta\\.json"));
        if (files == null) return 0;
        int verified = 0;
        for (File sidecar : files) {
            try {
                JSONObject json = new JSONObject(readUtf8(sidecar));
                String fileName = json.getString("fileName");
                long bytes = json.getLong("bytes");
                String digest = json.getString("sha256");
                File chapter = new File(directory, fileName);
                if (fileName.equals(chapter.getName()) && bytes > 0 && chapter.isFile()
                        && chapter.length() == bytes && digest.equals(sha256(chapter))) verified++;
            } catch (Throwable ignored) {}
        }
        return verified;
    }

    private static void cleanupStaleCaptureDirectories(File bookDirectory) {
        if (bookDirectory == null || !bookDirectory.isDirectory()) return;
        File[] children = bookDirectory.listFiles();
        if (children == null) return;
        long staleBefore = System.currentTimeMillis() - 10L * 60L * 1000L;
        for (File child : children) {
            if (child.isDirectory() && child.getName().startsWith("capture-range-")
                    && child.lastModified() > 0L && child.lastModified() < staleBefore) {
                deleteDirectoryTree(child);
            }
        }
    }

    private static ChapterResult verifyExistingChapter(File directory, Properties manifest, ChapterRow row)
            throws IOException {
        String checkpoint = manifest.getProperty("completed." + row.index);
        if (checkpoint != null) {
            String[] fields = checkpoint.split("\\|", 7);
            if (fields.length == 7) {
                try {
                    int index = Integer.parseInt(fields[0]);
                    String fileName = fields[1];
                    long bytes = Long.parseLong(fields[2]);
                    int chunks = Integer.parseInt(fields[3]);
                    String digest = fields[4].toLowerCase(Locale.ROOT);
                    String title = new String(Base64.decode(fields[5], Base64.DEFAULT), "UTF-8");
                    long durationMs = Long.parseLong(fields[6]);
                    if (index == row.index && fileName.equals(new File(fileName).getName())
                            && !fileName.contains("\\") && bytes > 0 && chunks > 0
                            && digest.matches("[0-9a-f]{64}") && durationMs > 0 && title.equals(row.title)) {
                        File file = new File(directory, fileName);
                        if (file.getCanonicalFile().toPath().startsWith(directory.getCanonicalFile().toPath())
                                && file.isFile() && file.length() == bytes && digest.equals(sha256(file))) {
                            return new ChapterResult(index, title, file, bytes, chunks, digest, durationMs);
                        }
                    }
                } catch (RuntimeException | java.io.UnsupportedEncodingException ignored) {
                    // Fall through to the per-chapter durable sidecar.
                }
            }
        }
        return verifyChapterSidecar(directory, row);
    }

    private static File chapterSidecarFile(File directory, int index) {
        return new File(directory, String.format(Locale.ROOT, "chapter-%05d.meta.json", index + 1));
    }

    private static void writeChapterSidecar(File directory, ChapterResult result) throws IOException {
        JSONObject json = new JSONObject();
        try {
            json.put("index", result.index);
            json.put("title", result.title);
            json.put("fileName", result.file.getName());
            json.put("bytes", result.bytes);
            json.put("chunkCount", result.chunkCount);
            json.put("sha256", result.sha256);
            json.put("durationMs", result.durationMs);
        } catch (JSONException failure) {
            throw new IOException("Could not serialize chapter checkpoint.", failure);
        }
        File target = chapterSidecarFile(directory, result.index);
        File temporary = new File(directory, target.getName() + ".tmp");
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(json.toString().getBytes("UTF-8"));
            output.getFD().sync();
        }
        moveReplacing(temporary, target);
    }

    private static int resolveSavedChapterSourceIndex(JSONArray chapters, int checkpointIndex,
            String checkpointTitle, Set<Integer> alreadyMapped) {
        if (chapters == null || checkpointTitle == null) return -1;
        if (checkpointIndex >= 0 && checkpointIndex < chapters.length()
                && !alreadyMapped.contains(checkpointIndex)) {
            JSONObject candidate = chapters.optJSONObject(checkpointIndex);
            if (candidate != null && checkpointTitle.equals(candidate.optString("title", ""))) {
                return checkpointIndex;
            }
        }
        for (int i = 0; i < chapters.length(); i++) {
            if (alreadyMapped.contains(i)) continue;
            JSONObject candidate = chapters.optJSONObject(i);
            if (candidate != null && checkpointTitle.equals(candidate.optString("title", ""))) return i;
        }
        return -1;
    }

    private static ChapterResult verifyChapterSidecar(File directory, ChapterRow row) throws IOException {
        File sidecar = chapterSidecarFile(directory, row.index);
        if (!sidecar.isFile()) return null;
        try {
            JSONObject json = new JSONObject(readUtf8(sidecar));
            int index = json.getInt("index");
            String title = json.getString("title");
            String fileName = json.getString("fileName");
            long bytes = json.getLong("bytes");
            int chunks = json.getInt("chunkCount");
            String digest = json.getString("sha256").toLowerCase(Locale.ROOT);
            long durationMs = json.getLong("durationMs");
            if (index != row.index || !title.equals(row.title)
                    || fileName.isEmpty() || !fileName.equals(new File(fileName).getName())
                    || fileName.contains("\\") || bytes <= 0 || chunks <= 0
                    || !digest.matches("[0-9a-f]{64}") || durationMs <= 0) return null;
            File file = new File(directory, fileName);
            if (!file.getCanonicalFile().toPath().startsWith(directory.getCanonicalFile().toPath())
                    || !file.isFile() || file.length() != bytes || !digest.equals(sha256(file))) return null;
            return new ChapterResult(index, title, file, bytes, chunks, digest, durationMs);
        } catch (JSONException | RuntimeException failure) {
            // Older partial-selection checkpoints may use compact selection indices.
            // The manager maps those checkpoints back to the source chapter by title;
            // assembly performs the same title-based recovery below.
        }
        File[] candidates = directory.listFiles((parent, name) ->
                name.matches("chapter-[0-9]{5}\\.meta\\.json"));
        if (candidates == null) return null;
        Arrays.sort(candidates, Comparator.comparing(File::getName));
        for (File candidate : candidates) {
            try {
                JSONObject json = new JSONObject(readUtf8(candidate));
                if (!row.title.equals(json.optString("title", ""))) continue;
                String fileName = json.getString("fileName");
                long bytes = json.getLong("bytes");
                int chunks = json.getInt("chunkCount");
                String digest = json.getString("sha256").toLowerCase(Locale.ROOT);
                long durationMs = json.getLong("durationMs");
                File file = new File(directory, fileName);
                if (fileName.equals(file.getName()) && bytes > 0 && chunks > 0 && durationMs > 0
                        && digest.matches("[0-9a-f]{64}") && file.isFile() && file.length() == bytes
                        && digest.equals(sha256(file))
                        && file.getCanonicalFile().toPath().startsWith(directory.getCanonicalFile().toPath())) {
                    return new ChapterResult(json.getInt("index"), row.title, file, bytes, chunks, digest, durationMs);
                }
            } catch (JSONException | RuntimeException ignored) {
                // Continue looking for a matching durable sidecar.
            }
        }
        return null;
    }

    private static void writeManifest(
            File file,
            String bookTitle,
            String author,
            String narrator,
            String language,
            String genre,
            String publicationDate,
            String description,
            String readId,
            String voiceId,
            int total,
            java.util.SortedMap<Integer, ChapterResult> completed
    ) throws IOException {
        Properties manifest = new Properties();
        manifest.setProperty("schema", "3");
        manifest.setProperty("bookTitle", encodeMetadata(bookTitle));
        manifest.setProperty("bookAuthor", encodeMetadata(author));
        manifest.setProperty("bookNarrator", encodeMetadata(narrator));
        manifest.setProperty("bookLanguage", encodeMetadata(language));
        manifest.setProperty("bookGenre", encodeMetadata(genre));
        manifest.setProperty("bookPublicationDate", encodeMetadata(publicationDate));
        manifest.setProperty("bookDescription", encodeMetadata(description));
        manifest.setProperty("readId", readId);
        manifest.setProperty("voiceId", voiceId);
        manifest.setProperty("totalChapters", Integer.toString(total));
        manifest.setProperty("completedCount", Integer.toString(completed.size()));
        for (ChapterResult result : completed.values()) {
            String title = Base64.encodeToString(result.title.getBytes("UTF-8"), Base64.NO_WRAP);
            manifest.setProperty("completed." + result.index, result.index + "|" + result.file.getName()
                    + "|" + result.bytes + "|" + result.chunkCount + "|" + result.sha256 + "|" + title
                    + "|" + result.durationMs);
        }
        File temp = new File(file.getParentFile(), file.getName() + ".tmp");
        try (FileOutputStream stream = new FileOutputStream(temp)) {
            manifest.store(stream, "ElevenReader audiobook export checkpoint");
            stream.getFD().sync();
        }
        moveReplacing(temp, file);
    }

    private static Uri copyToDownloads(Context context, File source, AtomicBoolean cancelSignal,
                                        String requestId, CopyProgressListener progressListener) throws IOException {
        if (Build.VERSION.SDK_INT < 29) return null;
        if (source == null || !source.isFile() || source.length() <= 0L) {
            throw new IOException("The assembled M4B is missing or empty.");
        }
        long expectedBytes = source.length();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, source.getName());
        values.put(MediaStore.Downloads.MIME_TYPE, "audio/mp4");
        values.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ElevenReader");
        values.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = context.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("Could not create the Downloads export.");
        boolean inflightSaved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(PREF_INFLIGHT_REQUEST_ID, requestId)
                .putString(PREF_INFLIGHT_OUTPUT_URI, uri.toString())
                .putLong(PREF_INFLIGHT_EXPECTED_BYTES, expectedBytes)
                .commit();
        if (!inflightSaved) {
            context.getContentResolver().delete(uri, null, null);
            throw new IOException("Could not checkpoint the Downloads publication for safe recovery.");
        }
        try (FileInputStream input = new FileInputStream(source);
             java.io.OutputStream output = context.getContentResolver().openOutputStream(uri, "w")) {
            if (output == null) throw new IOException("Could not open the Downloads export.");
            byte[] buffer = new byte[COPY_BUFFER];
            int count;
            long copied = 0L;
            long total = source.length();
            while ((count = input.read(buffer)) != -1) {
                if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
                output.write(buffer, 0, count);
                copied += count;
                if (progressListener != null) progressListener.onProgress(copied, total);
            }
            output.flush();
        } catch (Throwable failure) {
            context.getContentResolver().delete(uri, null, null);
            clearInflightPublication(context, requestId);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Could not copy the export to Downloads.", failure);
        }
        try {
            long copiedBytes = -1L;
            try (android.os.ParcelFileDescriptor descriptor =
                         context.getContentResolver().openFileDescriptor(uri, "r")) {
                if (descriptor != null) copiedBytes = descriptor.getStatSize();
            }
            if (copiedBytes >= 0L && copiedBytes != expectedBytes) {
                throw new IOException("The Downloads copy is incomplete: expected "
                        + expectedBytes + " bytes but found " + copiedBytes + ".");
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Downloads.IS_PENDING, 0);
            int published = context.getContentResolver().update(uri, ready, null, null);
            if (published <= 0) throw new IOException("Android could not publish the completed M4B in Downloads.");
            return uri;
        } catch (Throwable failure) {
            context.getContentResolver().delete(uri, null, null);
            clearInflightPublication(context, requestId);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Could not verify the M4B copy in Downloads.", failure);
        }
    }

    /** Recover a complete MediaStore write if Android killed the worker mid-publication. */
    private static String requestIdentity(File requestFile) throws IOException {
        return sha256((requestFile.getCanonicalPath() + "|" + sha256(requestFile))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static Uri recoverPublishedOutput(Context context, String requestId) throws IOException {
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String completedId = preferences.getString(PREF_LAST_COMPLETED_REQUEST_ID, null);
        String lastUri = preferences.getString(PREF_LAST_OUTPUT_URI, null);
        long lastBytes = preferences.getLong(PREF_LAST_OUTPUT_BYTES, -1L);
        if (requestId.equals(completedId)) {
            if (lastUri != null && hasExpectedMediaStoreSize(context, Uri.parse(lastUri), lastBytes)) {
                return Uri.parse(lastUri);
            }
            preferences.edit().remove(PREF_LAST_COMPLETED_REQUEST_ID)
                    .remove(PREF_LAST_OUTPUT_URI).remove(PREF_LAST_OUTPUT_BYTES).commit();
        }

        // Reconcile an earlier request before a newly selected book can overwrite
        // its in-flight receipt. A complete row is published; a partial row is deleted.
        String inflightId = preferences.getString(PREF_INFLIGHT_REQUEST_ID, null);
        if (inflightId == null) return null;
        String pendingUri = preferences.getString(PREF_INFLIGHT_OUTPUT_URI, null);
        long expectedBytes = preferences.getLong(PREF_INFLIGHT_EXPECTED_BYTES, -1L);
        if (pendingUri == null || expectedBytes <= 0L) {
            clearInflightPublication(context, inflightId);
            return null;
        }

        Uri uri = Uri.parse(pendingUri);
        if (!hasExpectedMediaStoreSize(context, uri, expectedBytes)) {
            context.getContentResolver().delete(uri, null, null);
            clearInflightPublication(context, inflightId);
            return null;
        }
        ContentValues ready = new ContentValues();
        ready.put(MediaStore.Downloads.IS_PENDING, 0);
        int published = context.getContentResolver().update(uri, ready, null, null);
        if (published <= 0 && !isMediaStorePublished(context, uri)) {
            context.getContentResolver().delete(uri, null, null);
            clearInflightPublication(context, inflightId);
            return null;
        }
        boolean saved = preferences.edit()
                .putString(PREF_LAST_OUTPUT_URI, uri.toString())
                .putLong(PREF_LAST_OUTPUT_BYTES, expectedBytes)
                .putString(PREF_LAST_COMPLETED_REQUEST_ID, inflightId)
                .putLong(PREF_LAST_OUTPUT_TIME, System.currentTimeMillis())
                .remove(PREF_INFLIGHT_REQUEST_ID)
                .remove(PREF_INFLIGHT_OUTPUT_URI)
                .remove(PREF_INFLIGHT_EXPECTED_BYTES)
                .commit();
        if (!saved) throw new IOException("Could not save the recovered M4B publication receipt.");
        return requestId.equals(inflightId) ? uri : null;
    }

    private static boolean isMediaStorePublished(Context context, Uri uri) {
        try (android.database.Cursor cursor = context.getContentResolver().query(
                uri, new String[]{MediaStore.Downloads.IS_PENDING}, null, null, null)) {
            return cursor != null && cursor.moveToFirst() && cursor.getInt(0) == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean hasExpectedMediaStoreSize(Context context, Uri uri, long expectedBytes) {
        if (uri == null || expectedBytes <= 0L) return false;
        try (android.os.ParcelFileDescriptor descriptor =
                     context.getContentResolver().openFileDescriptor(uri, "r")) {
            return descriptor != null && descriptor.getStatSize() == expectedBytes;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void clearInflightPublication(Context context, String requestId) {
        if (context == null || requestId == null) return;
        SharedPreferences preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        if (!requestId.equals(preferences.getString(PREF_INFLIGHT_REQUEST_ID, null))) return;
        preferences.edit().remove(PREF_INFLIGHT_REQUEST_ID)
                .remove(PREF_INFLIGHT_OUTPUT_URI)
                .remove(PREF_INFLIGHT_EXPECTED_BYTES)
                .commit();
    }

    private static List<ChunkFile> listChunks(File cache) throws IOException {
        File[] files = cache.listFiles();
        if (files == null) throw new IOException("Could not list playback audio chunk metadata.");
        List<ChunkFile> chunks = new ArrayList<>();
        for (File file : files) {
            String name = file.getName();
            if (!name.endsWith("_chunk.json") || !file.isFile()) continue;
            String number = name.substring(0, name.length() - "_chunk.json".length());
            try {
                chunks.add(new ChunkFile(Long.parseLong(number), file));
            } catch (NumberFormatException ignored) {
                // Ignore unrelated files in the app-private cache directory.
            }
        }
        Collections.sort(chunks, Comparator.comparingLong(chunk -> chunk.position));
        return chunks;
    }

    private static ChapterResult exportChapter(
            File destination, ChapterRow chapter, List<ChunkFile> allChunks,
            AtomicBoolean cancelSignal
    ) throws IOException {
        String fileName = String.format(Locale.ROOT, "%04d-%s.mp3",
                chapter.index + 1, safeBookName(chapter.title));
        File target = new File(destination, fileName);
        File temp = new File(destination, fileName + ".partial");
        if (temp.exists() && !temp.delete()) throw new IOException("Could not clear partial chapter.");

        int low = 0;
        int high = allChunks.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (allChunks.get(middle).position <= chapter.start) low = middle + 1;
            else high = middle;
        }
        int firstChunk = Math.max(0, low - 1);
        long coveredUntil = chapter.start;
        long chapterDurationMs = 0;
        int written = 0;
        try (BufferedOutputStream output = new BufferedOutputStream(new FileOutputStream(temp), COPY_BUFFER)) {
            for (int chunkIndex = firstChunk; chunkIndex < allChunks.size(); chunkIndex++) {
                if (cancelSignal != null && cancelSignal.get()) throw new IOException("Export cancelled.");
                ChunkFile chunk = allChunks.get(chunkIndex);
                if (chunk.position >= chapter.end) break;
                JSONObject json = new JSONObject(readUtf8(chunk.file));
                JSONObject alignment = json.optJSONObject("alignment");
                if (alignment == null) {
                    if (chunk.position < chapter.start) {
                        throw new IOException("Chapter " + (chapter.index + 1)
                                + " starts inside a chunk without alignment metadata.");
                    }
                    throw new IOException("Chunk alignment metadata is missing for chapter " + (chapter.index + 1) + ".");
                }

                JSONArray chars = findAlignmentArray(alignment, "chars");
                JSONArray durations = findAlignmentArray(alignment, "charDurationsMs");
                if (chars == null || durations == null || chars.length() != durations.length()
                        || chars.length() == 0) {
                    throw new IOException("Invalid character alignment in " + chunk.file.getName());
                }
                long chunkEnd = chunk.position + chars.length();
                if (chunkEnd <= chapter.start || chunk.position >= chapter.end) continue;

                long overlapStart = Math.max(chapter.start, chunk.position);
                long overlapEnd = Math.min(chapter.end, chunkEnd);
                if (overlapStart != coveredUntil) {
                    throw new IOException("Missing or overlapping alignment coverage at character "
                            + coveredUntil + " in chapter " + (chapter.index + 1) + ".");
                }

                int fromChar = (int) (overlapStart - chunk.position);
                int toChar = (int) (overlapEnd - chunk.position);
                // If every character in this stream chunk belongs to this chapter, no
                // character-level timestamps are needed: preserve the complete MP3 payload.
                // This safely handles ElevenReader chunks whose timing arrays are all zero.
                boolean wholeChunk = overlapStart == chunk.position && overlapEnd == chunkEnd;
                long fromTimeMs = 0L;
                long toTimeMs = 0L;
                if (!wholeChunk) {
                    fromTimeMs = alignedBoundaryMs(alignment, durations, fromChar);
                    toTimeMs = alignedBoundaryMs(alignment, durations, toChar);
                    // Optional start timestamps can collapse a real interval in some stream chunks.
                    // Retry using the required per-character durations before failing the chapter.
                    if (toTimeMs <= fromTimeMs) {
                        fromTimeMs = alignedDurationMs(durations, 0, fromChar);
                        toTimeMs = alignedDurationMs(durations, 0, toChar);
                    }
                    if (toTimeMs <= fromTimeMs) {
                        throw new IOException("Cannot split a chapter boundary inside " + chunk.file.getName()
                                + ": character timestamps and durations do not advance "
                                + "(chars " + fromChar + "–" + toChar + ").");
                    }
                }
                String payload = json.optString("audio", "");
                if (payload.trim().isEmpty()) {
                    throw new IOException("Audio payload is missing in " + chunk.file.getName());
                }
                byte[] audio;
                try {
                    audio = Base64.decode(payload, Base64.DEFAULT);
                } catch (IllegalArgumentException ex) {
                    throw new IOException("Invalid audio payload in " + chunk.file.getName(), ex);
                }
                if (!isPlausibleMp3(audio)) {
                    throw new IOException("Unrecognized MP3 payload in " + chunk.file.getName());
                }

                Mp3FrameIndex frameIndex = Mp3FrameIndex.parse(audio);
                int fromByte = frameIndex.byteOffsetAtMillis(fromTimeMs);
                int toByte = wholeChunk || toChar >= chars.length()
                        ? frameIndex.dataEnd()
                        : frameIndex.byteOffsetAtMillis(toTimeMs);
                if (fromByte < 0 || toByte > audio.length || toByte <= fromByte) {
                    throw new IOException("Could not trim MP3 frames at chapter boundary in " + chunk.file.getName());
                }
                output.write(audio, fromByte, toByte - fromByte);
                long segmentDurationMs = wholeChunk
                        ? frameIndex.durationMicros() / 1000L : toTimeMs - fromTimeMs;
                if (segmentDurationMs <= 0L) {
                    throw new IOException("MP3 segment has no measurable duration in " + chunk.file.getName());
                }
                chapterDurationMs = Math.addExact(chapterDurationMs, segmentDurationMs);
                written++;
                coveredUntil = overlapEnd;
                if (coveredUntil >= chapter.end) break;
            }
        } catch (Throwable failure) {
            temp.delete();
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Could not extract chapter " + (chapter.index + 1), failure);
        }

        if (written == 0 || coveredUntil != chapter.end || temp.length() == 0 || chapterDurationMs <= 0) {
            temp.delete();
            throw new IOException("Chapter " + (chapter.index + 1) + " does not have complete aligned audio.");
        }
        if (!isPlausibleMp3(readPrefix(temp, 4))) {
            temp.delete();
            throw new IOException("Extracted chapter " + (chapter.index + 1) + " is not a valid MP3 stream.");
        }
        syncFile(temp);
        moveReplacing(temp, target);
        return new ChapterResult(chapter.index, chapter.title, target, target.length(), written,
                sha256(target), chapterDurationMs);
    }

    private static JSONArray findAlignmentArray(JSONObject alignment, String expected) {
        JSONArray direct = alignment.optJSONArray(expected);
        if (direct != null) return direct;
        String snake = expected.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
        direct = alignment.optJSONArray(snake);
        if (direct != null) return direct;
        Iterator<String> keys = alignment.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String lower = key.toLowerCase(Locale.ROOT);
            if ("chars".equals(expected) && lower.contains("char") && !lower.contains("duration")
                    && !lower.contains("start")) return alignment.optJSONArray(key);
            if ("charDurationsMs".equals(expected) && lower.contains("duration") && lower.contains("char")) {
                return alignment.optJSONArray(key);
            }
        }
        return null;
    }

    /**
     * Prefer the stream's explicit per-character start timestamps when available.
     * Summed durations remain the compatibility fallback for older ElevenReader
     * alignment payloads that do not expose start times.
     */
    private static long alignedBoundaryMs(JSONObject alignment, JSONArray durations, int charIndex)
            throws IOException {
        if (charIndex < 0 || charIndex > durations.length()) {
            throw new IOException("Character boundary index is outside the alignment.");
        }
        JSONArray starts = findAlignmentArray(alignment, "charStartTimesMs");
        if (starts != null && starts.length() == durations.length() && starts.length() > 0) {
            try {
                long previous = -1L;
                long previousDuration = 0L;
                for (int i = 0; i < starts.length(); i++) {
                    long start = starts.getLong(i);
                    long duration = durations.getLong(i);
                    if (start < 0L || duration < 0L
                            || (i > 0 && start < previous)
                            || (i > 0 && previousDuration > 0L && start == previous)) {
                        throw new JSONException("Non-advancing character start times.");
                    }
                    previous = start;
                    previousDuration = duration;
                }
                if (charIndex < starts.length()) return starts.getLong(charIndex);
                return Math.addExact(starts.getLong(starts.length() - 1),
                        durations.getLong(durations.length() - 1));
            } catch (JSONException | ArithmeticException invalidOptionalStarts) {
                // Older or partially populated start-time metadata must not prevent
                // export; use the validated duration sequence instead.
            }
        }
        return alignedDurationMs(durations, 0, charIndex);
    }

    private static long alignedDurationMs(JSONArray durations, int fromChar, int toChar)
            throws IOException {
        if (fromChar < 0 || toChar < fromChar || toChar > durations.length()) {
            throw new IOException("Character duration range is invalid.");
        }
        long total = 0;
        try {
            for (int i = fromChar; i < toChar; i++) {
                long value = durations.getLong(i);
                if (value < 0) throw new IOException("Character duration cannot be negative.");
                total = Math.addExact(total, value);
            }
        } catch (JSONException failure) {
            throw new IOException("Invalid character duration in audio alignment.", failure);
        } catch (ArithmeticException failure) {
            throw new IOException("Chapter duration exceeds the supported range.", failure);
        }
        return total;
    }

    private static byte[] readPrefix(File file, int count) throws IOException {
        byte[] bytes = new byte[count];
        try (FileInputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < count) {
                int read = input.read(bytes, offset, count - offset);
                if (read < 0) break;
                offset += read;
            }
            return offset == count ? bytes : Arrays.copyOf(bytes, offset);
        }
    }

    private static String readUtf8(File file) throws IOException {
        long length = file.length();
        if (length <= 0 || length > 32L * 1024L * 1024L) {
            throw new IOException("Invalid chunk JSON size: " + file.getName());
        }
        byte[] bytes = new byte[(int) length];
        try (FileInputStream input = new FileInputStream(file)) {
            int offset = 0;
            while (offset < bytes.length) {
                int count = input.read(bytes, offset, bytes.length - offset);
                if (count < 0) throw new IOException("Truncated chunk JSON: " + file.getName());
                offset += count;
            }
        }
        return new String(bytes, "UTF-8");
    }

    private static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder result = new StringBuilder(64);
            for (byte value : hash) result.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return result.toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable.", ex);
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
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("SHA-256 is unavailable.", ex);
        }
    }

    private static boolean isPlausibleMp3(byte[] bytes) {
        if (bytes.length < 4) return false;
        if (bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') return true;
        int first = bytes[0] & 0xff;
        int second = bytes[1] & 0xff;
        return first == 0xff && (second & 0xe0) == 0xe0;
    }

    private static void syncFile(File file) throws IOException {
        try (FileOutputStream stream = new FileOutputStream(file, true)) {
            stream.getFD().sync();
        }
    }

    private static void moveReplacing(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void cleanupPrivateWorkspace(File chapterDirectory, File m4b) {
        try {
            deleteRecursively(chapterDirectory);
            if (m4b != null) m4b.delete();
        } catch (Throwable ignored) {
            // Cleanup is best-effort; the verified Downloads copy is already safe.
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static boolean isSafePathSegment(String value) {
        return value != null && !value.isEmpty() && !".".equals(value) && !"..".equals(value)
                && value.indexOf('/') < 0 && value.indexOf('\\') < 0;
    }

    private static String safeBookName(String value) {
        String safe = value == null ? "" : value.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (safe.length() > 64) safe = safe.substring(0, 64);
        return safe.isEmpty() ? "chapter" : safe;
    }

    private static void requireSafeSegment(String value, String label) {
        if (value == null || value.trim().isEmpty() || value.equals(".") || value.equals("..")
                || value.contains("/") || value.contains("\\") || value.matches(".*[\\x00-\\x1f].*")) {
            throw new IllegalArgumentException("Invalid " + label + ".");
        }
    }

    private static final class CaptureState {
        final File directory;
        final File pendingDirectory;
        final long endPosition;
        long nextPosition;
        int chunkCount;
        long totalPersistMs;
        long totalPersistBytes;
        long totalAudioPayloadChars;
        boolean finalSeen;
        Throwable failure;

        CaptureState(File directory, File pendingDirectory, long startPosition, long endPosition) {
            this.directory = directory;
            this.pendingDirectory = pendingDirectory;
            this.nextPosition = startPosition;
            this.endPosition = endPosition;
        }
    }

    private static final class UnalignedAudioChunkException extends IOException {
        final long offset;
        final String audioHash;
        final int audioLength;

        UnalignedAudioChunkException(long offset, String audioHash, int audioLength) {
            super("Playback audio chunk at character offset " + offset
                    + " has no alignment; its audio was preserved for a bounded retry.");
            this.offset = offset;
            this.audioHash = audioHash;
            this.audioLength = audioLength;
        }
    }

    private static final class ChapterRow {
        final int index;
        final int sourceIndex;
        final String title;
        final long start;
        final long end;

        ChapterRow(int index, String title, long start, long end) {
            this(index, title, start, end, index);
        }

        ChapterRow(int index, String title, long start, long end, int sourceIndex) {
            this.index = index;
            this.sourceIndex = sourceIndex;
            this.title = title;
            this.start = start;
            this.end = end;
        }
    }

    private static final class ChunkFile {
        final long position;
        final File file;

        ChunkFile(long position, File file) {
            this.position = position;
            this.file = file;
        }
    }

    private static final class ChapterResult {
        final int index;
        final String title;
        final File file;
        final long bytes;
        final int chunkCount;
        final String sha256;
        final long durationMs;

        ChapterResult(int index, String title, File file, long bytes, int chunkCount,
                      String sha256, long durationMs) {
            this.index = index;
            this.title = title;
            this.file = file;
            this.bytes = bytes;
            this.chunkCount = chunkCount;
            this.sha256 = sha256;
            this.durationMs = durationMs;
        }
    }
}
