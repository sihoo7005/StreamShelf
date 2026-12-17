package dev.streamshelf.app

object TimeRanges {
    /** Accept mm:ss and hh:mm:ss; return seconds, or null for invalid input. */
    fun parse(raw: String): Long? {
        val bits = raw.trim().split(':')
        if (bits.size !in 2..3 || bits.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
        val numbers = bits.map { it.toLongOrNull() ?: return null }
        if (numbers.drop(1).any { it !in 0..59 }) return null
        if (numbers.size == 2 && numbers[0] > 99) return null
        return if (numbers.size == 2) numbers[0] * 60 + numbers[1]
               else numbers[0] * 3600 + numbers[1] * 60 + numbers[2]
    }

    fun format(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds / 60) % 60
        val s = seconds % 60
        return "%02d:%02d:%02d".format(java.util.Locale.US, h, m, s)
    }

    fun section(start: String, end: String): String? {
        val a = parse(start) ?: return null
        val b = parse(end) ?: return null
        if (b <= a) return null
        return "*" + format(a) + "-" + format(b)
    }
}
