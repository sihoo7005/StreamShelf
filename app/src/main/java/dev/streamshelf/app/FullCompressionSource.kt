package dev.streamshelf.app

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Properties
import org.json.JSONObject

/** Keep the downloaded original linked to the exact queued compression request. */
internal object FullCompressionSource {
    data class Source(val file: File, val deleteAfterSuccess: Boolean)

    private fun recordFile(indexDir: File, settings: WorkSessionInfo.Settings): File {
        val identity = listOf(settings.url, settings.quality.toString(), settings.mode.toString(),
            settings.outputHeight.toString(), *settings.sections.toTypedArray()).joinToString("\u0000")
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .hexKey()
        return File(indexDir, "$key.properties")
    }

    fun save(indexDir: File, root: File, settings: WorkSessionInfo.Settings, file: File, deleteAfterSuccess: Boolean) {
        require(settings.url.isNotBlank() && settings.localPath.isEmpty())
        require(file.isFile && file.canonicalFile.parentFile == root.canonicalFile)
        check(indexDir.isDirectory || indexDir.mkdirs()) { "압축 원본 기록 저장 실패" }
        val target = recordFile(indexDir, settings)
        val temp = File(indexDir, "${target.name}.tmp")
        temp.outputStream().use { out ->
            Properties().apply {
                setProperty("file", file.canonicalPath)
                setProperty("length", file.length().toString())
                setProperty("modified", file.lastModified().toString())
                setProperty("delete", deleteAfterSuccess.toString())
            }.store(out, null)
            out.fd.sync()
        }
        if (!temp.renameTo(target)) throw IOException("압축 원본 기록 저장 실패")
    }

    fun load(indexDir: File, root: File, settings: WorkSessionInfo.Settings): Source? {
        val record = recordFile(indexDir, settings)
        if (!record.isFile) return null
        return try {
            val props = Properties().apply { record.inputStream().use { load(it) } }
            val file = File(requireNotNull(props.getProperty("file")))
            if (file.canonicalFile.parentFile != root.canonicalFile)
                throw IOException("압축 원본의 저장 위치가 올바르지 않습니다.")
            if (!file.exists()) {
                record.delete()
                return null
            }
            if (!file.isFile ||
                file.length() != props.getProperty("length").toLong() ||
                file.lastModified() != props.getProperty("modified").toLong())
                throw IOException("저장된 압축 원본이 없거나 변경됐습니다. 보관함을 확인해 주세요.")
            Source(file, props.getProperty("delete") == "true")
        } catch (error: IOException) { throw error }
        catch (error: Exception) { throw IOException("압축 원본 기록을 읽지 못했습니다.", error) }
    }

    fun clear(indexDir: File, settings: WorkSessionInfo.Settings) { recordFile(indexDir, settings).delete() }

    /** Old versions saved the file hash and title in the chunk checkpoint. */
    fun findLegacy(root: File, settings: WorkSessionInfo.Settings, check: () -> Unit): Source? {
        for (dir in root.listFiles().orEmpty()) {
            if (!dir.isDirectory || !dir.name.startsWith(".chzzk-hevc-") || WorkSessionInfo.load(dir) != settings) continue
            val json = runCatching { JSONObject(File(dir, "resume.json").readText()) }.getOrNull() ?: continue
            val expected = json.optString("video")
            val title = json.optString("title")
            if (!expected.matches(Regex("[0-9a-f]{24}")) || title.isBlank()) continue
            for (file in root.listFiles().orEmpty().filter { it.isFile && it.nameWithoutExtension == title }) {
                if (file.canonicalFile.parentFile != root.canonicalFile) continue
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().buffered().use { input ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        check()
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
                val actual = digest.digest().hexKey(12)
                if (actual == expected) return Source(file, false)
            }
        }
        return null
    }
}
