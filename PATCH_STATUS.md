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

## Normal-playback audio capture

Added `PlaybackAudioChunkCache`, a patch-owned durable chunk store for
audio bytes already emitted by ElevenReader's normal generation path. It
does not request generation, read or alter player buffers, or invoke the
offline downloader. Its API provides:

- per-book, per-voice, per-chapter, per-chunk isolation;
- atomic audio and metadata writes with fsync;
- SHA-256 integrity verification when listing cached chunks;
- idempotent duplicate delivery and rejection of conflicting chunk data;
- character alignment offsets and an explicit final-chunk marker;
- recovery by enumerating only complete, verified audio/metadata pairs.

This is the storage foundation only. It is not yet wired to
`TextStreamServiceImpl`; no normal-playback capture hook or end-to-end M4B
generation from this cache is claimed as implemented. The exact production
stream callback and its retry/chunk identity semantics must be verified
before installing a hook, to avoid disrupting ordinary reading/playback.

## Existing export pipeline

The project retains its checkpointed chapter archive exporter, alignment-aware
chapter extraction, Python/FFmpeg M4B assembler, and Termux assembly helper.
Previous CI evidence remains in git history; target-device validation is not
claimed.
