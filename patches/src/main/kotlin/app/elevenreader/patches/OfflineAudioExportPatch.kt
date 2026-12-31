package app.elevenreader.patches

import app.elevenreader.fingerprints.COMPATIBILITY_ELEVEN_READER
import app.elevenreader.fingerprints.PlayerActionsDownloadTileClickFingerprint
import app.elevenreader.fingerprints.PlayerActionsDownloadTileFingerprint
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch
import app.morphe.patches.all.misc.extension.sharedExtensionPatch
import org.jf.dexlib2.AccessFlags
import org.jf.dexlib2.Opcode

private const val EXPORT_BRIDGE =
    "Lapp/elevenreader/extension/OfflineAudioExportBridge;"

private const val CRASH_LOGGER =
    "Lapp/elevenreader/extension/CrashLogProvider;"

private object ElevenReaderApplicationAttachBaseContextFingerprint : Fingerprint(
    custom = { method, classDef ->
        method.name == "attachBaseContext" &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == "Landroid/content/Context;" &&
            method.returnType == "V" &&
            classDef.type == "Lcom/pairip/application/Application;"
    },
)

/**
 * The generic Morphe Utils.setContext() lifecycle hook crashes this target.
 * Instead, capture the real MainActivity instance at the end of its own onCreate.
 */
private object ElevenReaderMainActivityOnCreateFingerprint : Fingerprint(
    custom = { method, classDef ->
        method.name == "onCreate" &&
            method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == "Landroid/os/Bundle;" &&
            method.returnType == "V" &&
            classDef.type == "Lio/elevenlabs/readerapp/MainActivity;"
    },
)

private val elevenReaderExtensionPatch = sharedExtensionPatch("extension")

val offlineAudioExportPatch = patch(
    name = "Export offline audiobook",
    description = "Adds resumable whole-book export for audio already downloaded by ElevenReader."
) {
    compatibleWith(COMPATIBILITY_ELEVEN_READER)
    dependsOn(elevenReaderExtensionPatch)

    execute {
        // Startup diagnostics only; original licensing and integrity checks remain unchanged.
        ElevenReaderApplicationAttachBaseContextFingerprint.method.addInstructions(
            0,
            """
                invoke-static { p1 }, $CRASH_LOGGER->initialize(Landroid/content/Context;)V
                invoke-static { p1 }, $CRASH_LOGGER->beforePairIpLicense(Landroid/content/Context;)V
            """
        )
        ElevenReaderApplicationAttachBaseContextFingerprint.method.addInstructions(
            2,
            """
                invoke-static { p1 }, $CRASH_LOGGER->afterPairIpLicense(Landroid/content/Context;)V
            """
        )

        // Target-specific Activity handoff; deliberately avoids Utils.setContext().
        val activityMethod = ElevenReaderMainActivityOnCreateFingerprint.method
        val activityInstructions = activityMethod.implementation!!.instructions
        val returnIndices = activityInstructions.indices.filter {
            activityInstructions[it].opcode == Opcode.RETURN_VOID
        }
        require(returnIndices.isNotEmpty()) {
            "MainActivity.onCreate has no RETURN_VOID instruction; refusing unsafe Activity injection."
        }
        returnIndices.asReversed().forEach { index ->
            activityMethod.addInstructions(
                index,
                """
                    invoke-static { p0 }, $EXPORT_BRIDGE->setActivity(Landroid/app/Activity;)V
                """
            )
        }

        // Confirm the expected Compose parameters before restoring the player hooks.
        val tileMethod = PlayerActionsDownloadTileFingerprint.method
        require((tileMethod.accessFlags and AccessFlags.STATIC.value) != 0) {
            "DownloadTile is no longer a static Compose function."
        }
        require(tileMethod.parameterTypes.size >= 2 &&
            (tileMethod.parameterTypes[1].startsWith("L") || tileMethod.parameterTypes[1].startsWith("["))) {
            "DownloadTile's second parameter is not an object reference; refusing unsafe ReadMeta hook."
        }
        tileMethod.addInstructions(
            0,
            """
                invoke-static { p1 }, $EXPORT_BRIDGE->setCurrentReadMeta(Ljava/lang/Object;)V
            """
        )

        val clickMethod = PlayerActionsDownloadTileClickFingerprint.method
        require((clickMethod.accessFlags and AccessFlags.STATIC.value) != 0) {
            "DownloadTile click handler is no longer static."
        }
        require(clickMethod.parameterTypes.size >= 2 &&
            (clickMethod.parameterTypes[0].startsWith("L") || clickMethod.parameterTypes[0].startsWith("[")) &&
            (clickMethod.parameterTypes[1].startsWith("L") || clickMethod.parameterTypes[1].startsWith("["))) {
            "DownloadTile click handler parameters changed; refusing unsafe callback injection."
        }
        require(clickMethod.returnType == "Ldefpackage/vta;" ||
            clickMethod.returnType == "Ljava/lang/Object;") {
            "DownloadTile click handler return type changed; refusing unsafe callback injection."
        }
        val castUnit = if (clickMethod.returnType == "Ldefpackage/vta;") {
            "check-cast p0, Ldefpackage/vta;"
        } else {
            ""
        }
        clickMethod.addInstructions(
            0,
            """
                invoke-static { p0, p1 }, $EXPORT_BRIDGE->dispatchDownloadAction(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
                move-result-object p0
                $castUnit
                return-object p0
            """
        )
    }
}
