# ElevenReader 1.7.42 target analysis

This document records observations from the user-provided APK/decompiler output. It is not a claim that the patch is already implemented.

## Confirmed stream model

### Audio chunk object

Class: `io.elevenlabs.data.model.response.EnrichedAudioChunk`

Observed fields/accessors:

- `Alignment alignment`
- `String audio`
- `boolean isFinal`
- `List<WebSocketSpeaker> speakers`
- `boolean isModeratedText`
- `getAudio()`, `getAlignment()`, `isFinal()`, `getSpeakers()`

The audio payload is represented as a string and decoded by the app with `hh1.b(audio)` into its internal byte-buffer type.

### Live stream session

Class: `io.elevenlabs.data.services.WssStreamingSession`

The constructor selects a chunk source based on the URI:

- `offlineRead://...` uses `OfflineChunkFlowFactory`.
- Other URIs use `StreamingApiChunkFlowFactory`.

The session collects `EnrichedAudioChunk` values in `WssStreamingSession.AnonymousClass1.AnonymousClass4.emit(...)`. It decodes the audio payload, appends audio bytes to its internal queue, updates alignment timing, tracks speakers, and observes the final-chunk flag.

This collector was identified as a possible capture hook, but the preferred design is now to read the completed offline cache rather than intercept live playback.

## Offline download subsystem

Relevant classes:

- `io.elevenlabs.data.services.OfflineReadsServiceImpl`
- `io.elevenlabs.data.worker.OfflineReadsDownloader`
- `io.elevenlabs.data.services.OfflineChunkFlowFactory`
- `io.elevenlabs.domain.model.OfflineChapterData`

The offline downloader contains chapter conversion/download methods and database-backed offline-read records. The decompiler could not reconstruct several coroutine method bodies, so the exact service request sequence remains to be verified from smali.

### Imported read handling

Imported/user-uploaded reads are stored as normal read records (the metadata model includes `fromUserImport`). The all-chapters offline method looks up the supplied read ID in `ReadsDao`, reads its chapter-bearing metadata record, selects TTS versus media from the record's audio type, then schedules the corresponding download path. The method does not itself reject a record because it came from a user import.

This is promising, but does not prove every imported EPUB is eligible. Server-side eligibility and chapter metadata can still reject a particular imported item; test with the user's imported EPUB on-device.

## Confirmed built-in bulk-download path

- `OfflineReadsService.downloadAllChapters(readId, voiceId, timestamp, fast, continuation)` is a real service API.
- `DownloadReadUseCaseImpl.startAllChapters(...)` already calls it; the player exposes an existing `DownloadAction.DOWNLOAD` action that reaches this flow.
- The service explicitly blocks free-plan users and returns `DownloadReadResult.Error.UserIsOnFreePlan`; it also routes through existing conversion/credit limits. The patch must preserve these checks.
- Completed offline TTS chunks are stored under the app-private `files/audiodata-v1/{readId}/{voiceId}/` tree. `DiskChunkReader` reads ordered `{alignmentPosition}_chunk.json` files, each deserializing to `EnrichedAudioChunk`; optional `{alignmentPosition}.preroll.mp3` files are also present.

## Proposed implementation order

1. Add an explicit in-app export action for the currently selected imported read.
2. Reuse `DownloadReadUseCaseImpl.startAllChapters` / `OfflineReadsService.downloadAllChapters` to generate and download every chapter through ElevenReader's own supported flow.
3. Observe offline-read/chapter status until every chapter is ready; keep per-chapter failure and retry states visible.
4. Read the ordered `EnrichedAudioChunk` cache for each chapter, decode audio payloads, and preserve alignment as a sidecar while assembling a chaptered M4B.
5. Copy completed chapter outputs to durable app storage so they survive service cache expiry/cleanup; support restart recovery and partial exports.
6. Validate imported EPUB eligibility, interruption/restart, storage pressure, long books, and incomplete/failed chapter handling on the target phone.

## Constraints and open questions

- A chunk-capture hook only saves audio that ElevenReader actually generates. It does not by itself make the service generate faster than playback or create an API for arbitrary EPUB chapters.
- Generation throughput, quota behavior, supported imported-book paths, and whether chapter generation can run without real-time playback must be measured on the account/app flow.
- The patch must respect account entitlements, quota, service limits, and content protections. It must not bypass DRM, subscription checks, paywalls, or credits.
- A book-scale workflow (thousands of chapters and hundreds of hours) requires bounded queues, incremental disk writes, restart recovery, and M4B assembly that does not load the whole book into memory.
