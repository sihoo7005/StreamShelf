package dev.streamshelf.app

import java.io.File
import java.util.Locale
import java.util.Properties
import kotlin.math.ceil

/** One copy of each downloaded HLS part serves both playback and resume. */
internal object CimeSegmentStore {
    const val PLAYLIST = "playable.m3u8"
    private const val INFO = "playable-info.properties"
    private const val FULL_MODE = "full-compression.mode"

    fun partName(index: Int): String = "segment-${index.toString().padStart(6, '0')}.m4s"

    fun saveTitle(dir: File, title: String) {
        val temp = File(dir, "$INFO.tmp")
        temp.outputStream().use { stream ->
            Properties().apply { setProperty("title", title) }.store(stream, null)
            stream.fd.sync()
        }
        check(temp.renameTo(File(dir, INFO))) { "씨미 영상 정보 저장 실패" }
    }

    fun title(dir: File): String = runCatching {
        Properties().apply { File(dir, INFO).inputStream().use { load(it) } }.getProperty("title")
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: "씨미 영상"

    fun compressionMode(dir: File): Int? = runCatching {
        File(dir, FULL_MODE).readText().trim().toIntOrNull()
    }.getOrNull()

    fun allPlaylistPartsPresent(dir: File): Boolean = runCatching {
        val lines = File(dir, PLAYLIST).readLines()
        val files = lines.filter { it.startsWith("segment-") && it.endsWith(".m4s") }
        files.isNotEmpty() && File(dir, partName(0)).isFile && files.all {
            it.matches(Regex("segment-[0-9]{6}\\.m4s")) && File(dir, it).isFile
        }
    }.getOrDefault(false)

    fun markCompression(dir: File, mode: Int) {
        val temp = File(dir, "$FULL_MODE.tmp")
        temp.outputStream().use { stream ->
            stream.write(mode.toString().toByteArray(Charsets.US_ASCII))
            stream.fd.sync()
        }
        check(temp.renameTo(File(dir, FULL_MODE))) { "씨미 압축 기록 저장 실패" }
        runCatching {
            val fd = android.system.Os.open(dir.absolutePath, android.system.OsConstants.O_RDONLY, 0)
            try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
        }
    }

    fun stagePart(dir: File, index: Int) {
        if (index <= 1) return // Keep the first media part for demuxer startup.
        val source = File(dir, partName(index))
        val held = File(dir, ".held-${partName(index)}")
        if (source.isFile && !held.exists() && !source.renameTo(held))
            throw java.io.IOException("검증한 원본 조각을 정리할 수 없습니다.")
    }

    fun restoreHeld(dir: File) {
        dir.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("\\.held-segment-[0-9]{6}\\.m4s")) }
            .forEach { held ->
                val target = File(dir, held.name.removePrefix(".held-"))
                if (!target.exists() && !held.renameTo(target))
                    throw java.io.IOException("씨미 원본 조각을 복구하지 못했습니다.")
            }
    }

    fun removeHeld(dir: File) {
        dir.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("\\.held-segment-[0-9]{6}\\.m4s")) }
            .forEach { it.delete() }
    }

    fun reclaimableSegments(durations: List<Double>, endMs: Long, safetyMs: Long = 15_000): Int {
        val boundary = (endMs - safetyMs).coerceAtLeast(0L) / 1000.0
        var elapsed = 0.0
        var count = 0
        for (duration in durations) {
            if (!duration.isFinite() || duration <= 0 || elapsed + duration > boundary) break
            elapsed += duration
            count++
        }
        return count
    }

    fun hasRange(dir: File, durations: List<Double>, startMs: Long, endMs: Long): Boolean {
        if (!File(dir, partName(0)).isFile || !File(dir, partName(1)).isFile) return false
        val start = (startMs - 15_000L).coerceAtLeast(0L) / 1000.0
        val end = endMs / 1000.0
        var elapsed = 0.0
        durations.forEachIndexed { index, duration ->
            val next = elapsed + duration
            if (next > start && elapsed < end && !File(dir, partName(index + 1)).isFile) return false
            elapsed = next
        }
        return true
    }

    fun publish(dir: File, durations: List<Double>, completedParts: Int): File? {
        val count = (completedParts - 1).coerceIn(0, durations.size)
        if (count == 0) return null
        require(durations.take(count).all { it.isFinite() && it > 0 })
        require((0..count).all { File(dir, partName(it)).let { part -> part.isFile && part.length() > 0 } })
        val target = ceil(durations.take(count).maxOrNull()!!).toLong().coerceAtLeast(1)
        val body = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            appendLine("#EXT-X-TARGETDURATION:$target")
            appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
            appendLine("#EXT-X-MAP:URI=\"${partName(0)}\"")
            repeat(count) { i ->
                appendLine("#EXTINF:${String.format(Locale.US, "%.6f", durations[i])},")
                appendLine(partName(i + 1))
            }
            appendLine("#EXT-X-ENDLIST")
        }
        val temp = File(dir, "$PLAYLIST.tmp")
        temp.outputStream().use { stream ->
            stream.write(body.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        val file = File(dir, PLAYLIST)
        check(temp.renameTo(file)) { "씨미 미완성 재생목록 저장 실패" }
        return file
    }
}
