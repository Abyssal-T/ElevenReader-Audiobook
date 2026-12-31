# ElevenReader 1.7.42 offline audio pipeline map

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

The audio data path is the most valuable reusable implementation reference: it has the per-chapter identity, conversion/poll/download stages, streamed response consumption, chunk decoding, MP3 preroll handling and final chapter status. The patch should capture the final decoded audio/chapter file into its own store and then hand it to its own assembler. It should not need ElevenReader's offline playback cache, expiry policy, soundscape data, DRM release, or offline-read aggregate state for M4B output.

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

This is strong structural evidence that the TTS-generated chapter path and the DRM/HLS media-audiobook path are separate. It does **not** yet prove every response body is clear audio or identify every server policy. For our TTS-to-M4B goal, investigate and hook the generated TTS chapter pipeline first; do not route the job through the media-audiobook DRM/HLS downloader merely because both appear in the offline UI.

Keep the app's DRM implementation and license lifecycle intact for media audiobooks. Export only audio the app makes available as ordinary usable audio through its authorized TTS generation/download path or another permitted app output. Do not attempt to extract or defeat protected HLS segments.

## Quota and restriction surfaces — what can be removed vs what cannot

### Client-side UI / client policy candidates
- `DownloadReadUseCaseImpl.navigateToOfflinePaywall()`
- `OfflineDownloadLimitReachedScreen` and its Compose lambdas/previews.
- `DownloadReadUseCaseImpl.isEligibleForOfflineDownloads()` as a client preflight gate.
- UI-specific quota error routing/toasts and offline-only banners.
- `OfflineReadsDownloader.finishQuotaLimit()` / `markRemainingChaptersQuotaError()` are client bookkeeping and failure presentation paths, but should only be removed from the replacement worker after its own failure/retry state machine is implemented.

These can be omitted from a patch-owned M4B workflow. If retaining the native offline button, its current UI flow may still route into these screens until the patch replaces that action/use case.

### Server-side policy that cannot be removed by hiding screens
- Remote conversion/download API responses and entitlement enforcement.
- API error codes returned by conversion preflight, conversion polling or chunk retrieval.
- Server-side monthly usage counters / plan checks, if the backend applies them.
- Authentication, App Check and account authorization.

The APK has explicit client handling for free-plan blocks, quota failures and a limit-reached screen, but the presence of those client methods does not establish whether the quota is enforced exclusively on the client or by the server. The API implementation and live responses must be checked. Removing a client screen or bypassing a local preflight cannot make a server reject disappear.

## Replacement strategy for this patch

1. Keep the native offline infrastructure as the default:
   - Reuse ElevenReader's WorkManager scheduling, chapter database/status rows, download progress presentation, cancellation, retries, and restart recovery wherever the hooks allow it.
   - Add a patch-owned capture/cache/export layer beside that pipeline. Do not replace the native scheduler or database simply to create M4B files.
   - A setting may select whether the patch observes the normal server-backed offline request or manages only its own capture/export lifecycle. It must not imply that client changes bypass server entitlement or quota.
2. Keep native book/voice/chapter identity and status information. Mirror only the minimal export checkpoints (chapter index/title, audio format, size, SHA-256, completion) into patch-owned storage.
3. Preserve native offline/paywall/error UI for ordinary ElevenReader downloads. The M4B export UI may add its own progress/retry/status controls, but must not break existing download presentation. Keep DRM/HLS media-audiobook handling separate and intact.
4. Build a separate persistent export state machine: waiting-for-native-download, capturing, cached, assembling, complete, retryable error, permanent source/server error, cancelled. Persist per-chapter checkpoints and hashes; resume safely after process death.
5. Capture only usable audio delivered by the authorized generated-TTS path, after the app's normal response processing has produced accessible audio bytes/files. Preserve native MP3 preroll behavior where relevant; do not attempt to export protected HLS segments.
6. Assemble cached chapter files into M4B with chapter markers and metadata in a separate background job. Keep ElevenReader responsive; never block its player or UI thread.
7. Leave actual server quota/entitlement failures visible and retryable only when the native app considers them retryable. Do not fake success or suppress backend rejection.

## Still requiring confirmation before replacing the native worker

- Exact Retrofit/OkHttp endpoint declarations and request/response schemas for ReadsDownloadAPI and ReadsUploadAPI.
- Exact server error codes and whether monthly quota is checked on the server, client, or both.
- Runtime WorkManager unique-work names/constraints/input keys and dependency-injection registration.
- The complete bytecode branch behavior of `doConvertChapterForDownload`, `doPollConversionStatus`, `doDownloadChapterChunks`, and `processStreamResponseToDisk`; the signatures are mapped, but those branches still need instruction-level inspection and device traces.
- Exact audio file naming/format/metadata and whether the returned stream is already complete MP3 or requires preroll concatenation.
- Target-device verification of cancellation, retries, process death recovery, 3k–10k chapters, and final M4B playback.

## Scope guard

This map is for replacing ElevenReader's client-side offline downloader for the user's own M4B workflow. It does not claim that server-side entitlement/quota controls can be removed by modifying the APK. No production hook is approved solely from this static map; endpoint and worker control flow must be validated before routing requests through replacement code.
