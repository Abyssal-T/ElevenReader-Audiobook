package app.elevenreader.patches

import app.elevenreader.fingerprints.COMPATIBILITY_ELEVEN_READER
import app.elevenreader.fingerprints.ComponentActivityOnResumeFingerprint
import app.elevenreader.fingerprints.PlayerActionsDownloadTileClickFingerprint
import app.elevenreader.fingerprints.PlayerActionsDownloadTileFingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patches.all.misc.extension.activityOnCreateExtensionHook
import app.morphe.patches.all.misc.extension.sharedExtensionPatch

private const val EXPORT_BRIDGE =
    "Lapp/elevenreader/extension/OfflineAudioExportBridge;"

private val elevenReaderExtensionPatch = sharedExtensionPatch(
    "extension",
    activityOnCreateExtensionHook("Lio/elevenlabs/readerapp/MainActivity;")
)

/**
 * Reuses ElevenReader's own offline download state and audio cache.
 *
 * The existing Downloaded tile becomes an Export / Remove / Cancel choice.
 * Ordinary Download, Retry, and Cancel actions continue through their original
 * callback. The patch does not initiate downloads or alter account eligibility.
 */
val offlineAudioExportPatch = patch(
    name = "Export offline audiobook",
    description = "Exports chapter audio already downloaded by ElevenReader as a resumable audiobook archive."
) {
    compatibleWith(COMPATIBILITY_ELEVEN_READER)
    dependsOn(elevenReaderExtensionPatch)

    execute {
        PlayerActionsDownloadTileFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p1 }, $EXPORT_BRIDGE->setCurrentReadMeta(Ljava/lang/Object;)V
            """
        )

        // Route every click through the bridge. It forwards ordinary actions to
        // the app's original callback and intercepts only REMOVE_DOWNLOAD.
        PlayerActionsDownloadTileClickFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p0, p1 }, $EXPORT_BRIDGE->dispatchDownloadAction(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object p0
                check-cast p0, Ldefpackage/vta;
                return-object p0
            """
        )

        // Re-check persisted download-and-export requests whenever the app returns
        // to the foreground, including after Android kills and recreates the process.
        ComponentActivityOnResumeFingerprint.method.addInstructions(
            0,
            """
                invoke-static { }, $EXPORT_BRIDGE->onActivityResumed()V
            """
        )
    }
}
