package dev.streamshelf.app

import java.util.Locale

object ChzzkSizeLabels {
    fun format(bytes: Long?): String {
        if (bytes == null || bytes <= 0) return "용량 정보 없음"
        val gb = bytes / (1024.0 * 1024 * 1024)
        return if (gb >= 1.0) String.format(Locale.US, "%.2f GB", gb)
            else String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
    }

    fun label(selection: ChzzkVodResolver.Selection): String {
        val variant = selection.variant
        val size = format(selection.estimatedBytes)
        val estimate = if (selection.exactSize) "파일 크기" else "예상 용량(대략)"
        return "치지직 ${variant.height}p · $estimate: $size"
    }
}
