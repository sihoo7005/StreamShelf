package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UnknownProgressTest {
    @Test fun reportsFfmpegBytesAndTime() {
        assertEquals("다운로드 진행 중 · 받은 용량 1024KiB · 00:01:23.40",
            DownloadProgressText.unknownProgress("size=    1024KiB time=00:01:23.40 bitrate=1000kbits/s"))
    }
    @Test fun reportsYtDlpBytesAndSpeedWithoutLeakingOtherOutput() {
        assertEquals("다운로드 진행 중 · 받은 용량 12.34MiB · 1.50MiB/s",
            DownloadProgressText.unknownProgress("[download] 12.34MiB at 1.50MiB/s (frag 10)"))
        assertNull(DownloadProgressText.unknownProgress("[download] 12.3% of 1GiB ETA 00:12"))
        assertNull(DownloadProgressText.unknownProgress("[download] Downloading https://example.com/secret"))
    }
}
