package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChzzkResumePreviewTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun previewUsesTheSameFileAndPreservesLaterRangeMarkers() {
        val dir = folder.newFolder(".chzzk-resume-test")
        val video = File(dir, ChzzkResumePreview.VIDEO).apply { writeText("first-later") }
        val marker = File(dir, "2.done").apply { writeText("done") }
        ChzzkResumePreview.publish(dir, "테스트", 5)
        assertEquals(5L, ChzzkResumePreview.bytes(video))
        assertEquals("테스트", ChzzkResumePreview.title(video))
        assertEquals("first-later", video.readText())
        assertTrue(marker.isFile)
        assertTrue(MediaFiles.isPartialVideo(video))
        assertEquals(5L, MediaFiles.displaySize(video))
    }

    @Test fun refusesPreviewLargerThanAvailableFile() {
        val dir = folder.newFolder(".chzzk-resume-short")
        val video = File(dir, ChzzkResumePreview.VIDEO).apply { writeText("abc") }
        assertThrows(IllegalArgumentException::class.java) { ChzzkResumePreview.publish(dir, "x", 4) }
        assertNull(ChzzkResumePreview.bytes(video))
    }
}
