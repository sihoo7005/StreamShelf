package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class DownloadProgressTextTest {
    @Test fun progressHasTwoDecimalPlaces() {
        assertEquals("0.00%", DownloadProgressText.format(0))
        assertEquals("0.01%", DownloadProgressText.format(1))
        assertEquals("12.34%", DownloadProgressText.format(1234))
        assertEquals("99.99%", DownloadProgressText.format(9999))
        assertEquals("100.00%", DownloadProgressText.format(10000))
    }

    @Test fun everyPercentTokenIsNormalized() {
        assertEquals("12.00% · 구간 7.05% 다운로드",
            DownloadProgressText.normalize("12% · 구간 7.05% 다운로드"))
        assertEquals("이미 0.15% 진행", DownloadProgressText.normalize("이미 0.15% 진행"))
        assertEquals("진행 0.00% / 99.99%",
            DownloadProgressText.normalize("진행 0% / 99.99%"))
        assertEquals("진행률 계산 중", DownloadProgressText.normalize("진행률 계산 중"))
    }

    @Test fun ytDlpFloatPreservesFractionalPercent() {
        assertEquals(1234, DownloadProgressText.fromPercent(12.34f))
        assertEquals(1, DownloadProgressText.fromPercent(0.01f))
        assertEquals(9999, DownloadProgressText.fromPercent(100f))
        assertEquals(0, DownloadProgressText.fromPercent(Float.NaN))
    }
}
