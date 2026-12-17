package dev.streamshelf.app

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.*
import org.junit.Test

class YoutubeLiveTest {
    @Test fun onlyIntersectingFragments() {
        val longLive = ChzzkSectionPlan.parse("*982:06:42-982:06:50")!!
        assertEquals(707120L..707121L, YoutubeLive.plan(longLive,5,707122))
        assertEquals(0L..0L, YoutubeLive.plan(ChzzkSectionPlan.Window(0,5),5,1))
        assertEquals(36L..95L, YoutubeLive.plan(ChzzkSectionPlan.Window(180,480),5,96))
        assertEquals(1L..3L, YoutubeLive.plan(ChzzkSectionPlan.Window(7,16),5,12))
    }

    @Test fun neverWaitForFuture() {
        assertThrows(LiveError::class.java) { YoutubeLive.plan(ChzzkSectionPlan.Window(5,11),5,2) }
        assertThrows(LiveError::class.java) { YoutubeLive.plan(ChzzkSectionPlan.Window(5,11),0,2) }
    }

    @Test fun invalidFragmentStopsSave() {
        assertThrows(LiveError::class.java) {
            YoutubeLive.append(byteArrayOf(1,2,3),true,0,ByteArrayOutputStream())
        }
    }

    private val track = YoutubeLive.Track("https://a.googlevideo.com/live?x=1", "test", 5)
    private class Reply(url: URL, val code: Int, val next: String? = null) : HttpURLConnection(url) {
        var released = false
        override fun getResponseCode() = code
        override fun getHeaderField(name: String?) = when (name) {
            "Location" -> next
            "X-Sequence-Num" -> "42"
            else -> null
        }
        override fun disconnect() { released = true }
        override fun connect() {}
        override fun usingProxy() = false
    }

    @Test fun redirectKeepsHeadAndGetAndReleasesConnections() {
        for (seq in listOf(null, 42L)) {
            val calls = mutableListOf<Reply>()
            YoutubeLive({ false }) { url ->
                when (calls.size) {
                    0 -> Reply(url,302,"https://b.googlevideo.com/new?x=2")
                    1 -> Reply(url,307,"/video?sq=42")
                    else -> Reply(url,200)
                }.also { calls.add(it) }
            }.use { live ->
                assertEquals("https://b.googlevideo.com/video?sq=42", live.request(track,seq) { it.url.toString() })
            }
            assertEquals(3,calls.size)
            assertTrue(calls.all { it.released && it.requestMethod == (if (seq == null) "HEAD" else "GET") })
        }
    }

    @Test fun rejectMissingOrUntrustedRedirect() {
        for (next in listOf(null, "http://b.googlevideo.com/a", "https://a.googlevideo.com.example.org/x")) {
            var calls = 0
            YoutubeLive({ false }) { calls++; Reply(it,302,next) }.use { live ->
                assertThrows(LiveError::class.java) { live.request(track,null) {} }
            }
            assertEquals(1,calls)
        }
    }

    @Test fun rejectLoopAndWrongSequence() {
        var calls = 0
        YoutubeLive({ false }) { calls++; Reply(it,302,"/again") }.use { live ->
            assertThrows(LiveError::class.java) { live.request(track,42) {} }
        }
        assertEquals(6,calls)
        YoutubeLive({ false }) { Reply(it,if (it.path=="/live") 302 else 200,"/other") }.use { live ->
            assertThrows(LiveError::class.java) { live.request(track,41) {} }
        }
    }
}
