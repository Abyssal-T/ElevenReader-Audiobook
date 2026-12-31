# ElevenReader Audiobook

Morphe patch project targeting ElevenReader **1.7.42**.

The intended feature is a player-integrated, resumable export of audio that the
signed-in account has legitimately downloaded using ElevenReader's existing
offline-download functionality. The final output target is a chaptered M4B
with book metadata and cover art.

## Current status

This repository contains the Morphe patch, runtime extension, player-action integration, alignment-aware chapter exporter, and local M4B assembly worker. The latest CI run passes the exporter regression suite and builds the Morphe bundle. The patch still needs to be applied to the exact target APK and tested on-device. The app exports a chapter archive; Termux performs the final local M4B conversion. Direct in-app M4B assembly is not included.

See [PATCH_STATUS.md](PATCH_STATUS.md) for verified decompilation findings,
current integration details, and remaining validation.

## Current implementation

- Reads the app's existing `files/audiodata-v1/{readId}/{voiceId}` cache only.
- Selects overlapping chunk JSON files by absolute character position and trims each MP3 chunk using ElevenReader's own 26.122 ms / 417-byte alignment rule.
- Decodes the stored MP3 payloads and writes chapter MP3s without changing playback speed or pitch.
- Requires the chapter to be marked ready by ElevenReader and rejects DRM-protected chapters.
- Verifies chapter output with SHA-256 and checkpoints completed chapters in an atomic manifest.
- Processes a whole book serially with one selected voice and resumes verified chapters after interruption.
- Preserves book title, author, narrator, genre, publication date, description, language, and available cover art in the final M4B.
- Uses a streaming ZIP64-compatible archive path and cleans private staging files after a verified Downloads copy.

The player patch adds a **Download & export** choice to the existing download action. It still calls ElevenReader's original offline downloader, persists the selected read and voice, and automatically exports when the book reaches READY. Pending requests survive process restarts and are rechecked when the app returns to the foreground. Tapping an already-downloaded book offers Export / Remove / Cancel. The runtime collector uses ElevenReader's character-alignment arrays to trim MP3 chunks at chapter boundaries and refuses incomplete alignment coverage.

## Latest Morphe candidate

The latest published bundle is available at [release v0.1.13](https://github.com/Abyssal-T/ElevenReader-Audiobook/releases/tag/v0.1.13). Download `patches-0.1.13.mpp` and import it with Morphe Manager. The CI build validates the patch bundle and local M4B worker; it does not replace testing against the exact ElevenReader APK on-device.

## Installation note

Morphe modifies the APK and signs the patched build. Android normally will not
install that build as an update over the Play Store-signed ElevenReader app.
If Morphe Manager requires uninstalling the original first, app-private offline
downloads may be erased. Keep the original EPUBs and be prepared to download
them again after installing the patched build.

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
conversion, install Termux from F-Droid, grant shared-storage access with
`termux-setup-storage`, then run the helper. It clones the worker repository
automatically if needed:

```sh
termux-setup-storage
curl -fsSL https://raw.githubusercontent.com/Abyssal-T/ElevenReader-Audiobook/main/worker/termux-assemble.sh | bash -s -- ~/storage/downloads/BOOK.elevenexport.zip
```

The helper installs Termux's local Python and FFmpeg packages if needed and
writes the M4B beside the source archive. The assembler has been tested with
3,000 chapter entries, embeds chapter navigation and available cover art, and
preserves book metadata. Set `BITRATE=64k` for smaller files or use the default
`96k`. To delete the ZIP after the M4B has been successfully verified, run
`curl -fsSL https://raw.githubusercontent.com/Abyssal-T/ElevenReader-Audiobook/main/worker/termux-assemble.sh | DELETE_ARCHIVE_AFTER_SUCCESS=1 bash -s -- ~/storage/downloads/BOOK.elevenexport.zip`.
No cloud TTS or paid service is involved.
