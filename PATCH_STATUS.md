# Patch implementation status

Target: ElevenReader 1.7.42 (version code 1796682227), package
`io.elevenlabs.readerapp`.

## Confirmed from the supplied decompilation

- The existing offline download path is the correct supported path to reuse.
- `OfflineReadsDownloaderKt` resolves storage under
  `files/audiodata-v1/{readId}/{voiceId}`.
- Chunk JSON records contain `EnrichedAudioChunk` values; preroll audio is
  stored separately as MP3.
- The offline download worker already tracks chapter status, progress, and
  WorkManager cancellation.
- The app has no existing M4B, FFmpeg, or MediaMuxer export implementation.
- The player is Jetpack Compose. The download action is dispatched through
  `DownloadActionHelper`; `startAllChapters()` is not called directly by
  the UI.

## What this repository scaffold does not claim

The repository now includes a Morphe runtime extension module and a first player-action patch. The existing Downloaded action is routed to an Export / Remove / Cancel dialog; the export bridge reads the current ReadMeta, verifies that ElevenReader reports the offline book READY, and collects the app-private chapter cache into a checkpointed archive. This patch has not yet been validated against the target APK or on-device. The targeted JADX extraction is available and confirms exact Java signatures and the UI action flow, but it does not include Smali. Several coroutine bodies, including `startAllChapters`, `invoke`, and `invokeWithVoice`, failed JADX decompilation. The exact DEX method bodies and register layouts are therefore still unverified. Exact player/download fingerprints must be derived from matching 1.7.42 Smali, not guessed.

A patch fingerprint must be based on the actual 1.7.42 Smali instruction
sequence. Do not invent a fingerprint from JADX Java or hook guessed method
descriptors.

## Verified 1.7.42 method anchors

`OfflineDownloadFingerprints.kt` records exact class/method descriptors from the targeted JADX extraction for:
- `DownloadActionHelper.addHandlers(HandlerScope, kv3)`
- `DownloadReadUseCaseImpl.startAllChapters(String, String, long, boolean, Continuation)`
- `OfflineReadsServiceImpl.downloadAllChapters(String, String, long, boolean, Continuation)`
- `OfflineReadsDownloadWorker.doWork(Continuation)`
- `OfflineReadsDownloader.doWork(long, VoiceExpressiveness, Continuation)`

These are signature-anchored candidate matches. They do not authorize injecting into a method until the target APK confirms the method body and safe insertion point.

## Implemented in this repository

- `OfflineChapterAudioCollector`: reads the existing per-read/per-voice offline cache, selects chunks using the chapter's absolute character range, decodes the stored MP3 payload, checks for the final chunk, writes a chapter MP3, and computes SHA-256.
- Atomic `export-manifest.properties` checkpoint bound to book ID, voice ID, and chapter count, with safe filenames, duplicate-index rejection, and file-hash verification.
- Streaming Zip64 archive writer for complete books; chapter audio is copied in bounded 1 MiB blocks without loading the book into RAM.
- Offline archive assembler accepts large archives up to a 64 GiB safety ceiling, streams SHA-256 verification, rejects missing chapter indices, and writes AAC M4B chapter navigation.
- CI regression tests cover incomplete chapter manifests, unsafe archive paths, missing book/voice identity, duplicate chapter filenames, streaming hashes, a complete two-chapter M4B build, and 3,000 chapter-navigation entries in one M4B.
- `BookExportCoordinator`: serial whole-book orchestration, one voice ID for the entire job, per-chapter checkpointing, resume, and failure isolation. Checkpoints are bound to book ID, voice ID, and chapter count. The caller must supply an adapter to ElevenReader's existing offline-download flow; no private API or credential logic is included.

## Remaining implementation sequence


1. Validate the signature-anchored player-action fingerprints against the exact
   1.7.42 APK and confirm the injected callback register/return behavior.
2. Test the Export / Remove / Cancel dialog and its fallback behavior on device.
3. Validate chapter boundaries, MP3 frame continuity, preroll handling, and
   alignment metadata against real offline cache samples; the current collector
   uses the app's absolute chunk-position filenames and final-chunk markers.
4. Direct M4B assembly is not yet in the extension. The current extension writes
   a chapter archive; the Python/FFmpeg worker builds the chaptered AAC M4B, and
   `worker/termux-assemble.sh` provides a local Android/Termux conversion path.
5. Verify cover art, chapter metadata, and resumable temporary output on real
   ElevenReader audio.
6. Build and apply the Morphe bundle to the exact 1.7.42 APK, then validate on device.

## Safety and account behavior

The patch must only export audio the signed-in account can legitimately
download through ElevenReader's existing functionality. It must not bypass
paywalls, credits, quotas, server restrictions, or DRM.
