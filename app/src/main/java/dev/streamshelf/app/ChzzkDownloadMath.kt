package dev.streamshelf.app

/** Byte-range parsing deliberately rejects ambiguous, truncated and overflow values. */
object ChzzkDownloadMath {
    data class ContentRange(val start: Long, val end: Long, val total: Long)
    private val pattern = Regex("""^bytes\s+(\d+)-(\d+)/(\d+)$""", RegexOption.IGNORE_CASE)

    fun parseContentRange(raw: String?): ContentRange? {
        val match = pattern.matchEntire(raw?.trim().orEmpty()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].toLongOrNull() ?: return null
        if (total <= 0 || start < 0 || end < start || end >= total) return null
        return ContentRange(start, end, total)
    }

    /** Hundredths of a percent; final 100.00% is reserved for the committed file. */
    fun percentHundredths(received: Long, expected: Long?): Int =
        if (expected == null || expected <= 0) 0
        else (received.toDouble() * 10_000 / expected).toInt().coerceIn(0, 9_999)

    fun percent(received: Long, expected: Long?): Int =
        percentHundredths(received, expected) / 100
}
