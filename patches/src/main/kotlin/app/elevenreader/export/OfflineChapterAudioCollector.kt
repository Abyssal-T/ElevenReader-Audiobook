package app.elevenreader.export

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale

/**
 * Reads only audio files already written by ElevenReader's offline downloader.
 * The caller must supply the existing offline READY and DRM state.
 */
class OfflineChapterAudioCollector(private val context: Context) {
    data class Chapter(
        val index: Int,
        val title: String,
        val fileNumber: String,
        val startingCharOffset: Long,
        val charCount: Long,
        val offlineReady: Boolean,
        val drmProtected: Boolean = false
    )
    data class Result(val chapterIndex: Int, val output: File, val bytes: Long, val chunkCount: Int, val sha256: String)

    private val root get() = File(context.filesDir, "audiodata-v1")

    @Synchronized
    fun exportChapter(readId: String, voiceId: String, chapter: Chapter, destination: File): Result {
        requireSafeSegment(readId, "readId")
        requireSafeSegment(voiceId, "voiceId")
        require(chapter.index >= 0)
        check(chapter.offlineReady) { "Chapter ${chapter.index + 1} is not READY in ElevenReader." }
        check(!chapter.drmProtected) { "DRM-protected chapters cannot be exported." }

        val cache = File(File(root, readId), voiceId)
        check(cache.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())) { "Invalid offline cache path." }
        check(cache.isDirectory) { "ElevenReader offline audio directory is missing." }

        val chapterEnd = Math.addExact(chapter.startingCharOffset, chapter.charCount)
        require(chapter.startingCharOffset >= 0L && chapter.charCount > 0L) { "Invalid chapter character range." }
        val chunks = cache.listFiles()?.mapNotNull { file ->
            if (!file.name.endsWith("_chunk.json")) return@mapNotNull null
            file.name.removeSuffix("_chunk.json").toLongOrNull()?.takeIf { it >= chapter.startingCharOffset && it < chapterEnd }?.let { it to file }
        }?.sortedBy { it.first } ?: emptyList()
        check(chunks.isNotEmpty()) { "No offline audio chunks were found." }

        val finalFile = File(destination, chapterFileName(chapter.index, chapter.title))
        val checkpoint = verifyManifest(destination, readId, voiceId).firstOrNull { it.chapterIndex == chapter.index }
        if (checkpoint != null && checkpoint.output.name == finalFile.name) return checkpoint
        if (finalFile.exists()) check(finalFile.delete()) { "Could not replace unverified chapter output." }
        if (!destination.exists()) check(destination.mkdirs()) { "Could not create export directory." }
        val temp = File(destination, finalFile.name + ".partial")
        if (temp.exists()) check(temp.delete()) { "Could not clear stale partial chapter." }

        var finalSeen = false
        var written = 0
        try {
            BufferedOutputStream(FileOutputStream(temp)).use { output ->
                for ((_, file) in chunks) {
                    val row = JSONObject(file.readText(Charsets.UTF_8))
                    val payload = row.optString("audio", "")
                    if (payload.isBlank()) continue
                    val bytes = Base64.decode(payload, Base64.DEFAULT)
                    require(isPlausibleMp3(bytes)) { "Chunk ${file.name} is not a recognizable MP3 payload." }
                    output.write(bytes)
                    written++
                    if (row.optBoolean("isFinal", false)) finalSeen = true
                }
            }
            check(written > 0) { "Chapter contains no audio payloads." }
            check(finalSeen) { "Final audio chunk is missing; chapter may be incomplete." }
            check(temp.length() > 0L)
            check(temp.renameTo(finalFile)) { "Could not finalize chapter audio." }
            return Result(chapter.index, finalFile, finalFile.length(), written, sha256(finalFile))
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    /** Atomically checkpoint completed chapters after every chapter. */
    fun writeManifest(destination: File, bookTitle: String, readId: String, voiceId: String, results: List<Result>, totalChapters: Int) {
        val merged = (verifyManifest(destination, readId, voiceId) + results).associateBy { it.chapterIndex }.values.sortedBy { it.chapterIndex }
        val manifest = JSONObject()
            .put("schema", 1).put("bookTitle", bookTitle).put("readId", readId)
            .put("voiceId", voiceId).put("totalChapters", totalChapters)
            .put("completed", JSONArray().apply {
                merged.forEach { result ->
                    put(JSONObject().put("index", result.chapterIndex).put("file", result.output.name)
                        .put("bytes", result.bytes).put("chunks", result.chunkCount).put("sha256", result.sha256))
                }
            })
        atomicWrite(File(destination, "export-manifest.json"), manifest.toString(2))
    }

    fun verifyManifest(destination: File, readId: String? = null, voiceId: String? = null): List<Result> {
        val file = File(destination, "export-manifest.json")
        if (!file.isFile) return emptyList()
        val root = JSONObject(file.readText(Charsets.UTF_8))
        if (readId != null && root.optString("readId") != readId) return emptyList()
        if (voiceId != null && root.optString("voiceId") != voiceId) return emptyList()
        val rows = root.optJSONArray("completed") ?: return emptyList()
        val valid = ArrayList<Result>(rows.length())
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val name = row.getString("file")
            requireSafeSegment(name, "manifest filename")
            val audio = File(destination, name)
            if (!audio.isFile || audio.length() != row.getLong("bytes")) continue
            val digest = sha256(audio)
            if (digest == row.getString("sha256")) {
                valid += Result(row.getInt("index"), audio, audio.length(), row.getInt("chunks"), digest)
            }
        }
        return valid.sortedBy { it.chapterIndex }
    }

    private fun atomicWrite(target: File, contents: String) {
        val temp = File(target.parentFile, target.name + ".tmp")
        FileOutputStream(temp).use { it.write(contents.toByteArray(Charsets.UTF_8)); it.fd.sync() }
        check(temp.renameTo(target)) { "Could not atomically update ${target.name}." }
    }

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
}
