package dev.streamshelf.app

import java.util.Locale

/** Download status refreshed every second, not just when percent changes. */
object ChzzkProgressText {
    fun message(percent: Int, receivedBytes: Long, hasTotal: Boolean): String {
        val receivedMb = String.format(Locale.US, "%.1f", receivedBytes / (1024.0 * 1024.0))
        return if (hasTotal) "${DownloadProgressText.format(percent.coerceIn(0, 100) * 100)} · $receivedMb MB 받음"
            else "$receivedMb MB 받음 · 전체 크기 미확인"
    }

    fun transferStatus(
        percent: Int, receivedBytes: Long, bytesPerSecond: Double, expected: Long?,
        exactSize: Boolean, idleSeconds: Long, parallel: Boolean,
        precisePercent: Int? = null
    ): String {
        val amount = humanBytes(receivedBytes)
        val rate = humanBytes(bytesPerSecond.coerceAtLeast(0.0).toLong()) + "/s"
        val formatted = if (precisePercent == null)
            String.format(Locale.US, "%.2f", percent.coerceIn(0, 99).toDouble())
            else String.format(Locale.US, "%.2f", precisePercent.coerceIn(0, 9_999) / 100.0)
        val pct = if (expected != null && expected > 0)
            "$formatted%${if (exactSize) "" else " (추정)"} · "
            else ""
        val wait = if (idleSeconds >= 6) " · 서버 응답 대기 ${idleSeconds}초" else ""
        val mode = if (parallel) " · 병렬" else ""
        return "$pct$amount · $rate$wait$mode"
    }

    private fun humanBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 ->
            String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 ->
            String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}
