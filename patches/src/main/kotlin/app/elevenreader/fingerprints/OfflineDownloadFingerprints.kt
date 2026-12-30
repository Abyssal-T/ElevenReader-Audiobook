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
        "Ldefpackage/kv3;"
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
        "Ldefpackage/jz1;"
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
        "Ldefpackage/jz1;"
    )
)

internal object OfflineReadsDownloadWorkerDoWorkFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/worker/OfflineReadsDownloadWorker;",
    name = "doWork",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("Ldefpackage/jz1;")
)

internal object OfflineReadsDownloaderDoWorkFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/worker/OfflineReadsDownloader;",
    name = "doWork",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "J",
        "Lio/elevenlabs/domain/model/VoiceExpressiveness;",
        "Ldefpackage/jz1;"
    )
)


internal object PlayerActionsDownloadTileFingerprint : Fingerprint(
    // JADX 1.7.42 identifies this private Compose helper by its exact owner
    // and method name. Its generated Compose parameter descriptors are not
    // stable across compiler/decompiler representations, so don't overconstrain
    // the match with the reconstructed Java parameter list.
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/elements/echo/menu/PlayerActionsSheetKt;",
    name = "DownloadTile"
)

internal object PlayerActionsDownloadTileClickFingerprint : Fingerprint(
    // Keep the owner and compiler-generated helper name as the stable anchor.
    // The reconstructed parameter and return descriptors are not reliable
    // across Kotlin Compose/Dex compiler representations.
    definingClass = "Lio/elevenlabs/readerapp/ui/screens/authenticated/player/elements/echo/menu/PlayerActionsSheetKt;",
    name = "DownloadTile\$lambda\$0\$0"
)


internal object ComponentActivityOnResumeFingerprint : Fingerprint(
    definingClass = "Landroidx/activity/ComponentActivity;",
    name = "onResume",
    returnType = "V",
    parameters = listOf()
)
