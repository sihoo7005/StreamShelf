package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformRouterTest {
    @Test fun recognizesCafeHostsWithoutAcceptingLookalikes() {
        assertTrue(PlatformRouter.isCafe("https://m.cafe.naver.com/cafes/123/articles/456"))
        assertTrue(PlatformRouter.isCafe("https://naver.me/example"))
        assertFalse(PlatformRouter.isCafe("https://cafe.naver.com.evil.example/a"))
        assertFalse(PlatformRouter.isCafe("http://cafe.naver.com/a"))
    }
    @Test fun acceptsHttpAndHttpsUrls() {
        assertTrue(PlatformRouter.isWebUrl("https://www.youtube.com/watch?v=abc"))
        assertTrue(PlatformRouter.isWebUrl("http://example.org/video.mp4"))
        assertTrue(PlatformRouter.isWebUrl(" HTTPS://example.org/ "))
    }

    @Test fun rejectsUnsupportedAndMalformedUrls() {
        listOf("", "hello", "file:///sdcard/video.mp4", "javascript:alert(1)",
            "https:///missing-host", "https://bad host/video.mp4").forEach {
            assertFalse("Accepted unexpected URL: $it", PlatformRouter.isWebUrl(it))
        }
    }

    @Test fun detectsPlatformsOnlyByHostname() {
        assertEquals(PlatformRouter.Site.YOUTUBE,
            PlatformRouter.recognize("https://m.youtube.com/watch?v=123"))
        assertEquals(PlatformRouter.Site.YOUTUBE,
            PlatformRouter.recognize("https://youtu.be/123"))
        assertEquals(PlatformRouter.Site.CHZZK,
            PlatformRouter.recognize("https://chzzk.naver.com/video/123"))
        assertEquals(PlatformRouter.Site.CHZZK,
            PlatformRouter.recognize("https://m.chzzk.naver.com/video/123"))
        assertEquals(PlatformRouter.Site.CIME,
            PlatformRouter.recognize("https://ci.me/@streamer/vods/77784"))
        assertEquals(PlatformRouter.Site.OTHER,
            PlatformRouter.recognize("https://youtube.com.attacker.example/video"))
        assertEquals(PlatformRouter.Site.OTHER,
            PlatformRouter.recognize("https://ci.me.attacker.example/@streamer/vods/77784"))
    }

    @Test fun chzzkHomepagesExplainWhyDownloadIsUnavailable() {
        for (url in listOf("https://chzzk.naver.com/", "https://m.chzzk.naver.com/",
            "https://m.chzzk.naver.com")) {
            assertTrue(PlatformRouter.downloadValidationError(url)!!.contains("개별 VOD"))
        }
        assertEquals(null, PlatformRouter.downloadValidationError(
            "https://m.chzzk.naver.com/video/15779422"))
    }

    @Test fun mobileChzzkVodNormalizesToSupportedHost() {
        assertEquals("https://chzzk.naver.com/video/15779422?foo=bar",
            PlatformRouter.normalizeDownloadUrl("https://m.chzzk.naver.com/video/15779422?foo=bar"))
        assertEquals("https://chzzk.naver.com/video/123",
            PlatformRouter.normalizeDownloadUrl("https://chzzk.naver.com/video/123"))
        assertEquals("https://m.chzzk.naver.com.attacker.example/video/123",
            PlatformRouter.normalizeDownloadUrl("https://m.chzzk.naver.com.attacker.example/video/123"))
    }

    @Test fun validatesPublicCimeVodsAndClips() {
        assertEquals("VIDEO", PlatformRouter.cimeMediaLink("https://ci.me/@hebi/vods/76667")?.kind)
        assertEquals("76667", PlatformRouter.cimeMediaLink("https://ci.me/@hebi/vods/76667")?.id)
        assertEquals("CLIP", PlatformRouter.cimeMediaLink("https://ci.me/@hebi/clips/1234")?.kind)
        assertEquals(null, PlatformRouter.downloadValidationError("https://WWW.CI.ME/@hebi/vods/76667"))
        assertEquals("76667", PlatformRouter.cimeMediaLink("https://CI.ME/@hebi/vods/76667")?.id)
        assertEquals(null, PlatformRouter.cimeMediaLink("https://CI.ME.attacker.example/vods/123"))
        assertEquals(null, PlatformRouter.cimeMediaLink("https://evil.example/vods/123"))
        assertEquals(null, PlatformRouter.cimeMediaLink("https://ci.me/@hebi/vods/abc"))
        assertTrue(PlatformRouter.downloadValidationError("https://ci.me/")!!.contains("개별"))
        assertEquals(null, PlatformRouter.downloadValidationError("https://ci.me/@hebi/vods/76667"))
    }

    @Test fun recognizesDirectStreamsWithQueryStrings() {
        for (extension in listOf("mp4", "m3u8", "mpd", "mkv", "webm")) {
            val url = "https://cdn.example.org/video.$extension?token=temporary"
            assertTrue(url, PlatformRouter.isDirectStream(url))
            assertEquals(PlatformRouter.Site.DIRECT, PlatformRouter.recognize(url))
        }
        assertFalse(PlatformRouter.isDirectStream("https://example.org/watch?id=1"))
        assertFalse(PlatformRouter.isDirectStream("file:///tmp/video.mp4"))
    }
}
