package dev.streamshelf.app

import java.util.Locale
import kotlin.math.ceil

/** Local byte ranges refer to the exact resume file, without another video copy. */
internal object CimePreviewPlaylist {
    fun build(uri: String, lengths: List<Long>, durations: List<Double>): String {
        require(uri.isNotBlank() && !uri.contains('"') && !uri.contains('\n') && !uri.contains('\r'))
        require(lengths.size == durations.size + 1 && durations.isNotEmpty())
        require(lengths.all { it > 0 } && durations.all { it > 0 && it.isFinite() })
        val target = ceil(durations.maxOrNull()!!).toLong().coerceAtLeast(1)
        var offset = lengths.first()
        return buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            appendLine("#EXT-X-TARGETDURATION:$target")
            appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
            appendLine("#EXT-X-MAP:URI=\"$uri\",BYTERANGE=\"${lengths.first()}@0\"")
            durations.forEachIndexed { i, duration ->
                appendLine("#EXTINF:${String.format(Locale.US, "%.6f", duration)},")
                appendLine("#EXT-X-BYTERANGE:${lengths[i + 1]}@$offset")
                appendLine(uri)
                offset = Math.addExact(offset, lengths[i + 1])
            }
            appendLine("#EXT-X-ENDLIST")
        }
    }
}
