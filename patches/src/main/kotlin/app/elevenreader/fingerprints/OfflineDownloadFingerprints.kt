package app.elevenreader.fingerprints

import app.morphe.patcher.Fingerprint

/**
 * Signature-anchored matches derived from the ElevenReader 1.7.42 JADX extraction.
 *
 * These are candidate DEX method anchors, not yet validated against the APK's
 * Smali/register layout. A patch must still validate the matching methods and
 * instruction structure before injecting code.
 */
internal object DownloadActionHelperAddHandlersFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/library/DownloadActionHelper;",
    name = "addHandlers",
    returnType = "V",
    parameters = listOf(
        "Lio/elevenlabs/ui/components/ActionSpecBuilder\$HandlerScope;",
        "Lkv3;"
    )
)

internal object DownloadReadUseCaseStartAllChaptersFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/usecase/DownloadReadUseCaseImpl;",
    name = "startAllChapters",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "J",
        "Z",
        "Ljz1;"
    )
)

internal object OfflineReadsServiceDownloadAllChaptersFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/services/OfflineReadsServiceImpl;",
    name = "downloadAllChapters",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "J",
        "Z",
        "Ljz1;"
    )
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
    parameters = listOf(
        "J",
        "Lio/elevenlabs/domain/model/VoiceExpressiveness;",
        "Ljz1;"
    )
)


internal object PlayerActionsDownloadTileFingerprint : Fingerprint(
    // Verified directly from classes6.dex in the supplied 1.7.42 APKM.
    // Static method: (Lxo8; ReadMeta; BottomSheetControl; Lyv3; Composer; int) -> void.
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/elements/echo/menu/PlayerActionsSheetKt;",
    name = "DownloadTile",
    returnType = "V",
    parameters = listOf(
        "Lxo8;",
        "Lio/elevenlabs/domain/model/ReadMeta;",
        "Lio/elevenlabs/ui/components/scaffolds/BottomSheetControl;",
        "Lyv3;",
        "Lds1;",
        "I"
    )
)

internal object PlayerActionsDownloadTileClickFingerprint : Fingerprint(
    // Exact method descriptor verified from classes6.dex in the supplied 1.7.42 APKM.
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/elements/echo/menu/PlayerActionsSheetKt;",
    name = "DownloadTile\$lambda\$0\$0",
    returnType = "Lvta;",
    parameters = listOf(
        "Lyv3;",
        "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/DownloadAction;"
    )
)


internal object ComponentActivityOnResumeFingerprint : Fingerprint(
    definingClass = "Landroidx/activity/ComponentActivity;",
    name = "onResume",
    returnType = "V",
    parameters = listOf()
)


/** Account/settings page composable in ElevenReader 1.7.42. */
internal object AccountScreenUiFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/account/AccountScreenKt;",
    name = "AccountScreenUI",
    returnType = "V",
    parameters = listOf(
        "Lio/elevenlabs/readerapp/ui/screens/authenticated/account/AccountState;",
        "Lkv3;",
        "Lio/elevenlabs/readerapp/ui/screens/authenticated/account/AccountNavigator;",
        "Lds1;",
        "I"
    )
)
