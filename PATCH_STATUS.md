# Patch implementation status

Target: ElevenReader 1.7.42 (version code 1796682227), package
`io.elevenlabs.readerapp`.

## Settings diagnostics entry

The patch hooks the verified
`AccountScreenUI(AccountState, kv3, AccountNavigator, Composer, int)`
composable and adds a visible **Patch diagnostics · Logs & crash report**
entry to the account/settings content. Tapping it opens the existing
diagnostics dialog and share flow. The logger records startup checkpoints,
patch events, uncaught exception stack traces, and a logcat dump on crash.
The entry is currently implemented as a native Android overlay attached to
the account screen's content root, not as a native Compose list row. It
requires visual and navigation validation on the target device.

## Normal-playback audio capture foundation

Added `PlaybackAudioChunkCache`, a patch-owned durable chunk store, and
`PlaybackStreamCaptureBridge`, a bounded background writer. The bridge now
accepts the decoded `byte[]` audio payload used by ElevenReader's ordinary
stream event, as well as serialized Base64 payloads. Decoding and disk writes
are moved off the callback thread. Cache writes are atomic and synced; each
chunk carries a SHA-256 digest, character range, and final marker. Duplicate
retries are idempotent only when both audio and metadata match; conflicting
payloads or alignment metadata are rejected. Chapter completion requires
contiguous indices starting at zero and a final marker on the last chunk only.

DEX inspection established a more precise normal-generation path:
- `TextStreamServiceImpl.streamText(...): Flow` is the ordinary stream entry;
- `TextStreamServiceImpl.streamAttempt(...)` owns each coroutine attempt;
- `TextStreamServiceImpl$streamAttempt$webSocket$1.onMessage(WebSocket, String)`
  decodes each server response;
- the decoder constructs `TextStreamEvent.Audio(byte[], String, boolean)`
  and separate `TextStreamEvent.Alignment` events. Audio events carry MP3\n  bytes, stream ID, and an `isModerated` flag (not a final-chunk flag); a\n  separate `TextStreamEvent.Completed` event marks completion of a page stream;
- response objects expose `readId` and `streamId`, and alignment DTOs expose
  character strings, character start times, and character durations.

Exact fingerprints for these methods and data accessors are recorded in the
patch source. The earlier `EnrichedAudioChunk` fingerprints describe a related
model but are not the actual WebSocket callback's emitted event shape.

Added `PlaybackCacheArchiveExporter`. It validates complete per-chapter chunk sequences, concatenates audio chunks in order, computes chapter SHA-256 hashes, writes the schema-2 manifest, and produces the ZIP archive format accepted by `worker/assemble_offline_export.py`. This connects the patch-owned cache to the existing M4B assembly pipeline, but does not yet invoke FFmpeg or create the final M4B itself.\n\nFurther DEX tracing identified the next higher-level collection boundary:
`ReadAloudSession$streamPage$2.emit(TextStreamEvent, Continuation)`.
Its collector instance carries a `pageIndex` and a reference to the owning
`ReadAloudSession`; that session has `documentId` and `voiceId` fields.
The document reader's `DocumentReadAloudViewModel.adoptRead(ChapterContent,
List, ...)` receives a `ChapterContent` with title, canonical URL, and
`PartOfDocument(part, parts, words)`. Exact fingerprints for these points
are now in `ReadAloudCaptureFingerprints.kt`. This narrows the remaining
mapping problem to proving how document parts, session identity, and emitted
audio/alignment events correspond across chapter transitions; no assumption
that a page index equals a chapter index is being made.

The capture bridge is still not called by ElevenReader. The remaining blocker
is mapping the stream's read/voice/session/chapter identity and the relationship
between audio and alignment events across retries. The callback's captured
fields include a session UUID and page-progress state, but those alone do not
prove chapter index or voice identity. No speculative hook has been installed.
No normal-playback capture or end-to-end M4B generation from this cache is
claimed yet.

## Existing export pipeline

The project retains its checkpointed chapter archive exporter, alignment-aware
chapter extraction, Python/FFmpeg M4B assembler, and Termux assembly helper.
The worker and large-book regression tests have passed in recent CI runs;
bundle validation for the latest source changes is still running. Target-device
validation is not claimed.
