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

## Patch-owned audio cache and export foundation

Added `PlaybackAudioChunkCache`, a durable, hash-verified chunk store, and
`PlaybackStreamCaptureBridge`, a bounded background writer. The cache now
records detected source format (MP3, ADTS AAC, M4A, Ogg, FLAC, WAV, WebM, or
unknown) instead of assuming every captured payload is MP3. Added
`PlaybackCacheArchiveExporter`, which preserves the detected chapter-file
extension in the schema-2 archive consumed by the Python M4B worker.

The Python M4B worker probes incoming audio and normalizes non-AAC sources to
AAC for compatibility. Compatible AAC input is now stream-copied into M4B
instead of being lossily re-encoded. A packet-hash regression test verifies
the AAC bitstream survives muxing unchanged.

These remain foundations only. The bridge is not yet called by a verified
ElevenReader generation hook, and the exporter does not run FFmpeg on-device
or create a final M4B inside the Android app.

## APK investigation — corrected findings

The earlier assumption that `TextStreamServiceImpl.streamText()` was the
verified ordinary chapter-playback generator was incorrect.

DEX call-site inspection shows:
- `TextStreamService.streamText()` is called from
  `ReadAloudSession.streamPage()`;
- the same stream API is also used by
  `SystemTtsSynthesizer.collectStream()`, which feeds the Android system-TTS
  synthesis pipeline;
- neither call site, as currently mapped, provides a verified book ID plus
  chapter index to the capture bridge;
- `TextStreamEvent.Audio` contains MP3 bytes and a stream ID, but its
  `isModerated` field is not a final-chunk marker. A separate
  `TextStreamEvent.Completed` marks completion of a stream/page, not proven
  completion of a book chapter.

The APK does contain an explicit per-chapter audio-conversion path in
`OfflineReadsDownloader`. Its stream collector receives read ID, voice ID,
chapter index, chapter character range, and the generated audio chunks, and
recognizes the final audio chunk. However, this is the app's offline-download
worker and is tied to offline-download state/quota. It is documented as a
reference only and is not an acceptable integration point for the requested
feature.

No hook has been installed into either Read Aloud or the offline-download
worker. No normal-player chapter-generation hook has yet been verified.
The exact ordinary playback source and its chapter identity must be mapped
before connecting it to the cache; otherwise the patch could capture the
wrong subsystem or create incorrectly segmented chapters.

## Existing M4B assembly pipeline

The repository retains the Python/FFmpeg M4B assembler, metadata and cover
support, chapter navigation, validation, and large-book regression tests.
The Android patch-owned cache currently stops at archive creation. There is
not yet an integrated on-device/background job that takes the patch-owned
archive and produces a final M4B.

## Completion status

Not complete. There is currently no verified ordinary-player capture,
no automatic chapter completion/identity mapping, no integrated M4B job
from the patch-owned cache, and no end-to-end playable M4B test. The latest
worker regression job passed; the Morphe bundle build is still running.
Target-device validation is not claimed.

## Offline pipeline investigation

The structural DEX map of ElevenReader 1.7.42 is documented in
`OFFLINE_PIPELINE_MAP.md`. Additional APK inspection identified separate
TTS-generated chapter downloads (`OfflineReadsDownloader`) and
media-audiobook DRM/HLS downloads (`OfflineMediaDownloader` plus Axinom DRM).
The preferred design is now to preserve ElevenReader's native WorkManager,
private chapter database/status, progress UI, cancellation, and retry behavior,
adding patch-owned audio capture/cache/M4B export alongside it.

The exact generated-audio hook, endpoint response format, Android-side FFmpeg
runtime, and end-to-end M4B job remain unimplemented and require further
validation.
