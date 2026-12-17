package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerGestureMathTest {
    @Test fun panIsLimitedToVisibleZoomedSurface() {
        assertEquals(0f, PlayerGestureMath.clampPan(100f, 900, 1f), 0.001f)
        assertEquals(450f, PlayerGestureMath.clampPan(999f, 900, 2f), 0.001f)
        assertEquals(-450f, PlayerGestureMath.clampPan(-999f, 900, 2f), 0.001f)
        assertEquals(100f, PlayerGestureMath.clampPan(100f, 900, 2f), 0.001f)
    }

    @Test fun doubleTapSeekRespectsStartEndAndUnknownDuration() {
        assertEquals(0L, PlayerGestureMath.seekTarget(2_000L, 100_000L, -10))
        assertEquals(100_000L, PlayerGestureMath.seekTarget(96_000L, 100_000L, 10))
        assertEquals(55_000L, PlayerGestureMath.seekTarget(45_000L, 100_000L, 10))
        assertEquals(56_000L, PlayerGestureMath.seekTarget(45_000L, -1L, 11))
    }
}
