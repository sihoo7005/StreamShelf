package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class ChzzkDownloadMathTest {
    @Test fun acceptsRealRangeResponse() {
        assertEquals(
            ChzzkDownloadMath.ContentRange(0, 0, 35312000000L),
            ChzzkDownloadMath.parseContentRange("bytes 0-0/35312000000")
        )
        assertEquals(ChzzkDownloadMath.ContentRange(33554432, 67108863, 8000000000L),
            ChzzkDownloadMath.parseContentRange("bytes 33554432-67108863/8000000000"))
    }

    @Test fun rejectsUnexpectedOrOverflowRanges() {
        for (s in listOf("bytes */10", "bytes 0-100/100", "bytes 9-3/100",
                         "bytes 0-0/0", "bytes 0-0/*", "bytes 0-0/99999999999999999999999",
                         "bytes 0-0/100 junk")) {
            assertNull(ChzzkDownloadMath.parseContentRange(s))
        }
    }

    @Test fun progressIsClampedBeforeCompletion() {
        assertEquals(0, ChzzkDownloadMath.percent(12, null))
        assertEquals(25, ChzzkDownloadMath.percent(250, 1000))
        assertEquals(99, ChzzkDownloadMath.percent(1000, 1000))
        assertEquals(0, ChzzkDownloadMath.percentHundredths(10, null))
        assertEquals(9_999, ChzzkDownloadMath.percentHundredths(1000, 1000))
    }

    @Test fun fractionalProgressForVeryLargeVod() {
        val total = 20L * 1024 * 1024 * 1024
        val received = 32L * 1024 * 1024
        assertEquals(0, ChzzkDownloadMath.percent(received, total))
        assertEquals(15, ChzzkDownloadMath.percentHundredths(received, total))
        val status = ChzzkProgressText.transferStatus(0, received, 3_500_000.0,
            total, true, 0L, true, 15)
        assertTrue(status.contains("0.15%"))
        assertTrue(status.contains("32.0 MB"))
        assertTrue(status.contains("병렬"))
    }

    @Test fun statusReflectsBytesEvenWhenPercentDoesNotChange() {
        val before = ChzzkProgressText.transferStatus(0, 1_000_000, 128_000.0,
            10_000_000_000L, true, 1, true)
        val after = ChzzkProgressText.transferStatus(0, 2_000_000, 128_000.0,
            10_000_000_000L, true, 1, true)
        assertTrue(before.contains("0.00%"))
        assertNotEquals(before, after)
        assertTrue(after.contains("병렬"))
    }

    @Test fun idleStatusAndUnknownTotal() {
        val status = ChzzkProgressText.transferStatus(0, 5_000_000, 0.0,
            null, false, 7, false)
        assertTrue(status.contains("서버 응답 대기 7초"))
        assertFalse(status.contains("0%"))
    }
}
