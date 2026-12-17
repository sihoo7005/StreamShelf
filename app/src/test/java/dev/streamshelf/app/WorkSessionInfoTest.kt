package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkSessionInfoTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun settingsRoundTripAndInvalidRecordsAreRejected() {
        val dir = folder.newFolder()
        val settings = WorkSessionInfo.Settings("https://example.com/video", 2, 4, listOf("00:10-00:20"), outputHeight = 720)
        WorkSessionInfo.save(dir, settings)
        assertEquals(settings, WorkSessionInfo.load(dir))
        File(dir, "work-session.properties").writeText("quality=99\nmode=1\nurl=https://example.com\n")
        assertNull(WorkSessionInfo.load(dir))
    }
}
