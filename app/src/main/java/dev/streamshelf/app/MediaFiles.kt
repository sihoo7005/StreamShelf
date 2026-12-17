package dev.streamshelf.app

import android.content.Context
import android.os.Environment
import java.io.File
import java.util.Locale
import org.json.JSONObject

object MediaFiles {
    internal fun safeName(name: String, max: Int, fallback: String): String =
        name.map { if (it in "/\\:*?\"<>|" || it.code < 32) '_' else it }
            .joinToString("").trim().take(max).ifBlank { fallback }
    internal val playable = setOf("mp4", "mkv", "webm", "m4v", "mov", "ts", "mp3", "m4a", "opus", "ogg", "wav", "flac", "aac")
    fun isAudio(file: File): Boolean = file.extension.lowercase(Locale.ROOT) in
        setOf("mp3", "m4a", "opus", "ogg", "wav", "flac", "aac")
    fun isCheckpointVideo(file: File): Boolean = file.parentFile?.name?.startsWith(".chzzk-hevc-") == true &&
        (file.name.startsWith("segment-") || file.name.startsWith("batch-")) && file.extension == "mp4"
    fun isCimeSegmentPreview(file: File): Boolean =
        file.name == CimeSegmentStore.PLAYLIST && file.parentFile?.name?.startsWith(".cime-resume-") == true
    fun isChzzkResumePreview(file: File): Boolean = ChzzkResumePreview.bytes(file) != null
    fun isPartialVideo(file: File): Boolean {
        if (isCheckpointVideo(file) || isCimeSegmentPreview(file) || isChzzkResumePreview(file)) return true
        val name = file.name.lowercase(Locale.ROOT)
        return !name.startsWith(".") && name.endsWith(".part") &&
            name.removeSuffix(".part").substringAfterLast('.', "") in setOf("mp4", "mkv", "webm", "m4v", "mov", "ts")
    }
    fun directory(context: Context): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        return File(base, "StreamShelf").apply { mkdirs() }
    }
    fun list(context: Context): List<File> {
        val entries = directory(context).listFiles().orEmpty()
        val available = entries.filter { it.isFile && (it.extension.lowercase(Locale.ROOT) in playable ||
            !DownloadWorkGate.isBusy() && isPartialVideo(it)) }.toMutableList()
        if (!DownloadWorkGate.isBusy()) entries.filter { it.isDirectory && it.name.startsWith(".chzzk-hevc-") }
            .forEach { checkpointVideos(it).firstOrNull()?.let(available::add) }
        if (!DownloadWorkGate.isBusy()) entries.filter { it.isDirectory && it.name.startsWith(".cime-resume-") }
            .filter { CimeSegmentStore.compressionMode(it) == null || CimeSegmentStore.allPlaylistPartsPresent(it) }
            .map { File(it, CimeSegmentStore.PLAYLIST) }.filter { it.isFile }.forEach(available::add)
        if (!DownloadWorkGate.isBusy()) entries.filter { it.isDirectory && it.name.startsWith(".chzzk-resume-") }
            .map { File(it, ChzzkResumePreview.VIDEO) }.filter { isChzzkResumePreview(it) }.forEach(available::add)
        available.addAll(LibraryImport.links(context))
        return available.sortedByDescending { it.lastModified() }
    }

    internal fun checkpointVideos(dir: File): List<File> = runCatching {
        val json = JSONObject(File(dir, "resume.json").readText())
        val names = mutableSetOf<String>()
        val singles = json.optJSONArray("done")
        for (i in 0 until (singles?.length() ?: 0)) {
            val index = singles!!.optInt(i, -1)
            if (index >= 0) names.add("segment-${index.toString().padStart(5, '0')}.mp4")
        }
        val batches = json.optJSONArray("batches")
        for (i in 0 until (batches?.length() ?: 0)) {
            val pair = batches!!.optJSONArray(i) ?: continue
            val first = pair.optInt(0, -1)
            val after = pair.optInt(1, -1)
            if (first >= 0 && after > first && after - first <= HevcChunkPlan.EXPORT_BATCH_MINUTES)
                names.add("batch-${first.toString().padStart(5, '0')}-${(after - 1).toString().padStart(5, '0')}.mp4")
        }
        orderCheckpointParts(names.map { File(dir, it) }.filter { it.isFile && it.length() >= 1024L })
    }.getOrDefault(emptyList())

    internal fun orderCheckpointParts(files: List<File>): List<File> = files.sortedBy {
        it.nameWithoutExtension.split('-').getOrNull(1)?.toIntOrNull() ?: Int.MAX_VALUE
    }

    fun checkpointParts(file: File): List<File> =
        if (isCheckpointVideo(file)) checkpointVideos(file.parentFile!!) else emptyList()

    fun displaySize(file: File): Long = when {
        isCheckpointVideo(file) -> checkpointParts(file).sumOf { it.length() }
        isCimeSegmentPreview(file) -> file.parentFile?.listFiles().orEmpty().filter {
            it.isFile && it.name.matches(Regex("segment-[0-9]{6}\\.m4s"))
        }.sumOf { it.length() }
        isChzzkResumePreview(file) -> ChzzkResumePreview.bytes(file) ?: 0
        else -> file.length()
    }

    fun exportName(file: File): String = if (!isCheckpointVideo(file) && !isCimeSegmentPreview(file) && !isChzzkResumePreview(file)) file.name else
        safeName(displayName(file), 100, "미완성 영상") + ".mp4"

    fun checkpointDurationMs(file: File): Long {
        val parts = file.nameWithoutExtension.split('-')
        val start = parts.getOrNull(1)?.toLongOrNull() ?: return 60_000L
        val end = if (parts[0] == "batch") (parts.getOrNull(2)?.toLongOrNull() ?: start) + 1 else start + 1
        val total = runCatching { JSONObject(File(file.parentFile, "resume.json").readText()).optLong("duration", 0L) }.getOrDefault(0L)
        return ((if (total > 0) minOf(end * 60_000L, total) else end * 60_000L) - start * 60_000L).coerceAtLeast(1L)
    }

    fun displayName(file: File): String {
        if (isCimeSegmentPreview(file)) return "${CimeSegmentStore.title(file.parentFile!!)} · 미완성 영상"
        if (isChzzkResumePreview(file)) return "${ChzzkResumePreview.title(file)} · 미완성 영상"
        if (!isCheckpointVideo(file)) return file.nameWithoutExtension
        val info = runCatching { JSONObject(File(file.parentFile, "resume.json").readText()) }.getOrNull()
        val title = info?.optString("title")?.takeIf { it.isNotBlank() } ?: "압축 영상"
        return "$title · 미완성 영상"
    }

    fun readableSize(bytes: Long): String = when {
        bytes < 0 -> "크기 미상"
        bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(Locale.US, bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024))
        else -> "%.0f KB".format(Locale.US, bytes / 1024.0)
    }
}
