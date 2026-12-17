package dev.streamshelf.app

import java.io.File
import java.nio.file.Files

/**
 * Deletes ONLY known StreamShelf work artifacts in its own movie directory.
 * Completed videos never match these patterns. Keep HEVC resume.json and
 * completed segment/batch files unless the user explicitly opts out of resume.
 */
object TemporaryFileCleanup {
    data class Inventory(
        val entries: List<File>,
        val bytes: Long,
        val files: Int,
        val resumeSessions: Int
    )

    data class Outcome(
        val filesDeleted: Int,
        val bytesReclaimed: Long,
        val failedEntries: Int
    )

    fun inspect(root: File, includeResume: Boolean): Inventory {
        val candidates = mutableListOf<File>()
        var resumes = 0
        for (entry in root.listFiles().orEmpty()) {
            val name = entry.name
            when {
                entry.isDirectory && name.startsWith(".audio-work-") -> {
                    resumes++
                    if (includeResume) candidates.add(entry)
                }
                entry.isDirectory && name.startsWith(".chzzk-resume-") -> {
                    resumes++
                    if (includeResume) candidates.add(entry)
                }
                entry.isDirectory && name.startsWith(".cime-resume-") -> {
                    resumes++
                    if (includeResume) candidates.add(entry)
                    else entry.listFiles().orEmpty().filter {
                        it.isFile && it.name.startsWith(".cime-segment-") && it.name.endsWith(".part")
                    }.forEach { candidates.add(it) }
                }
                entry.isDirectory && name.startsWith(".section-") ->
                    candidates.add(entry)
                entry.isDirectory && name.startsWith(".chzzk-hevc-") -> {
                    resumes++
                    if (includeResume) candidates.add(entry)
                    else entry.listFiles().orEmpty().forEach { inside ->
                        val n = inside.name
                        if (n == "source-buffer" && inside.isDirectory ||
                            n == "joined.part" ||
                            n == "concat.txt" ||
                            n == "resume.json.tmp" ||
                            n.startsWith("working-") && n.endsWith(".mp4")
                        ) candidates.add(inside)
                    }
                }
                entry.isFile && !name.startsWith(".") &&
                    (name.endsWith(".part") || name.endsWith(".ytdl")) -> {
                    resumes++
                    if (includeResume) candidates.add(entry)
                }
                entry.isFile && isTemporaryRootName(name) -> candidates.add(entry)
            }
        }
        val distinct = candidates.distinctBy { it.absolutePath }
        return Inventory(distinct,
            distinct.sumOf { safeBytes(root, it, 0) },
            distinct.sumOf { countFiles(root, it, 0) },
            resumes)
    }

    fun remove(root: File, includeResume: Boolean): Outcome {
        // Re-inspect at execution time; UI preview might be stale.
        val list = inspect(root, includeResume).entries
        var removedCount = 0
        var reclaimed = 0L
        var failed = 0
        for (entry in list) {
            val originalSize = safeBytes(root, entry, 0)
            val originalCount = countFiles(root, entry, 0)
            if (deleteWithinRoot(root, entry, 0)) {
                removedCount += originalCount
                reclaimed += originalSize
            } else {
                failed++
            }
        }
        return Outcome(removedCount, reclaimed, failed)
    }

    fun managedEntries(root: File): List<Pair<File, Long>> {
        val all = (inspect(root, true).entries + inspect(root, false).entries).distinctBy { it.absolutePath }
        return all.filter { item -> all.none { other -> other != item && other.isDirectory &&
            item.absolutePath.startsWith(other.absolutePath + File.separator) } }
            .sortedBy { it.name }.map { it to safeBytes(root, it, 0) }
    }

    fun removeManaged(root: File, entry: File): Boolean {
        val allowed = managedEntries(root).any { it.first.absolutePath == entry.absolutePath }
        return allowed && deleteWithinRoot(root, entry, 0)
    }

    fun managedCacheEntries(root: File): List<Pair<File, Long>> = root.listFiles().orEmpty()
        .filter { it.name.startsWith("cime-compression-") && it.isDirectory ||
            it.isFile && (it.name.startsWith("cime-seekable-") && it.name.endsWith(".mp4") ||
                it.name.startsWith("cime-preview-") && it.name.endsWith(".m3u8")) }
        .sortedBy { it.name }.map { it to safeBytes(root, it, 0) }

    fun removeManagedCache(root: File, entry: File): Boolean =
        managedCacheEntries(root).any { it.first.absolutePath == entry.absolutePath } &&
            deleteWithinRoot(root, entry, 0)

    private fun isTemporaryRootName(name: String): Boolean =
        name.startsWith(".hevc-output-") && name.endsWith(".mp4") ||
            name.startsWith(".cime-audio-") && name.endsWith(".m4a") ||
            name.startsWith(".chzzk-") && name.endsWith(".part") ||
            name.startsWith(".cime-") && name.endsWith(".part") ||
            name.startsWith(".cime-ready-") && name.endsWith(".mp4") ||
            name.endsWith(".part") ||
            name.endsWith(".ytdl") ||
            name.endsWith(".frag") ||
            name.endsWith(".mp4.tmp")

    /** Never walk out of the app's storage root, including through symlinks. */
    private fun within(root: File, entry: File): Boolean =
        runCatching {
            val base = root.canonicalFile.toPath()
            val target = entry.canonicalFile.toPath()
            target.startsWith(base) && target != base &&
                !Files.isSymbolicLink(entry.toPath())
        }.getOrDefault(false)

    private fun safeBytes(root: File, entry: File, depth: Int): Long {
        if (depth > 16 || !within(root, entry)) return 0
        return if (entry.isDirectory)
            entry.listFiles().orEmpty().sumOf { safeBytes(root, it, depth + 1) }
        else if (entry.isFile) entry.length() else 0
    }

    private fun countFiles(root: File, entry: File, depth: Int): Int {
        if (depth > 16 || !within(root, entry)) return 0
        return if (entry.isDirectory)
            entry.listFiles().orEmpty().sumOf { countFiles(root, it, depth + 1) }
        else if (entry.isFile) 1 else 0
    }

    private fun deleteWithinRoot(root: File, entry: File, depth: Int): Boolean {
        if (depth > 16 || !within(root, entry)) return false
        if (entry.isDirectory) {
            var allDeleted = true
            for (child in entry.listFiles().orEmpty()) {
                if (!deleteWithinRoot(root, child, depth + 1)) allDeleted = false
            }
            return entry.delete() && allDeleted
        }
        return entry.delete() || !entry.exists()
    }
}
