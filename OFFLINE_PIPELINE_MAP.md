# Playback audiobook export architecture

This repository implements a patch-owned audiobook exporter for ElevenReader 1.7.42. Its audio source is the app's ordinary playback TTS streaming service, not the native offline-download feature.

## Active flow

1. Capture book metadata, selected playback voice, chapter character offsets, and chapter selection.
2. Persist a request file in app-private storage and enqueue one unique WorkManager job.
3. Resolve ElevenReader's app-owned `ReadsStreamingService` through Hilt and clone it for an isolated export session.
4. Open a normal playback stream at the requested character offset in bounded 40,000-character windows. Each window is a separate silent session; the next begins at the actual aligned end of the previous window. The session has no Media3 player; soundscape output is disabled.
5. Capture each emitted `EnrichedAudioChunk` audio payload and character alignment under a private session tag. Empty alignment-less control events are ignored; non-empty alignment-less audio is atomically preserved in a bounded app-private pending area and retried from the exact last aligned character offset (two retries per offset). A matching aligned retry resolves the pending payload; a chapter checkpoint supersedes any unmatched pending payload only after that chapter is verified.
6. Reconstruct chapter audio at MP3 frame boundaries, validate it, and checkpoint each completed chapter with size, duration, and SHA-256.
7. Reuse verified chapter checkpoints after retry or process recreation; regenerate only the interrupted chapter.
8. Assemble the selected chapters into M4B with chapter navigation, metadata, and cover art; publish to Android Downloads only after verifying the copied file. Persist an in-flight MediaStore receipt so a process restart can recover a completed copy without generating it again.
9. Report progress and ETA, support cancellation and resume, and notify when the M4B is ready.

## Deliberately excluded

- Native offline download workers and their WorkManager jobs.
- Offline conversion, conversion polling, offline download APIs, and offline quota state.
- Reads from `audiodata-v1` or any other native offline audio cache.
- Offline-download READY state as an export precondition.
- DRM/HLS extraction or attempts to bypass account/service access controls.

## Reusable engineering properties

- Sequential range streaming with bounded chunk retention.
- MP3 frame-aware chapter slicing.
- Atomic writes, per-chapter integrity checks, and durable checkpoints.
- Retry classification and idempotent background work.
- Large chapter-list handling without placing the full request in WorkManager Data.
- Stream-copy compatible audio where possible; transcode only when required by M4B assembly.
