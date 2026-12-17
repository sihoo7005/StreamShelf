package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class CimeHlsTest {
    private val master = """#EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1280x720
        720/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080
        1080/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=190000,RESOLUTION=284x160
        160/index.m3u8
    """.trimIndent()
    private val playlist = """#EXTM3U
        #EXT-X-MAP:URI="init.mp4"
        #EXTINF:10.0,
        seg1.m4s
        #EXTINF:10.0,
        seg2.m4s
        #EXT-X-ENDLIST
    """.trimIndent()

    @Test fun choosesCeilingInsteadOfAlwaysHighest() {
        val variants = CimeHls.master(master, "https://streaming.cf.ci.me/vod/master.m3u8")
        assertEquals(1080, CimeHls.choose(variants, 0)?.height)
        assertEquals(720, CimeHls.choose(variants, 2)?.height)
        assertEquals(160, CimeHls.choose(variants, 4)?.height)
    }

    @Test fun parsesAllCompleteSegmentsAndEstimatesBytes() {
        val p = CimeHls.media(playlist, "https://streaming.cf.ci.me/vod/720/index.m3u8")
        assertEquals("https://streaming.cf.ci.me/vod/720/init.mp4", p.initialization)
        assertEquals(2, p.segments.size)
        assertEquals(20.0, p.durationSeconds, 0.00001)
        assertEquals(7_500_000L, CimeHls.estimateBytes(p, 3_000_000))
    }

    @Test fun rejectsEncryptedAndUnsupportedHls() {
        for (bad in listOf(
            "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"",
            "#EXT-X-BYTERANGE:900@0",
            "#EXT-X-PART:DURATION=1,URI=\"part.m4s\"",
            "#EXT-X-DISCONTINUITY"
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                CimeHls.media("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\n$bad\n#EXTINF:5,\nseg.m4s\n",
                    "https://streaming.cf.ci.me/test.m3u8")
            }
        }
    }

    @Test fun validatesMissingAndMalformedDurations() {
        assertThrows(IllegalArgumentException::class.java) {
            CimeHls.media("#EXTM3U\n#EXT-X-MAP:URI=\"init.mp4\"\nseg.m4s",
                "https://streaming.cf.ci.me/test.m3u8")
        }
    }
}
