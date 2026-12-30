package app.abyssalt.elevenreader

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.patch

private const val EXPORT_HOOK = "Lapp/abyssalt/elevenreader/extension/BulkExportHook;"

private object OfflineStreamWriteFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/worker/OfflineReadsDownloader;",
    name = "processStreamResponseToDisk",
    returnType = "Ljava/lang/Object;",
    parameters = listOf(
        "J",
        "Ljava/lang/String;",
        "Ljava/lang/String;",
        "I",
        "J",
        "J",
        "Lokhttp3/ResponseBody;",
        "L",
    ),
)

private object OfflineChapterReadyFingerprint : Fingerprint(
    definingClass = "Lio/elevenlabs/data/worker/OfflineReadsDownloader;",
    name = "markChapterReady",
    returnType = "Ljava/lang/Object;",
    parameters = listOf("J", "I", "L"),
)

@Suppress("unused")
val elevenReaderBootstrapPatch = patch(
    name = "ElevenReader audiobook export (experimental)",
    description = "Mirrors completed offline narration chunks and chapter alignment metadata into durable app storage.",
    default = false,
) {
    compatibleWith(Constants.ELEVENREADER_COMPATIBILITY)
    extendWith("extensions/extension.mpe")

    execute {
        // Per-chapter stream: p3=readId, p4=voiceId, p5=chapter index,
        // p6/p7=starting character offset, p8/p9=chapter character count.
        OfflineStreamWriteFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p0, p3, p4, p5, p6, p7, p8, p9}, $EXPORT_HOOK->onChapterStreamStarted(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;IJJ)V
            """.trimIndent(),
        )

        // Called by ElevenReader after a chapter's chunk stream has been written.
        OfflineChapterReadyFingerprint.method.addInstructions(
            0,
            """
                invoke-static {p0, p1, p2, p3}, $EXPORT_HOOK->onChapterReady(Ljava/lang/Object;JI)V
            """.trimIndent(),
        )
    }
}
