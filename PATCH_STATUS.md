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

The repository now includes a first offline MP3 chapter collector and a serial whole-book resume coordinator. They are buildable project components only; there is still no player UI hook, verified M4B muxer, or installable patched APK. The supplied targeted
extraction is JADX Java only. The earlier anonymized Smali subset covers
download/storage internals, but does not provide the player Compose action
handler bytecode or the exact UI injection point. Several coroutine methods
also failed JADX decompilation.

A patch fingerprint must be based on the actual 1.7.42 Smali instruction
sequence. Do not invent a fingerprint from JADX Java or hook guessed method
descriptors.

## Implemented in this repository

- `OfflineChapterAudioCollector`: reads the existing per-read/per-voice offline cache, selects chunks using the chapter's absolute character range, decodes the stored MP3 payload, checks for the final chunk, writes a chapter MP3, and computes SHA-256.
- Atomic `export-manifest.properties` checkpoint with read/voice identity and file-hash verification.
- `BookExportCoordinator`: serial whole-book orchestration, one voice ID for the entire job, per-chapter checkpointing, resume, and failure isolation. The caller must supply an adapter to ElevenReader's existing offline-download flow; no private API or credential logic is included.

## Remaining implementation sequence


1. Pin and fingerprint the 1.7.42 player action dispatch and download entry
   points using matching Smali.
2. Add an export action to the player action sheet without replacing or
   bypassing ElevenReader's own download eligibility, credit, or plan checks.
3. Observe offline chapter completion and resume from persisted chapter state.
4. Validate chunk ordering, base64 decoding, MP3 frame boundaries, preroll
   handling, and alignment metadata against real downloaded sample files.
5. Implement and test MP4/M4B muxing with chapter metadata, cover art, and
   resumable temporary output.
6. Build the Morphe bundle and test it against the exact APK version.

## Safety and account behavior

The patch must only export audio the signed-in account can legitimately
download through ElevenReader's existing functionality. It must not bypass
paywalls, credits, quotas, server restrictions, or DRM.
