package dev.streamshelf.app

import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import java.io.File
import java.util.Locale

/**
 * Plain-text performance results for the temporary diagnostic build.
 * No media URLs, titles, authentication tokens or user identifiers are stored.
 */
internal object HevcDiagnosticReport {
    private fun file(context: Context): File =
        File(MediaFiles.directory(context), "hevc-test-diagnostic.txt")

    @Synchronized fun begin(context: Context, height: Int, bitrate: Int, codec: String = "H.265") {
        file(context).writeText(buildString {
            appendLine("StreamShelf 0.8.6-test HEVC performance report")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android API ${Build.VERSION.SDK_INT}")
            appendLine("Output: ${height}p $codec; target video bitrate ${bitrate / 1000} kbps")
            appendLine("Times: wall clock; progress startup: first visible 1% (approximation)")
            appendLine("Speed: source duration / total wall time; 1.00x = real-time")
            appendLine("Network bytes include speculative prefetch; not equal to consumed input.")
            appendLine()
        })
    }

    @Synchronized fun record(context: Context, line: String) {
        runCatching { file(context).appendText(line.take(1200) + "\n") }
    }

    fun encoderKind(codec: String?): String {
        if (codec.isNullOrBlank()) return "unknown"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "API<29: unknown"
        return try {
            val info = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .codecInfos.firstOrNull { it.name == codec }
            when {
                info == null -> "unrecognized"
                info.isHardwareAccelerated -> "hardware"
                info.isSoftwareOnly -> "software"
                else -> "vendor/unknown"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun ratio(durationMs: Long, elapsedMs: Long): String =
        if (elapsedMs > 0L)
            String.format(Locale.US, "%.2fx", durationMs.toDouble() / elapsedMs)
        else "unknown"

    @Synchronized fun read(context: Context): String? {
        val f = file(context)
        return if (f.isFile) f.readText().takeLast(24_000) else null
    }
}
