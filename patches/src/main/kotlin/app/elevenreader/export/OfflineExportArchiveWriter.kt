package app.elevenreader.export

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Streams a completed book into a Zip64-compatible archive for the M4B assembler.
 * Audio is already compressed, so DEFLATE level 0 avoids spending hours recompressing it.
 * No chapter audio is loaded into memory.
 */
class OfflineExportArchiveWriter(
    private val collector: OfflineChapterAudioCollector
) {
    fun write(
        exportDirectory: File,
        outputArchive: File,
        totalChapters: Int,
        coverImage: File? = null
    ): File {
        require(totalChapters > 0) { "The book has no chapters." }
        require(exportDirectory.isDirectory) { "The export directory is missing." }
        require(coverImage == null || coverImage.isFile) { "The cover image is missing." }

        val manifest = File(exportDirectory, "export-manifest.properties")
        check(manifest.isFile) { "The export checkpoint manifest is missing." }
        val completed = collector.verifyManifest(exportDirectory)
            .sortedBy { it.chapterIndex }
        check(completed.size == totalChapters) {
            "The export is incomplete: ${completed.size} of $totalChapters chapters are verified."
        }
        check(completed.map { it.chapterIndex } == (0 until totalChapters).toList()) {
            "The export chapter sequence is incomplete or out of order."
        }
        check(completed.map { it.output.name }.distinct().size == completed.size) {
            "The export contains duplicate chapter filenames."
        }

        val parent = outputArchive.absoluteFile.parentFile
        check(parent != null && (parent.isDirectory || parent.mkdirs())) {
            "Could not create the archive output directory."
        }
        val temporary = File(parent, outputArchive.name + ".partial")
        if (temporary.exists()) check(temporary.delete()) { "Could not clear the previous partial archive." }

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(temporary), 1024 * 1024)).use { zip ->
                zip.setLevel(0)
                addFile(zip, manifest, "export-manifest.properties", null)
                for (chapter in completed) {
                    addFile(zip, chapter.output, chapter.output.name, chapter.sha256)
                }
                if (coverImage != null) {
                    val extension = coverImage.extension.lowercase(Locale.ROOT)
                    val name = if (extension in setOf("jpg", "jpeg", "png")) "cover.$extension" else "cover.jpg"
                    addFile(zip, coverImage, name, null)
                }
                zip.finish()
            }
            check(temporary.length() > 0L) { "The export archive is empty." }
            try {
                Files.move(
                    temporary.toPath(),
                    outputArchive.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), outputArchive.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return outputArchive
        } catch (failure: Throwable) {
            temporary.delete()
            throw failure
        }
    }

    private fun addFile(zip: ZipOutputStream, source: File, entryName: String, expectedSha256: String?) {
        require(entryName.isNotBlank() && !entryName.contains('/') && !entryName.contains('\\')) {
            "Unsafe archive entry name."
        }
        val entry = ZipEntry(entryName)
        entry.method = ZipEntry.DEFLATED
        zip.putNextEntry(entry)
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(source), 1024 * 1024).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                zip.write(buffer, 0, count)
                if (expectedSha256 != null) digest.update(buffer, 0, count)
            }
        }
        zip.closeEntry()
        if (expectedSha256 != null) {
            val actual = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            check(actual.equals(expectedSha256, ignoreCase = true)) {
                "Chapter file changed while the export archive was being written: ${source.name}"
            }
        }
    }
}
