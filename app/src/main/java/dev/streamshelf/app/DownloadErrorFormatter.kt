package dev.streamshelf.app

/** Prefer the actionable cause over yt-dlp's generic wrapper traceback. */
object DownloadErrorFormatter {
    fun summarize(stderr: String?, site: PlatformRouter.Site = PlatformRouter.Site.OTHER): String {
        val raw = stderr.orEmpty()
        if (site == PlatformRouter.Site.CIME &&
            Regex("HTTP(?:Error| Error)?\\s*403|403\\s*Forbidden", RegexOption.IGNORE_CASE)
                .containsMatchIn(raw)
        ) {
            return "씨미 영상 접근 거부(HTTP 403). 공개 영상의 재생 세션이 만료되었거나 " +
                "로그인·멤버십 등 시청 권한이 필요할 수 있습니다."
        }
        if (site == PlatformRouter.Site.CHZZK &&
            raw.contains("sourceURL", ignoreCase = true) &&
            raw.contains("KeyError", ignoreCase = true)
        ) {
            return "치지직 VOD 추출 오류(sourceURL). yt-dlp에서도 보고된 오류이며, " +
                "최신 버전에서도 일부 VOD가 실패할 수 있습니다."
        }
        if (site == PlatformRouter.Site.CHZZK &&
            raw.contains("Unsupported URL", ignoreCase = true)
        ) {
            return "치지직 영상 주소를 인식하지 못했습니다. 개별 VOD 주소를 확인해 주세요."
        }
        val lines = raw.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() }.toList()
        val important = lines.lastOrNull { it.startsWith("ERROR:", ignoreCase = true) }
            ?: lines.lastOrNull {
                !it.startsWith("Traceback", ignoreCase = true) &&
                !it.startsWith("WARNING:", ignoreCase = true)
            } ?: return "다운로드가 완료되지 않았습니다. 링크나 네트워크 상태를 확인해 주세요."
        return important.replace(Regex("\\s+"), " ").take(320)
    }
}
