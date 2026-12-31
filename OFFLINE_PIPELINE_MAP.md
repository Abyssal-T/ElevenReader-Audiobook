# ElevenReader 1.7.42 pipeline map

> **Important:** The native offline pipeline documented below is retained as a reverse-engineering reference only. The active audiobook exporter does not call it and does not use its monthly offline-conversion quota.

## Active M4B exporter path

```text
Account/settings exporter row or player Download action
  -> OfflineAudioExportBridge.beginExport
       -> persist request JSON in app-private storage
       -> enqueue unique WorkManager foreground job
            -> PlaybackExportWorker
                 -> clone ElevenReader ReadsStreamingService
                 -> ReadsStreamingService.open(readId, characterOffset, voiceId)
                      -> normal WSS playback generation (disabled SoundscapeIntent + no-op SoundscapeFrameSink)
                           -> WssStreamingSession EnrichedAudioChunk emission
                                -> capture MP3 payload + alignment
                                -> save chunk checkpoint
                                -> once chapter end is covered:
                                     -> split chapter at MP3 frame boundaries
                                     -> save chapter MP3 + SHA-256 sidecar
                                     -> update manifest
                 -> M4bAssembler
                      -> AAC-LC M4B + chapter navigation + metadata + cover
                 -> MediaStore Downloads (verify copied size + publish update)
                      -> completion notification / open action
```

### Separation from the native offline pipeline

- The isolated stream is captured before any player buffer; it is not connected to Media3 and does not make the visible reader play or navigate.
- The exporter does not call `OfflineReadsService.downloadAllChapters`, native offline conversion, offline quota checks, or native download polling.
- The Download/Retry action is redirected to the M4B worker; Cancel stops the worker and preserves chapter checkpoints.
- Ordinary playback service access and server-side entitlements still apply. This is not a quota or DRM bypass.

### Checkpoint and scale behavior

- Chapter audio is saved incrementally as each chapter's final aligned character arrives.
- Each completed chapter has an atomic sidecar with size, duration, chunk count, and SHA-256.
- The worker verifies sidecars before reusing chapter files after restart.
- Chunk files are pruned while keeping the one boundary chunk required for the next chapter.
- Large chapter selections are streamed in contiguous ranges; the 10,000-chapter M4B assembler regression is covered in CI.

---

## Legacy native offline audio pipeline (reference only)

Target APK: `io.elevenlabs.readerapp`, version 1.7.42 / versionCode 1796682227.
Source examined: base APK DEX files from the matching APKM. This is a structural DEX map (class descriptors, method signatures, fields/strings and known call relationships), not a claim that every bytecode branch has been fully decompiled or dynamically verified.

## End-to-end client flow

```text
PlayerActionsSheet / DownloadTile
  -> DownloadActionHelper.addHandlers
  -> DownloadReadUseCaseImpl
       -> resolveReadMeta / mediaVoiceId / ttsVoiceId
       -> isEligibleForOfflineDownloads
       -> OfflineReadsService.downloadAllChapters(readId, voiceId, ...)
            -> OfflineReadsServiceImpl.downloadAllChapters
                 -> downloadTtsRead / doSubmitWorkStep
                 -> persist OfflineRead + OfflineChapter rows
                 -> enqueue WorkManager work
                      -> OfflineReadsDownloadWorker.doWork
                           -> OfflineReadsDownloader.doWork
                                -> ensureOfflineReadExists
                                -> get pending chapters from OfflineReadsDao
                                -> downloadChapter
                                     -> doConvertChapterForDownload
                                     -> doPollConversionStatus
                                     -> doDownloadChapterChunks
                                          -> ReadsDownloadAPI / ReadsUploadAPI
                                          -> processStreamResponseToDisk
                                          -> decodeChunkLine
                                          -> appendPreroll
                                     -> markChapterReady
                                -> settle/fail chapter attempts
                 -> DAO aggregate/status updates
  -> Player offline state / download status UI
```

The UI entry is a client-side request coordinator. The actual audio conversion and chunk retrieval cross API boundaries. The Android worker owns orchestration, retries, local file writing, chapter status, and failure presentation; it does not prove that the server-side conversion/quota policy is client-controlled.

## Entry point and use-case layer

### `DownloadActionHelper`
- `addHandlers(ActionSpecBuilder.HandlerScope, ...)`: wires the player's download actions.
- `PlayerActionsSheetKt.DownloadTile(...)`: player UI surface.
- `DownloadTile$lambda$0$0(..., DownloadAction)`: click dispatch.
- The patch currently intercepts the action dispatch to observe normal DOWNLOAD / REMOVE_DOWNLOAD actions.

### `DownloadReadUseCaseImpl`
Constructor dependencies include `OfflineReadsService`, `ReadsService`, `VoicesService`, `CustomerService`, `NavigationService`, `ToastService`, string/logging providers, voice preference store, and save callback.

Relevant methods:
- `invoke(readId, ...)`: normal whole-read download entry.
- `invokeForChapter(readId, chapterIndex, ...)`: chapter-only path.
- `invokeRetry(...)`: retry path.
- `invokeWithVoice(readId, voiceId, ..., ...)`: voice-specific path.
- `startAllChapters(readId, voiceId, ...)`: delegates the whole-read request to the offline service.
- `isEligibleForOfflineDownloads()`: client-side eligibility check.
- `navigateToOfflinePaywall()`: client navigation to the offline entitlement/paywall UI.
- `handleResult(...) / handleChapterResult(...)`: maps service outcomes to UI messages/results.
- `isWholeBookTooLarge(...)`, `permanentFailureMessage(...)`: client-facing failure classification.
- `resolveReadMeta(...)`, `mediaVoiceId(...)`, `resolveDirectVoiceId(...)`, `ttsVoiceId(...)`: resolves book/voice identity.

**Patch-relevant distinction:** `navigateToOfflinePaywall` and the UI screens are client presentation. `isEligibleForOfflineDownloads` is a client gate, but removing it does not grant server entitlement. Requests can still be rejected by the service/API.

## Service / persistence / scheduling layer

### `OfflineReadsServiceImpl`
Constructor dependencies include Android context, ReadsAPI, ReadsDao, OfflineReadsDao, storage lock, logger, dispatcher, analytics, CustomerService, VoiceExpressivenessResolver, and offline soundscape store.

Relevant methods:
- `downloadAllChapters(readId, voiceId, ...)`
- `downloadChapter(readId, voiceId, chapterIndex, ...)`
- `doSubmitWorkStep(...)`
- `downloadTtsRead(...)`
- `preflightConvertChapter(...)`
- `doConvertChapterForDownload(...)` (delegated into downloader)
- `doPollConversionStatus(...)` (delegated into downloader)
- `insertChapterEntities(...)`
- `retryDownload(...)`, `reEnqueueExpiredChapters(...)`, `recheckPermanentFailures(...)`
- `chapterDownloadSettings(...)`, `switchVoice(...)`
- `removeDownload(...)`, `removeChapterDownload(...)`, `deleteAllDownloads(...)`
- `isDownloadExpired(...)`, `cleanupExpiredDownloads(...)`
- `handleConvertError(...)`, `logFreePlanBlocked(...)`, `logPermanentFailure(...)`
- `scheduleDrmRelease(...)`, `removeHlsCache(...)` (media/DRM lifecycle, not needed for plain patch-owned MP3/M4B assembly unless the chosen path handles media reads).

The service creates and persists the offline read/chapter state, manages retry/expiry/voice changes and schedules work. It is the boundary between the app's client workflow and remote conversion/download APIs.

### WorkManager worker
`OfflineReadsDownloadWorker` extends the AndroidX WorkManager worker and exposes `doWork()`. It is the durable scheduling entry. The worker delegates into the injected downloader and receives stop/online callbacks. A replacement should preserve unique-work semantics, cancellation, restart recovery and concurrency limits if it replaces this worker.

### DAO / database
`OfflineReadsDao` exposes:
- `beginDownloadRequest`
- `insertChaptersIfParentExists`
- `getChaptersToDownload`
- `updateDownloadingChapter`
- `markChapterError`
- `markChapterReady` (via downloader/service)
- `failUnfinishedChapters`
- `recordNetworkFailure`
- `addDownloadAttemptId` / `takeDownloadAttemptIds`
- `takeSettledDownloadAttempts`
- `deleteChapterAndTakeAttempts`
- `recomputeReadAggregate`

The DAO stores per-book and per-chapter state plus attempt IDs so repeated work can be reconciled after retries/process death. A patch-owned replacement should not reuse or mutate ElevenReader's private DB schema; use its own manifest/database and durable chunk cache.

## Audio-generation and response layer

### `OfflineReadsDownloader`
Constructor dependencies:
- Android Context
- OfflineReadsDao
- ReadsDao
- ReadsAPI
- ReadsUploadAPI
- ReadsDownloadAPI
- AppCheckTokenService
- DispatcherFactory
- Logger
- additional internal dependency
- Analytics
- NavigationService
- OfflineSoundscapeDownloads

Important methods:
- `doWork(offlineReadId, VoiceExpressiveness, ...)`: core orchestration.
- `ensureOfflineReadExists`, `ensureWorkNotStopped`, `isStopped`, `isOnline`: lifecycle and cancellation/network gates.
- `drainPendingChapters`, `downloadChapter`: chapter scheduling and per-chapter processing.
- `doConvertChapterForDownload(readId, voiceId, chapterIndex, ...)`: asks the conversion flow to prepare chapter audio.
- `doPollConversionStatus(...)`: polls conversion status.
- `doDownloadChapterChunks(...)`: retrieves the converted audio stream/chunks.
- `processStreamResponseToDisk(..., ResponseBody, ...)`: consumes the response body and writes audio data to disk.
- `decodeChunkLine(line)`: decodes a stream line into `EnrichedAudioChunk`.
- `appendPreroll(file, ...)`: handles MP3 preroll/frame-boundary continuity.
- `markChapterReady`, `markRemainingChaptersQuotaError`, `finishQuotaLimit`: chapter completion and quota-failure settlement.
- `handleNetworkError`, `handleUnrecoverableError`: error recovery.
- `deleteAudioFolder`: local cache cleanup.
- `startRequest(stage)`: diagnostic stage tracking.

Nested types include:
- `ChapterErrorException` with API error code and `OfflineDownloadFailure`.
- `HtmlDownloadException` with HTTP status.
- `IncompleteStreamException`, `OfflineReadEntityGoneException`, `StoppedException`.
- `StreamControlLine`, which carries control/error data in the chunk stream.

The audio data path is the source of the authorized generated-TTS audio. The active patch does not replace this worker or make its own conversion/download API requests. It waits for the native offline read to reach READY, then reads the generated audio already stored in the app-private read/voice cache. The chapter collector uses the app's alignment data to reconstruct chapter files and hands those files to the patch-owned M4B assembler. It does not use the separate media-audiobook DRM/HLS path.

## Important distinction: generated TTS chapters vs DRM/HLS media audiobooks

The APK contains two distinct offline-download families. They should not be treated as one pipeline:

- **Generated TTS chapters:** `OfflineReadsServiceImpl.downloadTtsRead` creates an offline read with the TTS type and schedules `OfflineReadsDownloadWorker` / `OfflineReadsDownloader`. The latter calls the chapter conversion and polling methods on `ReadsAPI`, then downloads the generated chapter response through its streamed response processor.
- **Purchased/hosted media audiobooks:** `OfflineReadsServiceImpl.downloadMediaRead` is a separate path handled by `OfflineMediaDownloader`. The APK also contains a separate `DrmAPI.getDrmToken`, Axinom DRM components, a DRM download client, HLS cache handling, key-set IDs, and DRM license release workers.

The API interface signatures found in DEX include:
- `ReadsAPI.convertChapterForDownload(readId, voiceId, chapterIndex, ...)`
- `ReadsAPI.convertAllChaptersForDownload(readId, voiceId, ...)`
- `ReadsAPI.getChapterConversionStatus(readId, voiceId, chapterIndex, ...)`
- `ReadsDownloadAPI.downloadRead(...)`
- `DrmAPI.getDrmToken(...)`

This is strong structural evidence that the TTS-generated chapter path and the DRM/HLS media-audiobook path are separate. It does **not** prove every response body is clear audio or identify every server policy. The active patch relies only on audio that ElevenReader has already made available in its ordinary offline TTS cache after a successful READY state; it does not route the export through the DRM/HLS media-audiobook downloader.

Keep the app's DRM implementation and license lifecycle intact for media audiobooks. Export only audio the app makes available as ordinary usable audio through its authorized TTS generation/download path or another permitted app output. Do not attempt to extract or defeat protected HLS segments.

## Quota and restriction surfaces — what can be removed vs what cannot

### Client-side UI / client policy candidates
- `DownloadReadUseCaseImpl.navigateToOfflinePaywall()`
- `OfflineDownloadLimitReachedScreen` and its Compose lambdas/previews.
- `DownloadReadUseCaseImpl.isEligibleForOfflineDownloads()` as a client preflight gate.
- UI-specific quota error routing/toasts and offline-only banners.
- `OfflineReadsDownloader.finishQuotaLimit()` / `markRemainingChaptersQuotaError()` are client bookkeeping and failure presentation paths, but should only be removed from the replacement worker after its own failure/retry state machine is implemented.

The current patch deliberately preserves these native eligibility, paywall, and error paths. It observes the normal download action and begins local export only after the native offline download has succeeded. It does not remove these checks or hide their failures.

### Server-side policy that cannot be removed by hiding screens
- Remote conversion/download API responses and entitlement enforcement.
- API error codes returned by conversion preflight, conversion polling or chunk retrieval.
- Server-side monthly usage counters / plan checks, if the backend applies them.
- Authentication, App Check and account authorization.

The APK has explicit client handling for free-plan blocks, quota failures and a limit-reached screen, but the presence of those client methods does not establish whether the quota is enforced exclusively on the client or by the server. The API implementation and live responses must be checked. Removing a client screen or bypassing a local preflight cannot make a server reject disappear.

## Exporter implementation boundary

The exporter owns its complete job lifecycle. The player Download / Retry action is intercepted and routed to the patch-owned export request; Cancel is routed to the patch-owned worker. No native offline-read request is started or awaited.

The active path is:

```text
Player Download / exporter settings
  -> patch-owned request + chapter selection
  -> unique WorkManager foreground job
  -> clone the app-owned ReadsStreamingService
  -> open a separately tagged normal playback stream
  -> capture EnrichedAudioChunk audio + character alignment
  -> verify and checkpoint chapter audio
  -> assemble M4B with chapter markers, metadata and cover
  -> save to Downloads and notify completion
```

The old `exportOfflineBook()` path, which read ElevenReader's `audiodata-v1` offline cache, has been removed. The obsolete automatic/manual mode that implied waiting for native offline downloads has also been removed. The native offline download implementation is not a dependency, prerequisite, fallback, or source of audio for this exporter.

## Reusable capabilities retained

- **Book metadata and chapter selection:** read/voice identity, chapter titles and character offsets, individual chapter selection, and inclusive ranges.
- **Normal playback streaming:** use the app-provided `ReadsStreamingService` and its standard authenticated generation flow in an isolated tagged session. This is the only audio-generation path.
- **Audio plus alignment capture:** retain the generated audio and character timing together so chapter boundaries and durations can be reconstructed correctly.
- **Durable chunk/chapter checkpoints:** atomic writes, SHA-256 verification, idempotent reuse, incomplete-stream detection, and restart recovery.
- **Background job control:** unique WorkManager work, foreground progress notification, cancellation, retry, resume, and progress/ETA reporting.
- **M4B assembly:** preserve source audio when possible, transcode only when required, and write chapter navigation, metadata, and cover art.
- **Diagnostics and validation:** useful failure logs, format validation, integrity checks, and build/regression tests.

## Explicitly excluded from the exporter

- Native offline-download workers, offline conversion/polling endpoints, offline cache reads, and native offline quota/paywall state.
- Native offline download status as a condition for starting or completing an export.
- DRM/HLS extraction or any attempt to bypass server-side access controls. Ordinary playback authentication and service entitlements still apply.
