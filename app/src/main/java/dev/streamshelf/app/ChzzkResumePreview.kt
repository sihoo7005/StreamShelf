package dev.streamshelf.app

import java.io.File
import java.util.Properties

/** A bounded view of the same range-download file; later ranges stay intact. */
internal object ChzzkResumePreview {
    private const val INFO = "video-preview.properties"
    const val VIDEO = "video.part"
    const val CHUNK_SIZE = 32L * 1024 * 1024

    fun publish(dir: File, title: String, bytes: Long) {
        require(bytes > 0 && File(dir, VIDEO).length() >= bytes)
        val tmp = File(dir, "$INFO.tmp")
        tmp.outputStream().use { stream ->
            Properties().apply { setProperty("title", title); setProperty("bytes", bytes.toString()) }.store(stream, null)
            stream.fd.sync()
        }
        check(tmp.renameTo(File(dir, INFO))) { "미완성 영상 정보 저장 실패" }
    }

    fun bytes(file: File): Long? = runCatching {
        val dir = file.parentFile ?: return@runCatching null
        if (file.name != VIDEO || !dir.name.startsWith(".chzzk-resume-")) return@runCatching null
        val props = Properties().apply { File(dir, INFO).inputStream().use { load(it) } }
        props.getProperty("bytes")?.toLongOrNull()?.takeIf { it > 0 && file.isFile && file.length() >= it }
    }.getOrNull()

    fun title(file: File): String = runCatching {
        Properties().apply { File(file.parentFile, INFO).inputStream().use { load(it) } }.getProperty("title")
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "치지직 영상"
}
