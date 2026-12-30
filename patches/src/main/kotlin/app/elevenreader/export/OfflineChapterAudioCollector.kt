package app.elevenreader.export

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.Properties

/**
 * Reads only files already written by ElevenReader's offline downloader.
 * The caller supplies the app-private files directory and existing READY/DRM state.
 */
class OfflineChapterAudioCollector(private val filesDir: File) {
    data class Chapter(
        val index: Int,
        val title: String,
        val fileNumber: String,
        val startingCharOffset: Long,
        val charCount: Long,
        val offlineReady: Boolean,
        val drmProtected: Boolean = false
    )
    data class Result(val chapterIndex: Int, val chapterTitle: String, val output: File, val bytes: Long, val chunkCount: Int, val sha256: String)

    private val root get() = File(filesDir, "audiodata-v1")

    @Synchronized
    fun exportChapter(readId: String, voiceId: String, chapter: Chapter, destination: File): Result {
        requireSafeSegment(readId, "readId")
        requireSafeSegment(voiceId, "voiceId")
        require(chapter.index >= 0)
        check(chapter.offlineReady) { "Chapter ${chapter.index + 1} is not READY in ElevenReader." }
        check(!chapter.drmProtected) { "DRM-protected chapters cannot be exported." }
        require(chapter.startingCharOffset >= 0L && chapter.charCount > 0L) { "Invalid chapter character range." }

        val cache = File(File(root, readId), voiceId)
        check(cache.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) { "Invalid offline cache path." }
        check(cache.isDirectory) { "ElevenReader offline audio directory is missing." }
        val chapterEnd = Math.addExact(chapter.startingCharOffset, chapter.charCount)
        val chunks = cache.listFiles()?.mapNotNull { file ->
            if (!file.name.endsWith("_chunk.json")) return@mapNotNull null
            file.name.removeSuffix("_chunk.json").toLongOrNull()
                ?.takeIf { it >= chapter.startingCharOffset && it < chapterEnd }
                ?.let { it to file }
        }?.sortedBy { it.first } ?: emptyList()
        check(chunks.isNotEmpty()) { "No offline audio chunks were found for this chapter range." }
        check(chunks.first().first == chapter.startingCharOffset) {
            "Chapter begins inside an existing audio chunk. Exact alignment trimming is required; refusing a potentially misaligned export."
        }

        val finalFile = File(destination, chapterFileName(chapter.index, chapter.title))
        val checkpoint = verifyManifest(destination, readId, voiceId).firstOrNull { it.chapterIndex == chapter.index }
        if (checkpoint != null && checkpoint.output.name == finalFile.name) return checkpoint
        if (!destination.exists()) check(destination.mkdirs()) { "Could not create export directory." }
        if (finalFile.exists()) check(finalFile.delete()) { "Could not replace unverified chapter output." }
        val temp = File(destination, finalFile.name + ".partial")
        if (temp.exists()) check(temp.delete()) { "Could not clear stale partial chapter." }

        var finalSeen = false
        var written = 0
        try {
            BufferedOutputStream(FileOutputStream(temp)).use { output ->
                for ((_, file) in chunks) {
                    val json = file.readText(Charsets.UTF_8)
                    val payload = AUDIO_FIELD.find(json)?.groupValues?.get(1).orEmpty()
                    if (payload.isBlank()) continue
                    val bytes = Base64.getMimeDecoder().decode(payload)
                    require(isPlausibleMp3(bytes)) { "Chunk ${file.name} is not a recognizable MP3 payload." }
                    output.write(bytes)
                    written++
                    if (FINAL_FIELD.containsMatchIn(json)) finalSeen = true
                }
            }
            check(written > 0) { "Chapter contains no audio payloads." }
            check(finalSeen) { "Final audio chunk is missing; chapter may be incomplete." }
            check(temp.length() > 0L)
            try {
                Files.move(temp.toPath(), finalFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), finalFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return Result(chapter.index, chapter.title, finalFile, finalFile.length(), written, sha256(finalFile))
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    /** Prevent a resumed job from silently mixing books or changing its selected voice. */
    fun requireManifestIdentity(destination: File, readId: String, voiceId: String, totalChapters: Int? = null) {
        val file = File(destination, "export-manifest.properties")
        if (!file.exists()) return
        check(file.isFile) { "Export manifest path is not a regular file." }
        val properties = Properties()
        file.inputStream().use(properties::load)
        check(properties.getProperty("schema") == "2") { "Export manifest schema is missing or unsupported." }
        val savedReadId = properties.getProperty("readId")
            ?: error("Export manifest is missing its book identity.")
        val savedVoiceId = properties.getProperty("voiceId")
            ?: error("Export manifest is missing its voice identity.")
        check(savedReadId == readId && savedVoiceId == voiceId) {
            "This export folder is already assigned to a different book or voice. Use a new export folder to start another voice."
        }
        if (totalChapters != null) {
            val savedTotal = properties.getProperty("totalChapters")?.toIntOrNull()
            check(savedTotal == totalChapters) {
                "This export folder belongs to a book with a different chapter count. Use a new export folder."
            }
        }
    }

    /** Atomic Properties checkpoint, merged with previously verified chapters. */
    fun writeManifest(destination: File, bookTitle: String, readId: String, voiceId: String, results: List<Result>, totalChapters: Int) {
        require(totalChapters in 1..100_000) { "Invalid chapter count." }
        require(destination.isDirectory || destination.mkdirs()) { "Could not create export directory." }
        requireManifestIdentity(destination, readId, voiceId, totalChapters)
        val allResults = verifyManifest(destination, readId, voiceId) + results
        require(allResults.all { it.chapterIndex in 0 until totalChapters }) {
            "Export checkpoint contains a chapter outside the current book."
        }
        require(allResults.map { it.chapterIndex }.distinct().size == allResults.size) {
            "Export checkpoint contains duplicate chapter indices."
        }
        val merged = allResults.sortedBy { it.chapterIndex }
        val properties = Properties().apply {
            setProperty("schema", "2")
            setProperty("bookTitle", encode(bookTitle))
            setProperty("readId", readId)
            setProperty("voiceId", voiceId)
            setProperty("totalChapters", totalChapters.toString())
            setProperty("completedCount", merged.size.toString())
            merged.forEachIndexed { index, result ->
                setProperty("completed.$index", listOf(
                    result.chapterIndex.toString(), result.output.name, result.bytes.toString(),
                    result.chunkCount.toString(), result.sha256, encode(result.chapterTitle)
                ).joinToString("|"))
            }
        }
        val target = File(destination, "export-manifest.properties")
        val temp = File(destination, target.name + ".tmp")
        FileOutputStream(temp).use { properties.store(it, "ElevenReader audiobook export checkpoint"); it.fd.sync() }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun verifyManifest(destination: File, readId: String? = null, voiceId: String? = null): List<Result> {
        val file = File(destination, "export-manifest.properties")
        if (!file.isFile) return emptyList()
        val properties = Properties()
        file.inputStream().use(properties::load)
        if (readId != null && properties.getProperty("readId") != readId) return emptyList()
        if (voiceId != null && properties.getProperty("voiceId") != voiceId) return emptyList()
        val count = properties.getProperty("completedCount")?.toIntOrNull() ?: return emptyList()
        val totalChapters = properties.getProperty("totalChapters")?.toIntOrNull() ?: return emptyList()
        if (count < 0 || count > 100_000 || totalChapters <= 0 || totalChapters > 100_000 || count > totalChapters) {
            return emptyList()
        }
        val results = ArrayList<Result>(count)
        val seenIndices = HashSet<Int>()
        val destinationRoot = destination.canonicalFile.toPath()
        for (index in 0 until count) {
            val fields = properties.getProperty("completed.$index")?.split('|') ?: continue
            if (fields.size != 6) continue
            val chapterIndex = fields[0].toIntOrNull() ?: continue
            if (chapterIndex !in 0 until totalChapters || !seenIndices.add(chapterIndex)) continue
            val name = fields[1]
            try {
                requireSafeSegment(name, "manifest filename")
            } catch (_: IllegalArgumentException) {
                continue
            }
            val bytes = fields[2].toLongOrNull() ?: continue
            val chunks = fields[3].toIntOrNull() ?: continue
            val expectedHash = fields[4].lowercase(Locale.ROOT)
            if (bytes <= 0L || chunks <= 0 || !expectedHash.matches(Regex("[0-9a-f]{64}"))) continue
            val title = try { String(Base64.getDecoder().decode(fields[5]), StandardCharsets.UTF_8) } catch (_: IllegalArgumentException) { continue }
            val audio = File(destination, name)
            if (!audio.isFile || !audio.canonicalFile.toPath().startsWith(destinationRoot) || audio.length() != bytes) continue
            val actualHash = sha256(audio)
            if (actualHash == expectedHash) results += Result(chapterIndex, title, audio, bytes, chunks, actualHash)
        }
        return results.sortedBy { it.chapterIndex }
    }

    private fun encode(value: String) = Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun isPlausibleMp3(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        if (bytes[0] == 73.toByte() && bytes[1] == 68.toByte() && bytes[2] == 51.toByte()) return true
        val a = bytes[0].toInt() and 0xff
        val b = bytes[1].toInt() and 0xff
        return a == 0xff && (b and 0xe0) == 0xe0
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun chapterFileName(index: Int, title: String): String {
        val safe = title.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(64).ifBlank { "chapter" }
        return "%04d-%s.mp3".format(Locale.ROOT, index + 1, safe)
    }

    private fun requireSafeSegment(value: String, label: String) {
        require(value.isNotBlank() && value != "." && value != ".." &&
            value.none { it == '/' || it == '\\' || it.code < 0x20 }) { "Invalid $label." }
    }

    private companion object {
        val AUDIO_FIELD = Regex("\\\"audio\\\"\\s*:\\s*\\\"([A-Za-z0-9+/=\\r\\n]+)\\\"")
        val FINAL_FIELD = Regex("\\\"isFinal\\\"\\s*:\\s*true")
    }
}
