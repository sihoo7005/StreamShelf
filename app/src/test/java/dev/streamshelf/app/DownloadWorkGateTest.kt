package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class DownloadWorkGateTest {
    @Test fun cleanupAndDownloadAreMutuallyExclusive() {
        try {
            assertTrue(DownloadWorkGate.beginDownload())
            assertFalse(DownloadWorkGate.beginCleanup())
            DownloadWorkGate.endDownload()

            assertTrue(DownloadWorkGate.beginCleanup())
            assertFalse(DownloadWorkGate.beginDownload())
            assertFalse(DownloadWorkGate.beginCleanup())
            DownloadWorkGate.endCleanup()

            assertTrue(DownloadWorkGate.beginDownload())
            assertTrue(DownloadWorkGate.isBusy())
        } finally {
            DownloadWorkGate.endDownload()
            DownloadWorkGate.endCleanup()
        }
        assertFalse(DownloadWorkGate.isBusy())
    }
}
