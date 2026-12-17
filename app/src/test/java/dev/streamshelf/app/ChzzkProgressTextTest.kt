package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class ChzzkProgressTextTest {
    @Test fun formatsKnownProgressWithLiteralPercent() {
        assertEquals("37.00% · 1.5 MB 받음",
            ChzzkProgressText.message(37, 1572864, true))
    }

    @Test fun formatsUnknownTotal() {
        assertEquals("1.5 MB 받음 · 전체 크기 미확인",
            ChzzkProgressText.message(0, 1572864, false))
    }

    @Test fun worksInNonEnglishLocale() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("99.00% · 2.5 MB 받음",
                ChzzkProgressText.message(99, 2621440, true))
        } finally {
            Locale.setDefault(before)
        }
    }
}
