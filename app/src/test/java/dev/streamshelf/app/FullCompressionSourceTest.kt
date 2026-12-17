package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class FullCompressionSourceTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun exactRequestFindsOriginalAndRejectsChangedFile() {
        val root = folder.newFolder("videos")
        val index = folder.newFolder("index")
        val source = File(root, "original.mp4").apply { writeText("original") }
        val settings = WorkSessionInfo.Settings("https://example.com/video", 2, 5, emptyList(), outputHeight = 720)
        FullCompressionSource.save(index, root, settings, source, true)
        assertEquals(FullCompressionSource.Source(source, true), FullCompressionSource.load(index, root, settings))
        assertNull(FullCompressionSource.load(index, root, settings.copy(outputHeight = 480)))
        source.appendText("changed")
        try { FullCompressionSource.load(index, root, settings); fail("changed original was accepted") }
        catch (_: IOException) { }
        FullCompressionSource.clear(index, settings)
        assertNull(FullCompressionSource.load(index, root, settings))
    }
}
