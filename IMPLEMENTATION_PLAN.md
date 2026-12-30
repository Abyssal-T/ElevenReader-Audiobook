# Implementation plan

## Phase 0 — exact target and build baseline — completed
- Kept this project isolated from ReadAlong.
- Added the Morphe patch module, exact ElevenReader 1.7.42 compatibility target, runtime extension module, and GitHub Actions build.
- The first baseline `.mpp` build passed; the updated hook + extension `.mpp` build also passed in GitHub Actions (run 52642361371).
- Pin the inspected ElevenReader version (1.7.42) and collect exact DEX/smali fingerprints for the offline-download entry point, read selection, chunk cache reader, and chapter metadata.
- Confirm the patch can identify the intended imported read without guessing from the currently playing item.

## Phase 1 — supported bulk generation
- Add a clearly labeled export action inside ElevenReader.
- Call the same app use case as its built-in offline-download action.
- Preserve free-plan, subscription, credit, quota, and server error handling.
- Track chapter-level progress and persist job state so process death does not lose the export queue.
- First acceptance test: a small imported EPUB successfully completes every chapter using the user's normal account entitlement.

## Phase 2 — durable chunk extraction — prototype implemented
- The extension copies only completed `_chunk.json` and `.preroll.mp3` files from the native cache.
- Copies are written atomically and are idempotent by comparing file size and modification time.
- Per-chapter JSON sidecars record the offline read ID, chapter index, starting character offset, character count, and copied-file totals.
- Remaining: add checksums, persist a complete source manifest, validate exact chapter-to-chunk mapping, and verify restart recovery.

## Phase 3 — M4B assembly — not implemented yet
- Confirm the stored chunk payload codec and exact preroll ordering on a real downloaded chapter.
- Build a streaming assembler that does not load the whole book into memory.
- Preserve chapter boundaries and alignment, then write M4B chapter markers, metadata, and cover art.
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
