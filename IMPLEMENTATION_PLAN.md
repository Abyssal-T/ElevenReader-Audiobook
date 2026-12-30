# Implementation plan

## Phase 0 — exact target and build baseline
- Keep this project isolated from ReadAlong.
- Build the unmodified Morphe template to establish a clean baseline.
- Pin the inspected ElevenReader version (1.7.42) and collect exact DEX/smali fingerprints for the offline-download entry point, read selection, chunk cache reader, and chapter metadata.
- Confirm the patch can identify the intended imported read without guessing from the currently playing item.

## Phase 1 — supported bulk generation
- Add a clearly labeled export action inside ElevenReader.
- Call the same app use case as its built-in offline-download action.
- Preserve free-plan, subscription, credit, quota, and server error handling.
- Track chapter-level progress and persist job state so process death does not lose the export queue.
- First acceptance test: a small imported EPUB successfully completes every chapter using the user's normal account entitlement.

## Phase 2 — durable chunk extraction
- Read only completed offline chunk records.
- Decode the app's audio payload using verified compatible routines.
- Write each chunk to app-controlled durable storage immediately; write a manifest with chapter order, chunk order, alignment, voice ID, source read ID, and checksums.
- Make writes atomic and idempotent; resume after app restart and detect missing/corrupt chunks.
- Never delete ElevenReader's cache as part of export.

## Phase 3 — M4B assembly
- Join chapter audio incrementally without loading the entire book into RAM.
- Preserve chapter boundaries and alignment in a sidecar.
- Write M4B chapter markers, title/author/album metadata, and cover image when available.
- Validate duration, audio continuity, chapter timestamps, and output integrity.

## Phase 4 — scale and resilience
- Test books with increasing chapter counts and storage sizes.
- Bound concurrent downloads and disk buffers.
- Handle partial failures, retries, cancellation, low storage, and process death.
- Measure actual generation throughput. Do not promise faster-than-real-time processing unless the supported ElevenReader pipeline demonstrates it.

## Release gates
- No patch release until the target fingerprint is exact and the Morphe bundle builds.
- No APK claim until a patched APK has actually been generated.
- No “complete book” claim until chapter count, duration, chapter navigation, and audio continuity are verified.
