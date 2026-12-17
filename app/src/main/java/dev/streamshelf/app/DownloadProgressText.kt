package dev.streamshelf.app

import java.util.Locale
import kotlin.math.roundToInt

/** Use hundredths of one percent (0..10_000) for every displayed progress value. */
object DownloadProgressText {
    const val UNKNOWN_PROGRESS = "다운로드 진행 중"
    private val sizeToken = Regex("""\bsize=\s*(\d+(?:\.\d+)?\s*(?:[KMGT]i?B|bytes))""", RegexOption.IGNORE_CASE)
    private val elapsedToken = Regex("""\btime=\s*(\d+:\d+:\d+(?:\.\d+)?)""")
    private val receivedToken = Regex("""^\[download]\s+(\d+(?:\.\d+)?\s*(?:[KMGT]i?B|bytes))(?:\s+at\s+|\s+in\s+)""", RegexOption.IGNORE_CASE)
    private val speedToken = Regex("""\bat\s+(\d+(?:\.\d+)?\s*(?:[KMGT]i?B|bytes)/s)""", RegexOption.IGNORE_CASE)
    private val percentToken = Regex("""(?<![\d.])\d+(?:\.\d+)?%""")

    fun unknownProgress(line: String): String? {
        val size = sizeToken.find(line)?.groupValues?.get(1)
            ?: receivedToken.find(line)?.groupValues?.get(1) ?: return null
        val time = elapsedToken.find(line)?.groupValues?.get(1)
        val speed = speedToken.find(line)?.groupValues?.get(1)
        return buildString {
            append(UNKNOWN_PROGRESS).append(" · 받은 용량 ").append(size.trim())
            if (time != null) append(" · ").append(time)
            if (speed != null) append(" · ").append(speed.trim())
        }
    }

    fun format(hundredths: Int): String =
        String.format(Locale.US, "%.2f%%", hundredths.coerceIn(0, 10_000) / 100.0)

    fun normalize(message: String): String = percentToken.replace(message) { token ->
        val percent = token.value.dropLast(1).toDoubleOrNull()
        if (percent == null || !percent.isFinite()) token.value else
            String.format(Locale.US, "%.2f%%", percent.coerceIn(0.0, 100.0))
    }

    /** yt-dlp reports percentage as Float; preserve digits after the decimal. */
    fun fromPercent(value: Float): Int = when {
        !value.isFinite() -> 0
        else -> (value.toDouble() * 100.0).roundToInt().coerceIn(0, 9_999)
    }
}
