# ElevenReader Audiobook

Morphe patch project targeting ElevenReader **1.7.42**.

The intended feature is a player-integrated, resumable export of audio that the
signed-in account has legitimately downloaded using ElevenReader's existing
offline-download functionality. The final output target is a chaptered M4B
with book metadata and cover art.

## Current status

This repository now contains the Morphe patch project, runtime extension, a first player-action hook, and a cache-to-chapter-archive exporter. The patch and runtime callback still require validation against the exact target APK. The app currently exports a chapter archive, not a finished M4B. The chaptered M4B assembler is available as a Python worker and has a Termux helper for local Android conversion; direct in-app M4B assembly is still unfinished.

See [PATCH_STATUS.md](PATCH_STATUS.md) for verified decompilation findings,
current integration details, and remaining validation.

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

## Android M4B conversion

The current player patch exports a `.elevenexport.zip` archive. For on-device
conversion, install Termux from F-Droid, clone this repository in Termux, grant
shared-storage access with `termux-setup-storage`, then run:

```sh
termux-setup-storage
curl -fsSL https://raw.githubusercontent.com/Abyssal-T/ElevenReader-Audiobook/main/worker/termux-assemble.sh | bash -s -- ~/storage/downloads/BOOK.elevenexport.zip
```

The helper installs Termux's local Python and FFmpeg packages if needed and
writes the M4B into Downloads. Set `BITRATE=64k` before running for smaller
files, or use the default `96k` for a higher-bitrate audiobook. No cloud TTS
or paid service is involved.
