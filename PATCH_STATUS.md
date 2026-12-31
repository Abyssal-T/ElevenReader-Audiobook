# Patch implementation status

Target: ElevenReader 1.7.42 (version code 1796682227), package io.elevenlabs.readerapp.

## Current end-to-end design

The patch uses ElevenReader's own generated TTS chapter audio. It does not bundle a TTS model, replace the app's voice generation, or use Android/Samsung Read Aloud.

1. The user requests a normal ElevenReader offline TTS download for a selected read and voice.
2. ElevenReader performs its usual account, eligibility, quota, conversion, polling, and chapter download flow. The patch does not bypass any server-side restriction.
3. The patch waits for the offline read to reach READY and reads the app-private generated-audio cache for that read and voice.
4. Chapter MP3 files are reconstructed from the native audio chunks using the chapter text ranges and character-alignment durations.
5. Each chapter is checkpointed with byte count, chunk count, SHA-256, title, and aligned duration in an atomic schema-3 manifest.
6. FFmpegKit assembles the saved chapter files directly into an M4B. It adds chapter markers, book metadata, and available cover art.
7. FFprobe verifies AAC audio, nonzero duration, and the expected chapter count. Only then is the M4B copied to Downloads and offered through the Android share sheet.

## Native download integration

- The patch intercepts the player's existing download action and keeps ElevenReader's normal download flow as the source of audio.
- It does not issue a separate conversion API request or replace the native WorkManager downloader.
- The collector requires the native offline read to be READY and rejects DRM-protected media audiobooks.
- The generated-TTS cache is read from the app-private audiodata-v1 read/voice store; the patch does not access protected HLS segments or DRM keys.
- Native offline-download eligibility, quota, server response, account state, and error behavior remain authoritative.
- The exporter keeps its own checkpoints and never mutates ElevenReader's private database schema.

## Chapter reconstruction and recovery

- Uses ElevenReader's character-alignment arrays to select the relevant audio chunk ranges for each chapter.
- MP3 boundaries are found by parsing actual MPEG frame headers and durations (including VBR bitrate changes, MPEG versions, sample rates, padding, and Xing/Info/VBRI metadata frames); no fixed 417-byte frame assumption remains.
- Native chapter ordinals are normalized from either a complete zero-based or one-based sequence before checkpointing.
- Chapter durations are calculated from the aligned character durations and persisted in the manifest; the assembler does not assume a fixed MP3 frame duration.
- Completed chapter files are verified by size and SHA-256 before reuse.
- Manifest schema 3 records chapter duration as well as identity, filename, bytes, chunk count, hash, and encoded title.
- Older schema-2 checkpoints are not trusted for duration; affected chapters are regenerated from the existing native audio cache.
- M4B assembly reads chapter files directly from the checkpoint directory. It does not create and re-extract a full-book ZIP copy.
- Cancellation is checked between chapters and chunks, during FFmpeg execution, and while copying the final M4B to Downloads. Cancelling removes partial output but preserves completed chapter checkpoints.
- FFmpeg statistics update the progress dialog. The user can retry from the Downloaded action.

## On-device M4B runtime

- FFmpegKit maintained audio runtime is included as an Android AAR dependency.
- The AAR's JNI libraries and optional third-party notice asset are extracted during the Gradle build and packaged as resources in the patch JAR.
- The patch injects those libraries into the patched APK's lib/<abi>/ folders. An existing app-provided libc++_shared.so is reused rather than overwritten.
- The extension minimum SDK is 26 to satisfy the native runtime requirement.
- Output: AAC-LC, 96 kb/s, mono, 24 kHz, M4B/MP4 container. The Downloads filename uses the book title plus read ID.
- Chapter navigation is written from aligned durations; available cover art and book metadata are included.
- FFprobe checks the resulting file before it is copied to Downloads.
- For estimated outputs above 3 GB, the assembler omits the faststart rewrite to avoid a second full-file rewrite and extra temporary storage.

## Selection, preview, ETA, and device performance

- Manual export supports all chapters, individual chapter checkboxes, or inclusive start/end chapter ranges. Supplying only a start means start through the final chapter; supplying only an end means the first chapter through that end.
- A pre-export preview lists the exact included chapter titles and estimates runtime from chapter character counts at a planning rate of 150 words/minute. The output-size estimate uses the configured 96 kb/s AAC output rate.
- After selected chapter audio is reconstructed, the user can play a 30-second sample before allowing M4B assembly to proceed.
- ETA is calculated separately for chapter reconstruction, FFmpeg encoding, and final Downloads copy from observed progress rates; estimates improve as each phase runs.
- AAC encoding uses up to eight available CPU threads, reduced when available memory is low or Android reports moderate/severe thermal pressure. The exporter uses bounded buffers and does not load the complete book into RAM.
- GPU acceleration is not used for the audio-only AAC encode because GPU video acceleration does not speed up this workload.
- A timed partial wake lock keeps the CPU awake while the current process is exporting. This is not equivalent to a WorkManager foreground job: process-death recovery remains checkpoint-based and automatic background continuation still needs a dedicated foreground-work implementation and device testing.

## Settings diagnostics entry

The patch hooks the verified AccountScreenUI composable and adds a visible Patch diagnostics · Logs & crash report entry to the account/settings content. Tapping it opens the existing diagnostics dialog and share flow. The logger records startup checkpoints, patch events, uncaught exception stack traces, and a logcat dump on crash.

The entry is implemented as a native Android overlay attached to the account screen's content root, not as a native Compose list row. It opens the M4B export-mode setting or a selectable diagnostic-log view with Copy visible text and Save full .txt. The active log is written to app-specific storage; MediaStore is used only after the user explicitly saves the full log to Downloads. It still requires visual and navigation validation on the target device.

## Retained experimental code

PlaybackAudioChunkCache, PlaybackStreamCaptureBridge, and PlaybackCacheArchiveExporter remain in the repository as format-aware cache/archive experiments. They are not the active M4B path. The active path is the verified native offline TTS cache -> chapter checkpoints -> on-device FFmpegKit M4B flow described above.

The Python/FFmpeg worker remains useful for CI regression tests and manual recovery, but Termux is not required for the in-app M4B assembly.

## CI validation

Latest published bundle: v0.1.46.

Latest completed CI run:
- Worker and large-book regression tests: passed.
- Morphe bundle build and Android API checks: passed.
- Release publication: passed.
- The published MPP v0.1.46 is approximately 22.2 MB, including the FFmpegKit native runtime payload.

These checks prove that the source compiles, the patch bundle is built, the native payload is packaged, and the separate worker tests pass. They do not prove that FFmpeg loads successfully inside ElevenReader on a physical device.

## Runtime startup hardening (v0.1.40)

A user-provided device log showed a fatal InstantiationError in Morphe's Utils.setContext hook during MainActivity.onCreate, plus NoSuchMethodError failures in the earlier diagnostics logger. The shared-runtime anchor now contains an explicit reference to Utils.setContext so R8 retains its transitive code, and extension obfuscation is disabled to prevent short synthetic class names colliding with the already-obfuscated target APK. The shared keep rules are explicitly added to both the extension and shared-runtime release build types. CrashLogProvider no longer uses MediaStore during Application startup; it stores logs in app-specific storage and writes a Downloads .txt copy only when the user requests it.

The v0.1.41 bundle builds and passes both CI jobs, including the 3,000/10,000-chapter regression tests, but the startup fix has not yet been re-tested on the physical device. The original log's fatal exception must be confirmed absent after installing the new bundle.

## Remaining validation before calling it complete

1. Install the Morphe-patched ElevenReader 1.7.42 APK on the target Android device and confirm the injected arm64 libraries load.
2. Download a real TTS book through ElevenReader's normal offline flow and confirm the exporter finds its chapter audio cache.
3. Verify chapter file sizes, durations, alignment, and the resulting M4B against a real book with multiple chapters.
4. Play the M4B in at least two Android audiobook players and confirm chapter navigation, cover art, and metadata.
5. Test cancellation during chapter extraction, FFmpeg assembly, and Downloads copy; then resume without regenerating completed chapters.
6. Force-stop/restart the app during export and confirm the pending export can resume from persisted chapter checkpoints.
7. Test quota/server rejection and confirm the original ElevenReader status and error handling remain intact.
8. Verify a very large real book on-device; CI's 10,000-chapter worker fixture is not a substitute for device storage, thermal, and memory testing.

## Known limitations

- The export source is the normal ElevenReader offline TTS download. A book must be eligible and fully downloaded by ElevenReader before M4B assembly.
- No local TTS model is bundled; ElevenReader's own service generates the audio.
- No quota bypass, DRM/HLS extraction, or media-audiobook decryption is implemented.
- The export state is persisted and resumable, but assembly currently runs in a patch-owned background thread rather than a dedicated WorkManager foreground job. If Android kills the process, the next app foreground/resume can restart from saved chapter checkpoints; continuous background execution has not been device-validated.
- The server-backed/client-managed settings selector discussed during design is not implemented as a user-facing setting. Current behavior is intentionally server-backed for native generation and client-managed only for local checkpointing/assembly.

## Completion status

Implementation and CI packaging are substantially complete, but this is not yet 100% validated. The remaining blocker is real-device end-to-end verification against ElevenReader 1.7.42, especially native FFmpeg loading, the actual offline cache layout, process-death recovery, and final M4B playback/navigation.
