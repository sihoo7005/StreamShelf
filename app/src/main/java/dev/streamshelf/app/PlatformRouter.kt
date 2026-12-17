package dev.streamshelf.app

import java.net.URI
import java.util.Locale

/** Recognize video URLs before passing them to yt-dlp. */
object PlatformRouter {
    fun isCafe(raw: String): Boolean {
        val uri = parse(raw) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return uri.scheme.equals("https", true) &&
            (host == "cafe.naver.com" || host.endsWith(".cafe.naver.com") || host == "naver.me")
    }
    enum class Site { YOUTUBE, CHZZK, CIME, DIRECT, OTHER }

    fun recognize(raw: String): Site {
        val domain = parse(raw)?.host.orEmpty().lowercase(Locale.ROOT)
        return when {
            domain == "youtube.com" || domain.endsWith(".youtube.com") || domain == "youtu.be" -> Site.YOUTUBE
            domain == "chzzk.naver.com" || domain.endsWith(".chzzk.naver.com") -> Site.CHZZK
            domain == "ci.me" || domain.endsWith(".ci.me") -> Site.CIME
            isWebUrl(raw) && isDirectStream(raw) -> Site.DIRECT
            else -> Site.OTHER
        }
    }

    /** yt-dlp's CHZZK extractors expect chzzk.naver.com, not m.chzzk.naver.com. */
    fun normalizeDownloadUrl(raw: String): String =
        Regex("^https?://m\\.chzzk\\.naver\\.com(?=/|\\?|#|$)", RegexOption.IGNORE_CASE)
            .replace(raw.trim(), "https://chzzk.naver.com")

    /** Return the numeric identifier for a Chzzk VOD page, excluding live and clips. */
    fun chzzkVodId(raw: String): String? {
        if (recognize(raw) != Site.CHZZK) return null
        val path = parse(normalizeDownloadUrl(raw))?.path.orEmpty()
        return Regex("^/video/([0-9]+)/?$").matchEntire(path)?.groupValues?.get(1)
    }

    data class CimeLink(val kind: String, val id: String)
    fun cimeMediaLink(raw: String): CimeLink? {
        val uri = parse(raw) ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) ||
            (!uri.host.equals("ci.me", ignoreCase = true) && !uri.host.equals("www.ci.me", ignoreCase = true))) return null
        val match = Regex("^/(?:@[^/]+/)?(vods|clips)/([0-9]{1,16})/?$")
            .matchEntire(uri.path.orEmpty()) ?: return null
        return CimeLink(if (match.groupValues[1] == "vods") "VIDEO" else "CLIP",
            match.groupValues[2])
    }

    fun downloadValidationError(raw: String): String? {
        if (!isWebUrl(raw)) return "http 또는 https 영상 주소를 입력해 주세요."
        if (recognize(raw) == Site.CIME && cimeMediaLink(raw) == null)
            return "씨미 공개 VOD/클립 개별 주소(ci.me/@채널/vods/번호 또는 /clips/번호)를 입력해 주세요."
        if (recognize(raw) == Site.CHZZK) {
            val path = parse(raw)?.path.orEmpty().trimEnd('/')
            if (path.isBlank()) {
                return "치지직 홈페이지는 영상 주소가 아니에요. 개별 VOD 주소(chzzk.naver.com/video/영상번호)를 입력해 주세요."
            }
        }
        return null
    }

    fun isWebUrl(raw: String): Boolean {
        val uri = parse(raw) ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        return (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }

    fun isDirectStream(raw: String): Boolean {
        if (!isWebUrl(raw)) return false
        val clean = raw.trim().substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return listOf(".mp4", ".m3u8", ".mpd", ".webm", ".mkv").any { clean.endsWith(it) }
    }

    private fun parse(raw: String): URI? =
        runCatching { URI(raw.trim()) }.getOrNull()
}
