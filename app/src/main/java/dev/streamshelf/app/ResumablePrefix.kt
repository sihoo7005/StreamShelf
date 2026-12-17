package dev.streamshelf.app

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties

/** Stores the identity of a playable, byte-exact prefix before discarding a copy. */
internal object ResumablePrefix {
    fun commit(dir: File, preview: File, bytes: Long, original: File, completeChunks: Long) {
        require(preview.isFile && preview.length() == bytes)
        val pending = File(dir, "playable-prefix.properties.tmp")
        val state = File(dir, "playable-prefix.properties")
        val properties = Properties().apply {
            setProperty("name", preview.name)
            setProperty("bytes", bytes.toString())
            setProperty("sha256", digest(preview))
        }
        pending.outputStream().use { stream ->
            properties.store(stream, null)
            stream.fd.sync()
        }
        if (!pending.renameTo(state)) throw IOException("이어받기 기록 저장 실패")
        // Later completed ranges are absent from the prefix. Discard their
        // markers before removing the original, even if the file later grows.
        for (entry in dir.listFiles().orEmpty()) {
            val number = entry.name.removeSuffix(".done").toLongOrNull()
            if (entry.name.endsWith(".done") && number != null && number >= completeChunks &&
                !entry.delete()) throw IOException("이어받기 범위 기록 정리 실패")
        }
        original.delete()
    }

    fun restore(dir: File, partial: File, folder: File) {
        val state = File(dir, "playable-prefix.properties")
        if (!state.isFile) return
        val properties = Properties().apply { state.inputStream().use { load(it) } }
        val name = properties.getProperty("name") ?: throw IOException("이어받기 파일 기록이 손상됐습니다.")
        if (name != File(name).name) throw IOException("이어받기 파일 경로가 올바르지 않습니다.")
        val prefix = File(folder, name)
        val length = properties.getProperty("bytes")?.toLongOrNull()
            ?: throw IOException("이어받기 파일 크기 기록이 손상됐습니다.")
        if (!prefix.isFile || prefix.length() != length || digest(prefix) != properties.getProperty("sha256"))
            throw IOException("이어받기용 미완성 영상이 없거나 변경되었습니다.")
        if (!prefix.renameTo(partial)) throw IOException("미완성 영상을 이어받기 파일로 열지 못했습니다.")
    }

    private fun digest(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().hexKey()
    }
}
