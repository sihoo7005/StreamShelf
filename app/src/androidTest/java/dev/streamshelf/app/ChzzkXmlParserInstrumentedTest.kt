package dev.streamshelf.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Runs against the real Android framework XML parser rather than desktop JVM. */
@RunWith(AndroidJUnit4::class)
class ChzzkXmlParserInstrumentedTest {
    @Test fun dashManifestParsesOnAndroid() {
        val xml = """<?xml version="1.0"?>
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011">
              <Period><AdaptationSet mimeType="video/mp4">
                <Representation width="1920" height="1080">
                  <BaseURL>https://a01-g-naver-vod.akamaized.net/sample.mp4</BaseURL>
                </Representation>
              </AdaptationSet></Period>
            </MPD>""".trimIndent()
        val variants = ChzzkVodResolver.parseDashManifest(xml, "https://apis.naver.com/test.mpd")
        assertEquals(1080, variants.single().height)
    }
}
