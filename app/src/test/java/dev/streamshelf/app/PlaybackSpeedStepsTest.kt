package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class PlaybackSpeedStepsTest {
    @Test fun allowsExactFiveHundredths() {
        assertEquals(100, PlaybackSpeedSteps.asHundredths(1f))
        assertEquals(105, PlaybackSpeedSteps.step(100, 1))
        assertEquals(95, PlaybackSpeedSteps.step(100, -1))
        assertEquals(1.25f, PlaybackSpeedSteps.asSpeed(125))
        assertEquals(2.35f, PlaybackSpeedSteps.asSpeed(235))
        assertEquals(3f, PlaybackSpeedSteps.asSpeed(300))
    }

    @Test fun clampsBothEnds() {
        assertEquals(25, PlaybackSpeedSteps.asHundredths(0f))
        assertEquals(300, PlaybackSpeedSteps.asHundredths(8f))
        assertEquals(25, PlaybackSpeedSteps.step(25, -1))
        assertEquals(300, PlaybackSpeedSteps.step(300, 1))
    }

    @Test fun sliderRoundTripsEveryStep() {
        assertEquals(55, PlaybackSpeedSteps.PROGRESS_MAX)
        for (index in 0..PlaybackSpeedSteps.PROGRESS_MAX) {
            val hundredths = PlaybackSpeedSteps.fromProgress(index)
            assertEquals(index, PlaybackSpeedSteps.toProgress(hundredths))
        }
    }

    @Test fun presetsAndManualStepsUseSameValueScale() {
        assertArrayEquals(intArrayOf(100, 125, 150, 200, 300), PlaybackSpeedSteps.presets)
        assertEquals(1.25f, PlaybackSpeedSteps.asSpeed(PlaybackSpeedSteps.fromProgress(20)))
    }
}
