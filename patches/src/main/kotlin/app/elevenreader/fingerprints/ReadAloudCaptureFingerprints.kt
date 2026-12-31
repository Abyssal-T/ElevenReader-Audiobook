package app.elevenreader.fingerprints

import app.morphe.patcher.Fingerprint

/**
 * Signature-anchored matches derived from the ElevenReader 1.7.42 APKM.
 * Candidate matches are not hooked until register layout and control flow are
 * validated against the exact target build.
 */
internal object DownloadActionHelperAddHandlersFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/library/DownloadActionHelper;",
    name = "addHandlers",
    returnType = "V",
    parameters = listOf("Lio/elevenlabs/ui/components/ActionSpecBuilder\$HandlerScope;", "Lkv3;")
)
internal object DownloadReadUseCaseStartAllChaptersFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/usecase/DownloadReadUseCaseImpl;",
    name = "startAllChapters",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/String;", "Ljava/lang/String;", "J", "Z", "Ljz1;")
)
internal object OfflineReadsServiceDownloadAllChaptersFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/OfflineReadsServiceImpl;",
    name = "downloadAllChapters",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljava/lang/String;", "Ljava/lang/String;", "J", "Z", "Ljz1;")
)
internal object OfflineReadsDownloadWorkerDoWorkFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/worker/OfflineReadsDownloadWorker;",
    name = "doWork",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ljz1;")
)
internal object OfflineReadsDownloaderDoWorkFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/worker/OfflineReadsDownloader;",
    name = "doWork",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("J", "Lio/elevenlabs/domain/model/VoiceExpressiveness;", "Ljz1;")
)
internal object PlayerActionsDownloadTileFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/elements/echo/menu/PlayerActionsSheetKt;",
    name = "DownloadTile",
    returnType = "V",
    parameters = listOf("Lxo8;", "Lio/elevenlabs/domain/model/ReadMeta;", "Lio/elevenlabs/ui/components/scaffolds/BottomSheetControl;", "Lyv3;", "Lds1;", "I")
)
internal object PlayerActionsDownloadTileClickFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/elements/echo/menu/PlayerActionsSheetKt;",
    name = "DownloadTile\$lambda\$0\$0",
    returnType = "Lvta;",
    parameters = listOf("Lyv3;", "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/DownloadAction;")
)
internal object ComponentActivityOnResumeFingerprint : Fingerprint(
    definingClass = "Landroidx/activity/ComponentActivity;",
    name = "onResume",
    returnType = "V",
    parameters = listOf()
)
internal object AccountScreenUiFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/account/AccountScreenKt;",
    name = "AccountScreenUI",
    returnType = "V",
    parameters = listOf("Lio/elevenlabs/readerapp/ui/screens/authenticated/account/AccountState;", "Lkv3;", "Lio/elevenlabs/readerapp/ui/screens/authenticated/account/AccountNavigator;", "Lds1;", "I")
)

/** Normal-generation WebSocket callback: raw JSON message, before app decoding. */
internal object TextStreamWebSocketOnMessageFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/TextStreamServiceImpl\$streamAttempt\$webSocket\$1;",
    name = "onMessage",
    returnType = "V",
    parameters = listOf("Lokhttp3/WebSocket;", "Ljava/lang/String;")
)

/** Typed audio event emitted by the normal generation stream decoder. */
internal object EnrichedAudioChunkGetAudioFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/model/response/EnrichedAudioChunk;",
    name = "getAudio",
    returnType = "Ljava/lang/String;",
    parameters = listOf()
)
internal object EnrichedAudioChunkIsFinalFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/model/response/EnrichedAudioChunk;",
    name = "isFinal",
    returnType = "Z",
    parameters = listOf()
)
internal object EnrichedAudioChunkGetAlignmentFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/model/response/EnrichedAudioChunk;",
    name = "getAlignment",
    returnType = "Lio/elevenlabs/data/model/response/Alignment;",
    parameters = listOf()
)
internal object AlignmentGetCharsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/model/response/Alignment;",
    name = "getChars",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)
internal object AlignmentGetCharStartTimesMsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/model/response/Alignment;",
    name = "getCharStartTimesMs",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)
internal object AlignmentGetCharDurationsMsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/model/response/Alignment;",
    name = "getCharDurationsMs",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)

/** Public Flow-producing entry point for ordinary chapter text/audio generation. */
internal object TextStreamServiceStreamTextFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/TextStreamServiceImpl;",
    name = "streamText",
    returnType = "Lvk3;",
    parameters = listOf(
        "Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/String;",
        "Ljava/lang/String;", "F", "Ljava/lang/String;", "Ljava/lang/String;",
        "Ljava/lang/String;", "Z"
    )
)

/** Coroutine implementation of the actual WebSocket generation attempt. */
internal object TextStreamServiceStreamAttemptFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/TextStreamServiceImpl;",
    name = "streamAttempt",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "Lvy7;", "Ljava/lang/String;", "Ljava/util/List;", "Ljava/lang/String;",
        "Ljava/lang/String;", "Ljava/util/List;", "Ljava/lang/String;",
        "Lio/elevenlabs/data/services/TextStreamServiceImpl\$PageProgress;", "Ljz1;"
    )
)

/** Audio event created by the normal WebSocket decoder after Base64 decoding. */
internal object TextStreamEventAudioConstructorFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/services/TextStreamEvent\$Audio;",
    name = "<init>",
    returnType = "V",
    parameters = listOf("[B", "Ljava/lang/String;", "Z")
)

/** Response identity fields read by the normal WebSocket decoder. */
internal object StreamTextResponseGetReadIdFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/StreamTextResponse;",
    name = "getReadId",
    returnType = "Ljava/lang/String;",
    parameters = listOf()
)
internal object StreamTextResponseGetStreamIdFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/StreamTextResponse;",
    name = "getStreamId",
    returnType = "Ljava/lang/String;",
    parameters = listOf()
)
internal object StreamTextResponseGetMessageFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/StreamTextResponse;",
    name = "getMessage",
    returnType = "Ljava/lang/String;",
    parameters = listOf()
)

/** Per-message alignment DTO decoded alongside audio. */
internal object StreamTextAlignmentDtoGetCharsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/StreamTextAlignmentDto;",
    name = "getChars",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)
internal object StreamTextAlignmentDtoGetCharStartTimesMsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/StreamTextAlignmentDto;",
    name = "getCharStartTimesMs",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)
internal object StreamTextAlignmentDtoGetCharDurationsMsFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/StreamTextAlignmentDto;",
    name = "getCharDurationsMs",
    returnType = "Ljava/util/List;",
    parameters = listOf()
)

/** ReadAloudSession page-flow collector: receives decoded Audio and Alignment events. */
internal object ReadAloudSessionPageEventEmitFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/usecase/ReadAloudSession\$streamPage\$2;",
    name = "emit",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "Lio/elevenlabs/domain/services/TextStreamEvent;",
        "Ljz1;"
    )
)

/** Page generation entry; the first parameter is the page index. */
internal object ReadAloudSessionStreamPageFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/domain/usecase/ReadAloudSession;",
    name = "streamPage",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "I", "Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/String;",
        "Ljava/lang/String;", "Ljz1;"
    )
)

/** The app's document reader provides a chapter model and page list to adoptRead. */
internal object DocumentReadAloudViewModelAdoptReadFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/readaloud/DocumentReadAloudViewModel;",
    name = "adoptRead",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "Lio/elevenlabs/readerapp/ui/screens/authenticated/readaloud/ChapterContent;",
        "Ljava/util/List;", "I", "Ljava/lang/String;", "Ljava/lang/String;",
        "Ljava/lang/String;", "I", "Z", "Ljz1;"
    )
)
