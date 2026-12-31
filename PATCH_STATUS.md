# Patch implementation status

Target: ElevenReader 1.7.42 (version code 1796682227), package `io.elevenlabs.readerapp`.

## Active end-to-end architecture

The exporter uses ElevenReader's **normal playback TTS generation service**. It does not use the native offline download/conversion pipeline.

1. The user opens a book and selects the voice in ElevenReader. The exporter records the read ID, selected voice ID, metadata, chapter boundaries, and requested chapter selection in an app-private request file.
2. The settings row opens the exporter controls. The player's Download and Retry actions are redirected to the M4B exporter; Cancel cancels the exporter. The native offline conversion action is not invoked.
3. A WorkManager foreground worker processes the saved request. Its input contains only the request-file path and work name, not the 10k-chapter JSON payload.
4. The worker creates an isolated clone of the app's `ReadsStreamingService` and opens a normal playback stream at the selected chapter's character offset and voice ID.
5. A hook on the WSS `EnrichedAudioChunk` emission captures the MP3 payload and its character-duration alignment. It writes chunks to app-private storage before the normal stream buffer consumes them. The isolated session has no Media3 player attached. Its soundscape intent is explicitly disabled and its frame sink is a no-op, preventing ambient audio from reaching the app's player. It does not play narration or change the visible reader chapter.
6. As soon as a chapter's final aligned character arrives, the exporter reconstructs that chapter's MP3 at MP3 frame boundaries, verifies it, and writes a per-chapter JSON sidecar containing the title, size, chunk count, duration, and SHA-256.
7. The manifest is refreshed in batches and at completion. Old chunk files are pruned while retaining the boundary chunk needed to split the next chapter. A process interruption therefore only requires regenerating the chapter currently in progress; already checkpointed chapters are reused after hash verification.
8. WorkManager reports stream generation, chapter progress, assembly, and copy progress. The notification includes an approximate ETA. Cancellation preserves checkpoints; retry/resume reuses the saved request and verified chapters.
9. `M4bAssembler` creates the final AAC-LC M4B with chapter navigation, metadata, and cover art. The file is copied to Android Downloads while the MediaStore item is pending; its copied size and publish update are checked before it is exposed. A completion notification offers to open it.

## Explicitly not used

- `OfflineReadsService.downloadAllChapters`
- `OfflineReadsServiceImpl` download/conversion methods
- Native offline conversion quota or download polling
- Native offline audio cache reconstruction as the source of audiobook audio
- The visible Media3 player as the audio capture destination

The app's normal playback stream remains subject to the account and service rules that apply to ordinary playback. The patch does not bypass DRM or entitlements.

## Large-book and recovery design

- Supports large chapter selections without putting the chapter list into WorkManager's size-limited `Data`.
- Streams contiguous selected ranges and saves chapters incrementally.
- Stores request JSON and chapter files in app-private storage.
- Uses atomic per-chapter sidecars and SHA-256 verification before reuse.
- Cleans stale partial capture directories on resume.
- Retains the last completed Downloads URI for status/open actions.
- Uses one unique foreground work name to avoid competing export workers.

## Validation state

- Published v0.1.59 passed the Morphe bundle build and the 10,000-chapter M4B regression suite. It also resolves `ReadsStreamingService` from ElevenReader 1.7.42's Hilt singleton component when WorkManager recreates the process, so resumption does not depend on reopening the reader screen. The capture clone disables soundscape intent and replaces the soundscape frame sink with a no-op.
- Physical runtime validation on the Samsung Galaxy S23 Ultra is still required. In particular, verify the WSS hook against the installed ElevenReader build, silent capture, the Download action interception, chapter timing, process-death resume, and opening the final M4B.
