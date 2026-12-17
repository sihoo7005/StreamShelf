package dev.streamshelf.app

/** Pure, testable boundaries for independently encoded HEVC chunks. */
object HevcChunkPlan {
    const val CHUNK_MS = 60_000L
    const val EXPORT_BATCH_MINUTES = 3
    const val BUFFER_SLOTS = 10
    /** Prefetch at most four pages beyond the demanded page. */
    const val PREFETCH_AHEAD = 4
    const val MAX_BUFFER_PAGE_BYTES = 8L * 1024 * 1024

    /** A single export, lasting up to three minutes. Previous one-minute
     * checkpoints are preserved, and are not re-encoded. */
    data class ExportGroup(
        val startIndex: Int, val endExclusive: Int,
        val startMs: Long, val endMs: Long, val previouslyCompleted: Boolean
    ) {
        val durationMs get() = endMs - startMs
        fun filename(): String = if (endExclusive == startIndex + 1 && previouslyCompleted)
            "segment-" + startIndex.toString().padStart(5, '0') + ".mp4"
        else "batch-" + startIndex.toString().padStart(5, '0') +
            "-" + (endExclusive - 1).toString().padStart(5, '0') + ".mp4"
    }

    /** Covers the entire timeline with non-overlapping 1..3 minute exports,
     * while accepting both old single-window and new batched checkpoints. */
    fun exports(
        totalMs: Long, completedSingles: Set<Int>,
        completedBatches: Set<Pair<Int, Int>>
    ): List<ExportGroup> {
        val all = windows(totalMs)
        val result = mutableListOf<ExportGroup>()
        var i = 0
        while (i < all.size) {
            if (i in completedSingles) {
                result.add(ExportGroup(i, i + 1, all[i].startMs, all[i].endMs, true))
                i++
                continue
            }
            val committed = completedBatches.firstOrNull {
                it.first == i && it.second in (i + 1)..minOf(i + EXPORT_BATCH_MINUTES, all.size)
            }
            if (committed != null) {
                val end = committed.second
                result.add(ExportGroup(i, end, all[i].startMs, all[end - 1].endMs, true))
                i = end
                continue
            }
            var end = i + 1
            while (end < all.size && end - i < EXPORT_BATCH_MINUTES &&
                end !in completedSingles && completedBatches.none { it.first == end }) end++
            result.add(ExportGroup(i, end, all[i].startMs, all[end - 1].endMs, false))
            i = end
        }
        return result
    }

    /** Source bitrate estimates a minute, but cap each page to 8 MiB.
     * Limits ten resident buffers to 80 MiB to prevent long startup stalls. */
    fun bufferPageBytes(totalBytes: Long, durationMs: Long): Long {
        require(totalBytes > 0 && durationMs > 0)
        return (totalBytes.toDouble() * CHUNK_MS / durationMs).toLong()
            .coerceIn(2L * 1024 * 1024, MAX_BUFFER_PAGE_BYTES)
    }

    data class Window(val index: Int, val startMs: Long, val endMs: Long) {
        val durationMs: Long get() = endMs - startMs
    }

    fun windows(totalMs: Long, chunkMs: Long = CHUNK_MS): List<Window> {
        require(totalMs > 0 && chunkMs > 0 && totalMs <= 7L * 24 * 3600_000)
        val count = ((totalMs - 1) / chunkMs + 1).toInt()
        return (0 until count).map { n ->
            Window(n, n * chunkMs, minOf(totalMs, (n + 1L) * chunkMs))
        }
    }

    /** A conservative HEVC target at 65% of the original video+audio bit rate. */
    fun targetBitrate(sourceBitrate: Long?, height: Int): Int {
        val assumed = when {
            height >= 1080 -> 8_000_000L
            height >= 720 -> 4_000_000L
            else -> 2_000_000L
        }
        return ((sourceBitrate?.takeIf { it > 0 } ?: assumed) * 0.65)
            .toLong().coerceIn(500_000, 14_000_000).toInt()
    }
}
