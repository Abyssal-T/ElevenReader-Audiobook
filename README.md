# ElevenReader Audiobook

Morphe patch project targeting ElevenReader **1.7.42**.

The intended feature is a player-integrated, resumable export of audio that the
signed-in account has legitimately downloaded using ElevenReader's existing
offline-download functionality. The output target is a chaptered M4B with
book metadata and cover art.

## Current status

This repository now contains the initial Morphe/Gradle project scaffold and
GitHub Actions build workflow. It now contains a first resumable offline-chapter extraction core and a whole-book coordinator. It does **not** yet contain the player-integrated patch, a verified M4B muxer, or an installable patched APK.

See [PATCH_STATUS.md](PATCH_STATUS.md) for confirmed decompilation findings,
remaining bytecode requirements, and implementation sequence.

## Current implementation

- Reads the app's existing `files/audiodata-v1/{readId}/{voiceId}` cache only.
- Selects chunk JSON files by numeric alignment position within a chapter's character range.
- Decodes the stored MP3 payloads and writes chapter MP3s without changing playback speed or pitch.
- Requires the chapter to be marked ready by ElevenReader and rejects DRM-protected chapters.
- Verifies chapter output with SHA-256 and checkpoints completed chapters in an atomic manifest.
- Processes a whole book serially with one selected voice and resumes verified chapters after interruption.

The current collector is an implementation component, not a claim that the UI hook or M4B packaging is finished. The exact Smali fingerprint and runtime chapter-to-download adapter still need to be integrated and tested against the target APK.

## Build

The workflow uses Java 21 and Gradle 9.9.4. It is configured to build the
Morphe bundle on pushes to `main`.

## Scope

- Reuse ElevenReader's existing download eligibility, account, quota, and
  offline-download flow.
- Preserve chapter order and alignment data.
- Resume export from already completed local chapter downloads.
- Do not bypass DRM, paywalls, credits, quotas, or server-side restrictions.
