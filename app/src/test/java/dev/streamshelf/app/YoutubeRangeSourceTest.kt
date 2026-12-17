package dev.streamshelf.app

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class YoutubeRangeSourceTest {
    private fun read(address: String, from: Int, to: Int): ByteArray {
        val conn = URL(address).openConnection() as HttpURLConnection
        try {
            conn.setRequestProperty("Range", "bytes=$from-$to")
            assertEquals(206, conn.responseCode)
            assertEquals("bytes $from-$to/1800000", conn.getHeaderField("Content-Range"))
            return conn.inputStream.use { it.readBytes() }
        } finally { conn.disconnect() }
    }

    @Test fun exactBytesAcrossPageAndSeek() {
        val data = ByteArray(1800000) { (it % 251).toByte() }
        val track = YoutubeRangeSource.Track(data.size.toLong()) { a, b ->
            data.copyOfRange(a.toInt(), b.toInt()+1)
        }
        YoutubeRangeSource(listOf(track, track)) { false }.use { source ->
            for (i in 0..1) {
                for ((start, end) in listOf(1799900 to 1799999, 523900 to 525000, 0 to 100)) {
                    assertArrayEquals(data.copyOfRange(start, end+1), read(source.address(i), start, end))
                }
            }
        }
    }

    @Test fun sharedWorkerLimitAndCache() {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val track = YoutubeRangeSource.Track(1800000) { a, b ->
            val n = active.incrementAndGet()
            peak.updateAndGet { maxOf(n, it) }
            Thread.sleep(40)
            active.decrementAndGet()
            ByteArray((b-a+1).toInt())
        }
        YoutubeRangeSource(listOf(track, track)) { false }.use { source ->
            val audio = java.util.concurrent.FutureTask { read(source.address(1), 350000, 1799999) }
            Thread(audio).start()
            read(source.address(0), 524288, 1799999)
            assertEquals(1450000, audio.get().size)
            assertTrue(peak.get() in 2..5)
            val previous = source.received.get()
            read(source.address(0), 524288, 524300)
            assertEquals(previous, source.received.get())
        }
    }

    @Test fun retriesInterruptedAndShortReadsWithoutCachingBrokenBytes() {
        val attempts = AtomicInteger()
        val track = YoutubeRangeSource.Track(1800000) { a, b ->
            when (attempts.incrementAndGet()) {
                1 -> throw java.io.EOFException()
                2 -> ByteArray(1)
                else -> ByteArray((b-a+1).toInt()) { 7 }
            }
        }
        YoutubeRangeSource(listOf(track)) { false }.use { source ->
            assertArrayEquals(ByteArray(101) { 7 }, read(source.address(0), 0, 100))
            assertEquals(3, attempts.get())
            assertEquals(524288L, source.received.get())
        }
    }
}
