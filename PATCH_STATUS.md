# Patch implementation status

Target: ElevenReader 1.7.42 (version code 1796682227), package
`io.elevenlabs.readerapp`.

## Latest CI verification

[Run 52853393602](https://github.com/Abyssal-T/ElevenReader-Audiobook/actions/runs/52853393602) passed the Termux helper syntax check, Python M4B regression tests (3,000 chapters, metadata, attached cover art, and large-file faststart handling), Morphe bundle build, and artifact upload. Artifact ID `18284040371` contains `patches-0.1.0.mpp` and the generated `patches-list.json`. This verifies compilation and exporter tests only; it does not replace applying the patch to the exact 1.7.42 APK and testing it on-device.


The startup diagnostic logger was also corrected after the supplied device log showed a `NoSuchMethodError` while resolving the Downloads collection URI and a second failure in the startup logcat worker. It now uses the stable Downloads content URI directly, defers logcat collection until an uncaught exception, and uses `Runtime.exec` for that crash-path capture. This avoids the failing startup code path; it still needs device confirmation.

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

## Verified against the supplied ElevenReader 1.7.42 APKM

The uploaded APKM identifies package `io.elevenlabs.readerapp`, version
`1.7.42`, version code `1796682227`, and includes `base.apk` plus the
`arm64-v8a` configuration split. Direct DEX table/code-item inspection of
`base.apk/classes6.dex` confirms:

- `PlayerActionsSheetKt.DownloadTile(Lxo8; ReadMeta; BottomSheetControl; Lyv3; Composer; int): void`
- `PlayerActionsSheetKt.DownloadTile$lambda$0$0(Lyv3; DownloadAction): Lvta;`
- `DownloadActionHelper.addHandlers(ActionSpecBuilder.HandlerScope; Lkv3;): void`
- `MainActivity.onCreate(Bundle): void` exists in `classes4.dex`.
- The callback's return class is the app's `Lvta;` type, whose DEX class has
  a static singleton field `a`; it is the Kotlin Unit value used by this
  callback path.

The patch fingerprints now use the exact player method descriptors, and the
injection validates the actual ReadMeta parameter and callback/action pair
before modifying either method. The bridge's Unit lookup now targets the
actual default-package class `vta`, rather than the incorrect
`defpackage.vta` name. This is static DEX verification; it does not yet prove
the rebuilt Morphe patch installs or behaves correctly on the phone.

## What this repository scaffold does not claim

The repository includes a Morphe runtime extension and a player-action patch. The existing Download action now offers Download & export / Download only / Cancel. Download & export invokes ElevenReader's original offline downloader and waits for its READY state before automatically exporting. The pending request is persisted in app preferences and rechecked on player recomposition and activity resume, so it survives process restarts. Failed jobs now retain their chapter checkpoints and persist a paused state, preventing silent retry loops after a foreground resume; a user-initiated retry clears the pause and resumes verified chapters. The existing Downloaded action offers Export / Remove / Cancel. The extension reads the current `ReadMeta`, uses the selected offline voice ID, and collects the app-private cache into a checkpointed chapter archive. Each chapter checkpoint is SHA-256 verified and committed immediately; verified chapters are skipped on resume. The runtime collector uses the app's `chars` and `charDurationsMs` alignment arrays to trim chunks at chapter boundaries using the same 26.122 ms / 417-byte calculation found in ElevenReader's `sliceChunk` method. It refuses incomplete or non-contiguous character coverage. The Morphe bundle and extension DEX compile successfully. This patch has not yet been applied to the exact target APK or tested on-device. The targeted JADX extraction confirms the method signatures and UI action flow, but it does not include Smali. Coroutine bodies such as `startAllChapters` still failed JADX decompilation; DEX register layouts and runtime behavior remain unverified.

The current fingerprints use exact class and method descriptors observed in
JADX. They are signature-anchored candidates, not yet DEX-verified. A successful
CI bundle build does not establish that the callback register layout is safe at runtime. Before
shipping, apply the patch to the exact 1.7.42 APK and confirm that both methods
match and that the injected instructions preserve the callback behavior.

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
   alignment metadata against real offline cache samples. The runtime collector
   now uses alignment character counts and durations to trim first/last chunks;
   it still needs validation with real saved chapter files. Cover retrieval is
   best-effort and intentionally restricted to trusted HTTPS hosts.
4. Direct M4B assembly is not yet in the extension. The current extension writes
   a chapter archive; the Python/FFmpeg worker builds the chaptered AAC M4B, and
   `worker/termux-assemble.sh` provides a local Android/Termux conversion path.
   Archive names include the voice ID to prevent exports for different voices
   from overwriting one another. The assembler rejects duplicate archive paths,
   backslash-based traversal, symlinks, and entry-size mismatches.
5. Verify cover art, chapter metadata, and resumable temporary output on real
   ElevenReader audio.
6. Build and apply the Morphe bundle to the exact 1.7.42 APK, then validate on device.

## Safety and account behavior

The patch must only export audio the signed-in account can legitimately
download through ElevenReader's existing functionality. It must not bypass
paywalls, credits, quotas, server restrictions, or DRM.
