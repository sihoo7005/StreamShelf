package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadErrorFormatterTest {
    @Test fun chzzkExtractorErrorIsExplained() {
        val raw = "ERROR: 15779422: An extractor error has occurred. (caused by KeyError('sourceURL'))"
        val label = DownloadErrorFormatter.summarize(raw, PlatformRouter.Site.CHZZK)
        assertTrue(label.contains("치지직 VOD 추출 오류"))
        assertTrue(!label.contains("please report"))
    }

    @Test fun chzzkUnsupportedLinkIsExplained() {
        val label = DownloadErrorFormatter.summarize(
            "ERROR: Unsupported URL: https://m.chzzk.naver.com/",
            PlatformRouter.Site.CHZZK)
        assertTrue(label.contains("개별 VOD 주소"))
    }

    @Test fun explainsCiMeForbiddenWithoutClaimingIntegrationMissing() {
        val error = "ERROR: [generic] 77784: Unable to download webpage: HTTP Error 403: Forbidden"
        assertTrue(
            DownloadErrorFormatter.summarize(error, PlatformRouter.Site.CIME)
                .contains("씨미 영상 접근 거부")
        )
        assertEquals(
            error,
            DownloadErrorFormatter.summarize(error, PlatformRouter.Site.OTHER)
        )
    }

    @Test fun selectsRealErrorAfterOldVersionWarning() {
        val stderr = """
            WARNING: Your yt-dlp version (2025.11.12) is older than 90 days!
            It is strongly recommended to always use the latest version.
            ERROR: [generic] Example video could not be downloaded
        """.trimIndent()
        assertEquals(
            "ERROR: [generic] Example video could not be downloaded",
            DownloadErrorFormatter.summarize(stderr)
        )
    }

    @Test fun doesNotTreatOldVersionWarningAloneAsFailureReason() {
        assertTrue(DownloadErrorFormatter.summarize(
            "WARNING: Your yt-dlp version is older than 90 days"
        ).startsWith("다운로드가 완료되지"))
    }

    @Test fun usesLastNonWarningLineWhenThereIsNoErrorPrefix() {
        assertEquals(
            "Connection timed out",
            DownloadErrorFormatter.summarize("WARNING: obsolete\nConnection timed out")
        )
    }
}
