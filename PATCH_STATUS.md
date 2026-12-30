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

There is not yet an installable patch or M4B exporter. The supplied targeted
extraction is JADX Java only. The earlier anonymized Smali subset covers
download/storage internals, but does not provide the player Compose action
handler bytecode or the exact UI injection point. Several coroutine methods
also failed JADX decompilation.

A patch fingerprint must be based on the actual 1.7.42 Smali instruction
sequence. Do not invent a fingerprint from JADX Java or hook guessed method
descriptors.

## Implementation sequence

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
