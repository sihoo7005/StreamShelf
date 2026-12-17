package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class ChzzkVodResolverTest {
    @Test fun canceledLookupStopsBeforeOpeningNetwork() {
        assertThrows(InterruptedException::class.java) {
            ChzzkVodResolver.resolve("https://chzzk.naver.com/video/123", 0) {
                throw InterruptedException("cancel")
            }
        }
    }

    private val mpd = """<?xml version="1.0"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
          <Period>
            <AdaptationSet mimeType="video/mp4">
              <Representation width="1920" height="1080" bandwidth="6400000">
                <BaseURL>https://b01.pstatic.net/movie/1080.mp4?sig=ok</BaseURL>
              </Representation>
              <Representation width="1280" height="720" bandwidth="3200000">
                <BaseURL>https://b01.pstatic.net/movie/720.mp4</BaseURL>
              </Representation>
            </AdaptationSet>
            <AdaptationSet mimeType="video/mp2t">
              <Representation width="1920" height="1080" bandwidth="9000000">
                <BaseURL>https://b01.pstatic.net/hls/stream.m3u8</BaseURL>
              </Representation>
            </AdaptationSet>
            <AdaptationSet mimeType="video/mp4">
              <ContentProtection schemeIdUri="urn:example:drm"/>
              <Representation width="3840" height="2160" bandwidth="30000000">
                <BaseURL>https://b01.pstatic.net/private.mp4</BaseURL>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    @Test fun parsesProgressiveOnlyAndChoosesMatchingQuality() {
        val variants = ChzzkVodResolver.parseDashManifest(mpd, "https://apis.naver.com/test.mpd")
        assertEquals(2, variants.size)
        assertEquals(1080, ChzzkVodResolver.select(variants, 0)?.height)
        assertEquals(720, ChzzkVodResolver.select(variants, 2)?.height)
        assertNull(ChzzkVodResolver.select(variants, 3))
    }

    @Test fun sizeEstimateUsesBitrateAndDuration() {
        assertEquals(3600000000L, ChzzkVodResolver.estimatedBytes(4_000_000, 7200.0))
        assertNull(ChzzkVodResolver.estimatedBytes(0, 7200.0))
        assertNull(ChzzkVodResolver.estimatedBytes(4_000_000, -1.0))
    }

    @Test fun rejectsUntrustedMediaTargets() {
        assertFalse(ChzzkVodResolver.isAllowedMediaUrl("http://b01.pstatic.net/movie.mp4"))
        assertFalse(ChzzkVodResolver.isAllowedMediaUrl("https://localhost/movie.mp4"))
        assertFalse(ChzzkVodResolver.isAllowedMediaUrl("https://pstatic.net.evil.test/movie.mp4"))
        assertTrue(ChzzkVodResolver.isAllowedMediaUrl("https://b01.pstatic.net/movie.mp4"))
        assertTrue(ChzzkVodResolver.isAllowedMediaUrl("https://a01-g-naver-vod.akamaized.net/movie.mp4"))
        assertFalse(ChzzkVodResolver.isAllowedMediaUrl("https://evil.akamaized.net/movie.mp4"))
    }

    @Test fun standardManifestDoesNotRequireXercesFeatures() {
        val variants = ChzzkVodResolver.parseDashManifest(
            """<?xml version="1.0"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
              <Period><AdaptationSet mimeType="video/mp4">
                <Representation width="1280" height="720">
                  <BaseURL>https://a01-g-naver-vod.akamaized.net/test.mp4</BaseURL>
                </Representation>
              </AdaptationSet></Period>
            </MPD>""".trimIndent(),
            "https://apis.naver.com/neonplayer/test.mpd")
        assertEquals(1, variants.size)
        assertEquals(720, variants.single().height)
    }

    @Test fun rejectsDoctypeWithExternalEntity() {
        val malicious = """<?xml version="1.0"?>
        <!DOCTYPE root [<!ENTITY xxe SYSTEM "https://example.com/external">]>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">&xxe;</MPD>"""
        assertThrows(ChzzkVodResolver.Unavailable::class.java) {
            ChzzkVodResolver.parseDashManifest(malicious, "https://apis.naver.com/test.mpd")
        }
    }

    @Test fun doesNotReadExternalEntities() {
        val malicious = """<!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period/></MPD>"""
        assertThrows(Exception::class.java) {
            ChzzkVodResolver.parseDashManifest(malicious, "https://apis.naver.com/test.mpd")
        }
    }
}
