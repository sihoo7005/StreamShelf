package dev.streamshelf.app

import java.net.URI

/** Pure HLS playlist parsing (no Android dependencies). */
object CimeHls {
    data class Variant(val height: Int, val bandwidth: Long, val uri: String)
    data class Segment(val uri: String, val duration: Double)
    data class Playlist(val initialization: String?, val segments: List<Segment>) {
        val durationSeconds: Double get() = segments.sumOf { it.duration }
    }

    private val attributePattern = Regex("""([A-Z][A-Z0-9-]*)=("[^"]*"|[^,]+)""")

    fun attributes(line: String): Map<String, String> =
        attributePattern.findAll(line).associate {
            it.groupValues[1] to it.groupValues[2].trim('"')
        }

    fun master(text: String, url: String): List<Variant> {
        val lines = text.lines().map { it.trim() }
        if (lines.firstOrNull { it.isNotEmpty() } != "#EXTM3U")
            throw IllegalArgumentException("HLS 재생 목록이 아닙니다.")
        val variants = mutableListOf<Variant>()
        for (index in lines.indices) {
            if (!lines[index].startsWith("#EXT-X-STREAM-INF:")) continue
            val attr = attributes(lines[index].substringAfter(':'))
            val next = lines.drop(index + 1).firstOrNull { it.isNotBlank() && !it.startsWith('#') }
                ?: continue
            val height = attr["RESOLUTION"]?.substringAfter('x')?.toIntOrNull() ?: continue
            if (height <= 0) continue
            val bandwidth = (attr["AVERAGE-BANDWIDTH"] ?: attr["BANDWIDTH"])
                ?.toLongOrNull() ?: 0
            variants += Variant(height, bandwidth, URI(url).resolve(next).toString())
        }
        return variants.sortedWith(compareByDescending<Variant> { it.height }.thenByDescending { it.bandwidth })
    }

    fun choose(variants: List<Variant>, quality: Int): Variant? {
        val maxHeight = intArrayOf(Int.MAX_VALUE, 1080, 720, 480, 360)[quality.coerceIn(0, 4)]
        return variants.filter { it.height <= maxHeight }
            .maxWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth })
    }

    fun media(text: String, url: String): Playlist {
        val lines = text.lines().map { it.trim() }
        if (lines.firstOrNull { it.isNotEmpty() } != "#EXTM3U")
            throw IllegalArgumentException("HLS 재생 목록이 아닙니다.")
        if (lines.any { it.startsWith("#EXT-X-BYTERANGE:") ||
                    it.startsWith("#EXT-X-PART:") || it.startsWith("#EXT-X-DISCONTINUITY") })
            throw IllegalArgumentException("해당 HLS 분할 방식은 아직 지원하지 않습니다.")
        if (lines.any {
                (it.startsWith("#EXT-X-KEY:") || it.startsWith("#EXT-X-SESSION-KEY:")) &&
                    attributes(it.substringAfter(':'))["METHOD"] != "NONE"
            }) throw IllegalArgumentException("암호화된 영상은 지원하지 않습니다.")

        var init: String? = null
        val segments = mutableListOf<Segment>()
        var nextDuration: Double? = null
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MAP:") -> {
                    val attributes = attributes(line.substringAfter(':'))
                    val mapUrl = attributes["URI"]
                        ?: throw IllegalArgumentException("영상 초기화 정보가 없습니다.")
                    if (attributes.containsKey("BYTERANGE"))
                        throw IllegalArgumentException("부분 범위 HLS는 지원하지 않습니다.")
                    if (init != null) throw IllegalArgumentException("영상 초기화 구간이 여러 개입니다.")
                    init = URI(url).resolve(mapUrl).toString()
                }
                line.startsWith("#EXTINF:") -> {
                    nextDuration = line.substringAfter(':').substringBefore(',')
                        .toDoubleOrNull()?.takeIf { it > 0 && it.isFinite() }
                        ?: throw IllegalArgumentException("영상 조각 재생 시간이 잘못됐습니다.")
                }
                line.isNotEmpty() && !line.startsWith("#") -> {
                    val duration = nextDuration
                        ?: throw IllegalArgumentException("영상 조각 시간 정보가 없습니다.")
                    segments += Segment(URI(url).resolve(line).toString(), duration)
                    nextDuration = null
                }
            }
        }
        if (segments.isEmpty()) throw IllegalArgumentException("영상 조각이 없습니다.")
        if (nextDuration != null) throw IllegalArgumentException("영상 조각 목록이 불완전합니다.")
        if (init == null) throw IllegalArgumentException("현재는 fMP4 형식의 씨미 VOD만 지원합니다.")
        return Playlist(init, segments)
    }

    fun estimateBytes(playlist: Playlist, bitrate: Long): Long? =
        if (bitrate <= 0 || playlist.durationSeconds <= 0) null
        else (playlist.durationSeconds * bitrate / 8.0)
            .takeIf { it.isFinite() && it > 0 && it < Long.MAX_VALUE }?.toLong()
}
