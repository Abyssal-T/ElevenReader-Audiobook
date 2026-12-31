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
 * MainActivity is the earliest reliable app-owned startup hook available here.
 * Do not depend on a provider declaration: rootless Morphe installs preserve
 * the original app manifest, so extension provider entries are not installed.
 */
private object MainActivityOnCreateFingerprint : Fingerprint(
    custom = { method, classDef ->
        method.name == "onCreate" && classDef.endsWith("/MainActivity;")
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
        // Initialize diagnostics from app bytecode rather than a manifest
        // ContentProvider, which rootless Morphe patching cannot register.
        MainActivityOnCreateFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0 }, $CRASH_LOGGER->initialize(Landroid/content/Context;)V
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
