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
`PlaybackStreamCaptureBridge`, a bounded background writer. Added
`PlaybackCacheArchiveExporter`, which concatenates verified chunks into
chapter MP3 entries and writes the schema-2 archive consumed by the existing
Python M4B worker.

These are foundations only. The bridge is not called by ElevenReader, and
the exporter does not invoke FFmpeg or create the final M4B.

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

## Offline pipeline replacement investigation

A structural DEX map of the ElevenReader 1.7.42 offline flow is now documented in `OFFLINE_PIPELINE_MAP.md`. It maps the player action, `DownloadReadUseCaseImpl`, `OfflineReadsServiceImpl`, WorkManager worker, `OfflineReadsDownloader`, DAO state, streamed chapter response processing, and the client quota/paywall presentation layer. The map distinguishes removable client UI/policy from server-returned entitlement/quota errors. The client replacement and mode selector are not implemented yet; the endpoint schemas and critical worker bytecode branches still require instruction-level validation before replacing the native worker.
