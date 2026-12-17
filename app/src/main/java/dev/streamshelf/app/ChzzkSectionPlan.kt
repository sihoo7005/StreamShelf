package dev.streamshelf.app

/** Parse the existing UI's yt-dlp section notation without invoking yt-dlp. */
object ChzzkSectionPlan {
    data class Window(val startSeconds: Long, val endSeconds: Long) {
        val durationSeconds get() = endSeconds - startSeconds
    }

    private val pattern = Regex("^\\*(\\d{2,}):([0-5]\\d):([0-5]\\d)-(\\d{2,}):([0-5]\\d):([0-5]\\d)$")

    fun parse(raw: String): Window? {
        val groups = pattern.matchEntire(raw.trim())?.groupValues ?: return null
        val start = TimeRanges.parse(groups.subList(1, 4).joinToString(":")) ?: return null
        val end = TimeRanges.parse(groups.subList(4, 7).joinToString(":")) ?: return null
        if (end <= start) return null
        return Window(start, end)
    }

    fun parseAll(sections: List<String>, durationSeconds: Double): List<Window> {
        require(sections.isNotEmpty() && sections.size <= 12) {
            "시간 구간은 1개 이상, 최대 12개까지 선택할 수 있습니다."
        }
        val windows = sections.map {
            parse(it) ?: throw IllegalArgumentException("시간 지정 형식이 올바르지 않습니다.")
        }
        if (durationSeconds.isFinite() && durationSeconds > 0 &&
            windows.any { it.startSeconds >= durationSeconds || it.endSeconds > durationSeconds + 1.0 })
            throw IllegalArgumentException("지정한 구간이 원본 영상 길이를 벗어났습니다.")
        return windows
    }

    /** Fast keyframe-aligned stream copy. No re-encoding, no force-keyframe option. */
    fun ffmpegArgs(url: String, window: Window, output: String): List<String> = listOf(
        "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
        "-user_agent", "Mozilla/5.0 StreamShelf/0.6",
        "-ss", TimeRanges.format(window.startSeconds),
        "-i", url,
        "-t", window.durationSeconds.toString(),
        "-map", "0:v:0", "-map", "0:a?",
        "-c", "copy",
        "-avoid_negative_ts", "make_zero",
        "-movflags", "+faststart",
        "-progress", "pipe:1", "-nostats",
        "-f", "mp4", output
    )

    /** Concurrent stream-copy is worthwhile for longer intervals only.
     * All cuts remain keyframe aligned, with a single-worker fallback.
     */
    fun parallelSlices(window: Window): List<Window> {
        val count = when {
            window.durationSeconds >= 90L -> 3
            window.durationSeconds >= 45L -> 2
            else -> 1
        }
        // Prefer even-second internal boundaries. Public VOD GOPs commonly use
        // a two-second interval. Output validation still rejects mismatches.
        val boundaries = (0..count).map { index ->
            when (index) {
                0 -> window.startSeconds
                count -> window.endSeconds
                else -> {
                    val desired = window.startSeconds + window.durationSeconds * index / count
                    (desired / 2L) * 2L
                }
            }
        }
        return (0 until count).map { index ->
            Window(boundaries[index], boundaries[index + 1])
        }
    }

    fun concatArgs(listFile: String, output: String): List<String> = listOf(
        "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
        "-f", "concat", "-safe", "0", "-i", listFile,
        "-map", "0:v:0", "-map", "0:a?",
        "-c", "copy",
        "-avoid_negative_ts", "make_zero", "-movflags", "+faststart",
        "-progress", "pipe:1", "-nostats", "-f", "mp4", output
    )
}
