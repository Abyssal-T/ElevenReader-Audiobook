# Testing the experimental 1.7.42 patch

## Current artifact

The patch bundle and Java extension compiled successfully in GitHub Actions:

- Workflow run: https://github.com/Abyssal-T/ElevenReader-Audiobook/actions/runs/52642361371
- Artifact: `elevenreader-morphe-mpp`
- Bundle inside the artifact ZIP: `patches-0.1.0.mpp`

This confirms compilation only. The bundle has not yet been applied to the uploaded APK or run on a phone.

## Safe first test

1. Download the `elevenreader-morphe-mpp` artifact from the workflow run above and extract `patches-0.1.0.mpp`.
2. Use Morphe Desktop/Manager to apply the bundle to a clean, original ElevenReader 1.7.42 package. Keep a copy of the original installer and do not patch an already-patched APK.
3. Install the patched build using the normal Morphe install flow.
4. Sign in normally and import or select a small test EPUB.
5. Use ElevenReader's own offline-download feature for that read. This patch does not add a new download button and does not start generation by itself.
6. After a chapter completes, inspect the app-specific external files directory:

   `Android/data/io.elevenlabs.readerapp/files/ElevenReaderAudiobook/<readId>/<voiceId>/`

   Expected contents:
   - `*_chunk.json` — structured audio chunk and alignment records
   - `*.preroll.mp3` — any preroll audio saved by ElevenReader
   - `chapters/000000.json`, etc. — chapter index and character-offset metadata
   - `EXPORT_STATUS.txt` — latest mirror status

## What to report

- Whether Morphe matches both fingerprints against the original 1.7.42 APK.
- Whether the patched app installs and launches.
- Whether a native offline chapter download completes without a crash.
- Whether the output folder appears and contains chunk JSON files.
- Whether the chapter sidecar indices and offsets advance as chapters finish.

Do not use the 3,000-chapter book as the first test. Start with a small EPUB and confirm the path end-to-end.

## Important limitation

This build mirrors the native offline chunk cache. It does **not** yet assemble an M4B, add chapter markers to an audiobook container, or expose a user-facing export screen. Do not treat the presence of copied chunk files as a completed audiobook. The next milestone is to verify the real chunk payload/ordering and implement the streaming M4B assembler.
