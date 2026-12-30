package app.elevenreader.export

import java.io.File
import java.util.concurrent.CancellationException

/**
 * Whole-book, one-voice coordinator. The patch adapter must invoke
 * ElevenReader's existing DownloadReadUseCase/OfflineReadsService path.
 * This class contains no network client or endpoint knowledge.
 */
class BookExportCoordinator(private val collector: OfflineChapterAudioCollector) {
    data class Chapter(
        val index: Int,
        val title: String,
        val fileNumber: String,
        val startingCharOffset: Long,
        val charCount: Long,
        val drmProtected: Boolean
    )
    data class Progress(val completed: Int, val total: Int, val currentChapter: Int?, val failed: Int, val skipped: Int)
    data class Summary(val completed: Int, val total: Int, val skipped: Int, val failedChapterIndices: List<Int>, val outputDirectory: File)

    /** Build the transferable archive only after every chapter has been verified. */
    fun createArchive(outputDirectory: File, archiveFile: File, totalChapters: Int, coverImage: File? = null): File =
        OfflineExportArchiveWriter(collector).write(outputDirectory, archiveFile, totalChapters, coverImage)

    /**
     * Serial processing avoids competing with ElevenReader's worker, quota
     * handling, and storage lock. Each successful chapter is checkpointed.
     */
    suspend fun export(
        bookTitle: String,
        readId: String,
        voiceId: String,
        chapters: List<Chapter>,
        outputDirectory: File,
        ensureOfflineChapter: suspend (chapter: Chapter, voiceId: String) -> Boolean,
        onProgress: (Progress) -> Unit = {}
    ): Summary {
        require(readId.isNotBlank() && voiceId.isNotBlank())
        require(chapters.isNotEmpty())
        require(chapters.map { it.index }.distinct().size == chapters.size) { "Chapter indices must be unique." }
        require(chapters.all { it.index >= 0 && it.startingCharOffset >= 0L && it.charCount > 0L })
        val ordered = chapters.sortedBy { it.index }
        require(ordered.map { it.index } == ordered.indices.toList()) {
            "The supplied chapter list must be complete and indexed from zero."
        }
        collector.requireManifestIdentity(outputDirectory, readId, voiceId, chapters.size)
        if (!outputDirectory.exists()) check(outputDirectory.mkdirs())

        val requestedIndices = ordered.map { it.index }.toSet()
        val completed = collector.verifyManifest(outputDirectory, readId, voiceId)
            .filter { it.chapterIndex in requestedIndices }.associateBy { it.chapterIndex }.toMutableMap()
        val failed = ArrayList<Int>()
        var skipped = 0

        for (chapter in ordered) {
            if (completed.containsKey(chapter.index)) {
                skipped++
                onProgress(Progress(completed.size, ordered.size, null, failed.size, skipped))
                continue
            }
            onProgress(Progress(completed.size, ordered.size, chapter.index, failed.size, skipped))
            try {
                check(!chapter.drmProtected) { "Chapter ${chapter.index + 1} is DRM-protected." }
                check(ensureOfflineChapter(chapter, voiceId)) {
                    "ElevenReader did not report chapter ${chapter.index + 1} as downloaded."
                }
                val result = collector.exportChapter(
                    readId,
                    voiceId,
                    OfflineChapterAudioCollector.Chapter(
                        chapter.index, chapter.title, chapter.fileNumber,
                        chapter.startingCharOffset, chapter.charCount,
                        offlineReady = true, drmProtected = chapter.drmProtected
                    ),
                    outputDirectory
                )
                completed[chapter.index] = result
                collector.writeManifest(outputDirectory, bookTitle, readId, voiceId, completed.values.toList(), ordered.size)
                onProgress(Progress(completed.size, ordered.size, chapter.index, failed.size, skipped))
            } catch (t: Exception) {
                if (t is CancellationException) throw t
                failed += chapter.index
                onProgress(Progress(completed.size, ordered.size, chapter.index, failed.size, skipped))
                // Isolate the failure; successful chapters remain checkpointed.
            }
        }
        return Summary(completed.size, ordered.size, skipped, failed, outputDirectory)
    }
}
