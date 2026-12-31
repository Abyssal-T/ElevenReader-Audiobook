package app.elevenreader.patches

import app.elevenreader.fingerprints.COMPATIBILITY_ELEVEN_READER
import app.elevenreader.fingerprints.PlayerActionsDownloadTileClickFingerprint
import app.elevenreader.fingerprints.PlayerActionsDownloadTileFingerprint
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patches.all.misc.extension.activityOnCreateExtensionHook
import app.morphe.patches.all.misc.extension.sharedExtensionPatch

private const val EXPORT_BRIDGE =
    "Lapp/elevenreader/extension/OfflineAudioExportBridge;"

private const val CRASH_LOGGER =
    "Lapp/elevenreader/extension/CrashLogProvider;"

/**
 * ElevenReader 1.7.42 declares PairIP's Application subclass in its manifest.
 * attachBaseContext runs before PairIP licensing and ReaderApp.onCreate, making
 * this the earliest app-owned hook for capturing startup failures.
 */
private object ElevenReaderApplicationAttachBaseContextFingerprint : Fingerprint(
    custom = { method, classDef ->
        method.name == "attachBaseContext" &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == "Landroid/content/Context;" &&
            method.returnType == "V" &&
            classDef == "Lcom/pairip/application/Application;"
    },
)

private val elevenReaderExtensionPatch = sharedExtensionPatch(
    "extension",
    activityOnCreateExtensionHook("Lio/elevenlabs/readerapp/MainActivity;")
)

val offlineAudioExportPatch = patch(
    name = "Export offline audiobook",
    description = "Exports chapter audio already downloaded by ElevenReader as a resumable audiobook archive."
) {
    compatibleWith(COMPATIBILITY_ELEVEN_READER)
    dependsOn(elevenReaderExtensionPatch)

    execute {
        // Initialize diagnostics before PairIP's license check and ReaderApp startup.
        ElevenReaderApplicationAttachBaseContextFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p1 }, $CRASH_LOGGER->initialize(Landroid/content/Context;)V
            """
        )

        PlayerActionsDownloadTileFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p1 }, $EXPORT_BRIDGE->setCurrentReadMeta(Ljava/lang/Object;)V
            """
        )

        PlayerActionsDownloadTileClickFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0, p1 }, $EXPORT_BRIDGE->dispatchDownloadAction(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object p0
                check-cast p0, Ldefpackage/vta;
                return-object p0
            """
        )
    }
}
