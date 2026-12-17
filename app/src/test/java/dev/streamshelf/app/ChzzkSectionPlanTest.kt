package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class ChzzkSectionPlanTest {
    @Test fun acceptsEditorFormat() {
        assertEquals(
            ChzzkSectionPlan.Window(10L, 80L),
            ChzzkSectionPlan.parse("*00:00:10-00:01:20")
        )
        assertEquals(
            ChzzkSectionPlan.Window(3_600L, 3_675L),
            ChzzkSectionPlan.parse("*01:00:00-01:01:15")
        )
    }

    @Test fun rejectsMalformedAndInvalidRanges() {
        listOf(
            "00:00:10-00:00:20", "*01:30-02:00",
            "*00:00:20-00:00:10", "*00:00:20-00:00:20",
            "*00:60:00-01:00:00", "*00:00:00-00:99:00",
            "*00:00:00-00:00:00"
        ).forEach { assertNull(it, ChzzkSectionPlan.parse(it)) }
    }

    @Test fun validatesEndWithinOriginalLength() {
        assertEquals(2, ChzzkSectionPlan.parseAll(listOf(
            "*00:00:05-00:00:25",
            "*00:00:30-00:00:45"
        ), 60.0).size)
        assertThrows(IllegalArgumentException::class.java) {
            ChzzkSectionPlan.parseAll(listOf("*00:00:15-00:01:10"), 60.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ChzzkSectionPlan.parseAll(listOf("*00:01:00-00:01:01"), 60.0)
        }
    }

    @Test fun usesStreamCopyWithoutForcedKeyframes() {
        val args = ChzzkSectionPlan.ffmpegArgs(
            "https://example.com/video.mp4",
            ChzzkSectionPlan.Window(70L, 130L),
            "/tmp/output.mp4"
        )
        assertEquals("copy", args[args.indexOf("-c") + 1])
        assertEquals("00:01:10", args[args.indexOf("-ss") + 1])
        assertEquals("60", args[args.indexOf("-t") + 1])
        assertFalse(args.contains("-force_key_frames"))
        assertFalse(args.contains("-c:v"))
    }

    @Test fun longTimeSelectionUsesThreeParallelWorkers() {
        val windows = ChzzkSectionPlan.parallelSlices(
            ChzzkSectionPlan.Window(90L, 270L))
        assertEquals(listOf(
            ChzzkSectionPlan.Window(90L, 150L),
            ChzzkSectionPlan.Window(150L, 210L),
            ChzzkSectionPlan.Window(210L, 270L)
        ), windows)
        assertEquals(180L, windows.sumOf { it.durationSeconds })
    }

    @Test fun mediumSelectionUsesTwoWorkersAndShortRemainsSingle() {
        assertEquals(2, ChzzkSectionPlan.parallelSlices(
            ChzzkSectionPlan.Window(10L, 80L)).size)
        assertEquals(1, ChzzkSectionPlan.parallelSlices(
            ChzzkSectionPlan.Window(10L, 30L)).size)
    }

    @Test fun splitPreservesAllSecondsWithoutOverlaps() {
        for (duration in listOf(1L, 10L, 44L, 45L, 89L, 90L, 121L, 599L)) {
            val selection = ChzzkSectionPlan.Window(101L, 101L + duration)
            val parts = ChzzkSectionPlan.parallelSlices(selection)
            assertEquals(selection.startSeconds, parts.first().startSeconds)
            assertEquals(selection.endSeconds, parts.last().endSeconds)
            assertEquals(duration, parts.sumOf { it.durationSeconds })
            for (i in 0 until parts.size - 1)
                assertEquals(parts[i].endSeconds, parts[i + 1].startSeconds)
        }
    }

    @Test fun concatUsesStreamCopyAndNoReencoding() {
        val args = ChzzkSectionPlan.concatArgs("/tmp/files.txt", "/tmp/joined.mp4")
        assertEquals("copy", args[args.indexOf("-c") + 1])
        assertEquals("concat", args[args.indexOf("-f") + 1])
        assertFalse(args.contains("-force_key_frames"))
        assertFalse(args.contains("-c:v"))
    }
}
