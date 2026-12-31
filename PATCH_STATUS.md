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

Added `PlaybackAudioChunkCache`, a patch-owned durable chunk store for
audio bytes already emitted by ElevenReader's normal generation path.
Added `PlaybackStreamCaptureBridge`, a bounded single-writer background
handoff so a future stream adapter can enqueue a complete chunk without
performing Base64 decoding or disk I/O on the app's callback thread.

The cache provides per-book/voice/chapter/chunk isolation, atomic audio and
metadata writes with fsync, SHA-256 verification, duplicate idempotency,
conflicting-payload rejection, character range metadata, final-chunk state,
and recovery by enumerating verified chunk pairs. Chapter completeness is
checked separately: indices must be contiguous from zero and only the final
verified chunk may carry the final marker. The handoff records
success, failure, and queue-saturation events in diagnostics. Its bounded queue
keeps decoding and file writes off the app's callback thread; if saturated, it
rejects capture rather than blocking normal playback.

The supplied ElevenReader 1.7.42 APKM was inspected and yielded exact
candidate fingerprints for:
- `TextStreamServiceImpl$streamAttempt$webSocket$1.onMessage(WebSocket, String)`;
- `EnrichedAudioChunk.getAudio()` and `isFinal()`;
- `EnrichedAudioChunk.getAlignment()`;
- alignment character, start-time, and duration getters.

These are verified DEX descriptors, not yet a validated injection point.
The capture bridge is not yet called by ElevenReader. Stable book/voice/
chapter identity, chunk ordering across retries, and character offsets must
be mapped from the actual stream state before adding the hook. No normal
playback capture or end-to-end M4B generation from this cache is claimed.

## Existing export pipeline

The project retains its checkpointed chapter archive exporter, alignment-aware
chapter extraction, Python/FFmpeg M4B assembler, and Termux assembly helper.
CI validates the bundle and existing large-book worker tests; target-device
validation is not claimed.
