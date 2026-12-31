# ElevenReader Audiobook

Morphe patch project targeting ElevenReader 1.7.42 (io.elevenlabs.readerapp).

The goal is straightforward: use the chapter audio ElevenReader already generates and makes available through its normal offline TTS download flow, then assemble those files into one chaptered M4B on the Android device.

## Current implementation

- Reuses ElevenReader's normal account-backed TTS conversion, offline download, eligibility, and quota behavior. The patch does not bypass server restrictions.
- Waits for the native offline read to reach READY; it does not replace ElevenReader's WorkManager downloader or make a second generation request.
- Reads the app-private chapter audio cache for the selected read and voice. DRM-protected media audiobooks are rejected; protected HLS/DRM media is not extracted.
- Uses ElevenReader's character-alignment data to split MP3 audio at chapter boundaries and calculate chapter durations. Frame indexing handles variable bitrates, MPEG versions, sample rates, padding, and Xing/Info/VBRI metadata frames rather than assuming a fixed 417-byte frame.
- Verifies each chapter with size and SHA-256 checkpoints in a schema-3 manifest. Completed chapters can be reused after interruption.
- Assembles directly from the saved chapter files—no intermediate full-book ZIP copy—using the bundled FFmpegKit Android runtime.
- Produces an AAC-LC M4B at 96 kb/s, mono, 24 kHz, with chapter navigation, available cover art, and book metadata. MP3 is converted to AAC during final assembly because the FFmpeg iPod/M4B muxer rejects MP3 stream-copy; no earlier chapter re-encoding is performed.
- Offers all-chapter export or individual chapter selection with inclusive start/end ranges. Shows a chapter-list preview, estimated runtime/output size, and a playable 30-second sample after chapter reconstruction.
- Reports phase-specific ETA for chapter reconstruction, AAC encoding, and final Downloads copy using measured progress rates.
- Selects CPU encoder threads from available cores while reducing concurrency under low-memory or thermal-pressure conditions; audio-only AAC encoding does not benefit from GPU video acceleration. Memory remains bounded instead of loading a whole audiobook into RAM.
- Runs assembly off the UI thread, reports FFmpeg progress, supports cancellation, and keeps verified chapter checkpoints when cancelled or interrupted. A partial CPU wake lock keeps the processor awake while the in-process export is active.
- Verifies the finished M4B with FFprobe before copying it to Downloads and opening the Android share sheet.

The actual TTS model is not bundled in this patch. ElevenReader continues to generate the audio using its own service and normal account permissions; this project assembles the audio that the app has already downloaded.

## Latest published bundle

[Release v0.1.46](https://github.com/Abyssal-T/ElevenReader-Audiobook/releases/tag/v0.1.46)

Download patches-0.1.46.mpp and import it with Morphe Manager. The bundle includes the FFmpegKit Java runtime, matching Android native libraries, and third-party notices; the patch injects the native libraries into the patched APK's ABI folders. The finished M4B filename uses the book title and read ID. It is a Morphe patch bundle, not a prepatched APK.

See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the bundled FFmpegKit attribution and license. Patch diagnostics now include a selectable log text box, copy-visible-text, and a full .txt save to Downloads. Startup logging no longer touches MediaStore; it writes to app-specific storage and only creates the Downloads copy when requested. The shared Morphe runtime now has an explicit R8 reachability anchor for Utils.setContext, and both extension DEX modules explicitly consume the no-obfuscation keep rules.

## Validation status

The latest CI run passed:
- Morphe bundle build and Android API checks.
- Python/FFmpeg worker regression tests, including large chapter-count coverage.

The target APK has not yet been installed and exercised on a physical device. Runtime checks still needed include native-library loading, a real ElevenReader offline TTS download, chapter timing/audio playback, cancellation/resume after process death, and final M4B playback/navigation in audiobook players. A successful CI build is not proof of those device behaviors.

## Install notes

Morphe modifies and re-signs the APK. Android normally will not install that build as an update over the Play Store-signed ElevenReader app. If Morphe Manager requires uninstalling the original first, app-private offline downloads may be erased. Keep the original EPUBs and be prepared to download them again after installing the patched build.

## Build

The GitHub Actions workflow builds the Morphe bundle on pushes to main using Java 21 and Gradle 9.9.4. The worker scripts under worker/ remain as a desktop/Termux test and recovery path; Termux is not required for the in-app M4B assembly.

## Scope and restrictions

- One selected ElevenReader voice per exported book.
- No extra cloud TTS provider or local TTS model.
- No DRM/HLS extraction or DRM bypass.
- No client-side quota bypass; server-side entitlement and usage restrictions remain in force.
- Chapter files stay in app-private storage until the verified M4B has been copied to Downloads.
