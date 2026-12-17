package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class HevcChunkPlanTest {
    @Test fun windowsHaveNoGapsOrOverlaps() {
        val all = HevcChunkPlan.windows(181_500)
        assertEquals(4, all.size)
        assertEquals(0L, all.first().startMs)
        assertEquals(60_000L, all.first().endMs)
        assertEquals(180_000L, all.last().startMs)
        assertEquals(181_500L, all.last().endMs)
        for (i in 1 until all.size) assertEquals(all[i - 1].endMs, all[i].startMs)
        assertEquals(181_500L, all.sumOf { it.durationMs })
    }

    @Test fun exportsGroupThreeMinutesAndKeepPreviousCheckpoints() {
        val whole = HevcChunkPlan.exports(410_000, emptySet(), emptySet())
        assertEquals(listOf(0 to 3, 3 to 6, 6 to 7),
            whole.map { it.startIndex to it.endExclusive })
        assertTrue(whole.none { it.previouslyCompleted })
        val resumed = HevcChunkPlan.exports(
            410_000, setOf(0, 1), setOf(3 to 6))
        assertEquals(listOf(0 to 1, 1 to 2, 2 to 3, 3 to 6, 6 to 7),
            resumed.map { it.startIndex to it.endExclusive })
        assertEquals(listOf(true, true, false, true, false),
            resumed.map { it.previouslyCompleted })
        assertEquals(410_000L, resumed.sumOf { it.durationMs })
    }

    @Test fun boundedBufferUsesApproximateMinuteOfBytes() {
        assertEquals(10, HevcChunkPlan.BUFFER_SLOTS)
        assertEquals(8L * 1024 * 1024,
            HevcChunkPlan.bufferPageBytes(600L * 1024 * 1024, 600_000))
        assertEquals(2L * 1024 * 1024, HevcChunkPlan.bufferPageBytes(100_000, 600_000))
        assertEquals(8L * 1024 * 1024,
            HevcChunkPlan.bufferPageBytes(100L * 1024 * 1024 * 1024, 600_000))
        assertEquals(4, HevcChunkPlan.PREFETCH_AHEAD)
        assertEquals(80L * 1024 * 1024,
            HevcChunkPlan.MAX_BUFFER_PAGE_BYTES * HevcChunkPlan.BUFFER_SLOTS)
    }

    @Test fun exactMinuteHasSingleWindow() {
        val w = HevcChunkPlan.windows(60_000)
        assertEquals(1, w.size)
        assertEquals(60_000L, w.single().durationMs)
    }

    @Test fun targetBitrateIsLessThanSourceForTypicalVideo() {
        assertEquals(5_200_000, HevcChunkPlan.targetBitrate(8_000_000, 1080))
        assertEquals(2_600_000, HevcChunkPlan.targetBitrate(4_000_000, 720))
    }

    @Test fun fastAvcUsesSeparateModeAndBoundedBitrate() {
        assertEquals(6_800_000, FastCompression.bitrate(8_000_000, 1080))
        assertEquals(500_000, FastCompression.bitrate(100_000, 720))
        assertEquals(14_000_000, FastCompression.bitrate(100_000_000, 1080))
        assertTrue(DownloadService.isChunkMode(DownloadService.MODE_H264))
        assertFalse(DownloadService.isChunkMode(DownloadService.MODE_H264_FULL))
        assertTrue(DownloadService.isFastMode(DownloadService.MODE_H264_FULL))
        assertFalse(DownloadService.isFastMode(DownloadService.MODE_HEVC))
    }

    @Test fun rejectsZeroAndOversizedWork() {
        assertThrows(IllegalArgumentException::class.java) { HevcChunkPlan.windows(0) }
        assertThrows(IllegalArgumentException::class.java) { HevcChunkPlan.windows(9L * 24 * 3600_000) }
    }
}
