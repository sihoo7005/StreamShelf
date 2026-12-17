package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class TimeRangesTest {
    @Test fun acceptsMinuteAndHourNotation() {
        assertEquals(90L, TimeRanges.parse("01:30"))
        assertEquals(3670L, TimeRanges.parse("01:01:10"))
        assertEquals("*00:00:10-00:01:20", TimeRanges.section("00:10", "01:20"))
    }

    @Test fun fixedThreePartTimeFromDigitFieldsWorks() {
        assertEquals(3_723L, TimeRanges.parse("01:02:03"))
        assertEquals("*01:02:03-02:04:05",
            TimeRanges.section("01:02:03", "02:04:05"))
        assertEquals("*00:00:00-00:00:01",
            TimeRanges.section("00:00:00", "00:00:01"))
        assertNull(TimeRanges.section("00:60:00", "01:00:00"))
        assertNull(TimeRanges.section("00:00:00", "00:00:60"))
    }

    @Test fun rejectsInvalidOrReversedTimes() {
        listOf("", "4", "00:60", "00:00:80", "-01:20", "x:00", "00:").forEach {
            assertNull(TimeRanges.parse(it))
        }
        assertNull(TimeRanges.section("02:00", "01:00"))
        assertNull(TimeRanges.section("00:00", "00:00"))
    }
}
