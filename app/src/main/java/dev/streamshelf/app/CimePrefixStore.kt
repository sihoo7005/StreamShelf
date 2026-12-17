package dev.streamshelf.app

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties

/** A byte-exact fMP4 prefix and the number of complete HLS parts it contains. */
internal object CimePrefixStore {
    class MissingPrefix : IOException("씨미 미완성 영상이 없거나 변경되었습니다.")
    data class Prefix(val file: File, val count: Int, val bytes: Long, val hash: String,
                      val lengths: List<Long> = emptyList(), val durations: List<Double> = emptyList())
    private const val STATE = "playable-prefix.properties"

    fun load(dir: File, folder: File, maxParts: Int): Prefix? {
        val state = File(dir, STATE)
        if (!state.exists()) return null
        val data = Properties().apply { state.inputStream().use { load(it) } }
        val name = data.getProperty("name") ?: throw IOException("씨미 이어받기 기록이 손상됐습니다.")
        if (name != File(name).name) throw IOException("씨미 이어받기 경로가 올바르지 않습니다.")
        val file = File(folder, name)
        val count = data.getProperty("count")?.toIntOrNull()?.takeIf { it in 1..maxParts }
            ?: throw IOException("씨미 이어받기 위치가 올바르지 않습니다.")
        val bytes = data.getProperty("bytes")?.toLongOrNull()?.takeIf { it > 0 }
            ?: throw IOException("씨미 이어받기 크기가 올바르지 않습니다.")
        val hash = data.getProperty("sha256") ?: throw IOException("씨미 이어받기 검증 정보가 없습니다.")
        val (lengths, durations) = index(data, count, bytes)
        val prefix = Prefix(file, count, bytes, hash, lengths, durations)
        if (!matches(prefix)) throw MissingPrefix()
        return prefix
    }

    fun setAsideMissingPrefix(dir: File) {
        val state = File(dir, STATE)
        var backup = File(dir, "$STATE.unavailable")
        var suffix = 2
        while (backup.exists()) backup = File(dir, "$STATE.unavailable-${suffix++}")
        if (!state.renameTo(backup)) throw IOException("기존 씨미 이어받기 기록을 보관하지 못했습니다.")
    }

    fun copyTo(prefix: Prefix, output: File) {
        prefix.file.inputStream().buffered().use { input ->
            output.outputStream().buffered().use { input.copyTo(it) }
        }
        if (output.length() != prefix.bytes || digest(output) != prefix.hash)
            throw IOException("씨미 미완성 영상을 복사하는 중 변경되었습니다.")
    }

    fun save(dir: File, preview: File, count: Int, previous: Prefix?,
             lengths: List<Long> = emptyList(), durations: List<Double> = emptyList()) {
        require(preview.isFile && preview.length() > 0 && count > 0)
        val props = Properties().apply {
            setProperty("name", preview.name)
            setProperty("count", count.toString())
            setProperty("bytes", preview.length().toString())
            setProperty("sha256", digest(preview))
            if (lengths.size == count && durations.size == count - 1 &&
                lengths.all { it > 0 } && lengths.sum() == preview.length() &&
                durations.all { it.isFinite() && it > 0 }) {
                setProperty("lengths", lengths.joinToString(","))
                setProperty("durations", durations.joinToString(","))
            }
        }
        val temp = File(dir, "$STATE.tmp")
        temp.outputStream().use { props.store(it, null); it.fd.sync() }
        if (!temp.renameTo(File(dir, STATE))) throw IOException("씨미 이어받기 기록 저장 실패")
        // The new prefix contains these exact cached bytes. Later segments remain usable.
        for (i in 0 until count) File(dir, "segment-${i.toString().padStart(6, '0')}").delete()
        if (previous != null && previous.file != preview && matches(previous)) previous.file.delete()
    }

    private fun index(data: Properties, count: Int, bytes: Long): Pair<List<Long>, List<Double>> {
        val lengths = data.getProperty("lengths")?.split(',')?.mapNotNull { it.toLongOrNull() }.orEmpty()
        val durations = data.getProperty("durations")?.split(',')?.mapNotNull { it.toDoubleOrNull() }.orEmpty()
        return if (lengths.size == count && durations.size == count - 1 && lengths.all { it > 0 } &&
            lengths.sum() == bytes && durations.all { it.isFinite() && it > 0 }) lengths to durations
        else emptyList<Long>() to emptyList()
    }

    /** Find the matching resume record without reading or hashing the video. */
    fun findForPlayback(file: File): Prefix? {
        val folder = file.parentFile ?: return null
        for (dir in folder.listFiles().orEmpty()) {
            if (!dir.isDirectory || !dir.name.startsWith(".cime-resume-")) continue
            val prefix = runCatching {
                val data = Properties().apply { File(dir, STATE).inputStream().use { load(it) } }
                if (data.getProperty("name") != file.name) return@runCatching null
                val count = data.getProperty("count")?.toIntOrNull()?.takeIf { it in 2..100_001 } ?: return@runCatching null
                val bytes = data.getProperty("bytes")?.toLongOrNull()?.takeIf { it == file.length() } ?: return@runCatching null
                val (lengths, durations) = index(data, count, bytes)
                Prefix(file, count, bytes, data.getProperty("sha256").orEmpty(), lengths, durations)
            }.getOrNull()
            if (prefix != null) return prefix
        }
        return null
    }

    fun removeOld(prefix: Prefix?) {
        if (prefix != null) runCatching { if (matches(prefix)) prefix.file.delete() }
    }

    private fun matches(prefix: Prefix): Boolean = prefix.file.isFile &&
        prefix.file.length() == prefix.bytes && digest(prefix.file) == prefix.hash

    private fun digest(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
            }
        }
        return hash.digest().hexKey()
    }
}
