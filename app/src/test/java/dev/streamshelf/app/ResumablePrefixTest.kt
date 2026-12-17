package dev.streamshelf.app

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumablePrefixTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun savesOneCopyAndRestoresExactPrefix() {
        val dir = folder.newFolder("resume")
        val original = File(dir, "video.part").apply { writeText("first part and later bytes") }
        val preview = File(folder.root, "partial.mp4").apply { writeText("first part") }
        File(dir, "0.done").createNewFile()
        File(dir, "2.done").createNewFile()
        ResumablePrefix.commit(dir, preview, preview.length(), original, 1)
        assertTrue(File(dir, "0.done").exists())
        assertFalse(File(dir, "2.done").exists())
        assertFalse(original.exists())
        ResumablePrefix.restore(dir, original, folder.root)
        assertEquals("first part", original.readText())
        assertFalse(preview.exists())
        original.appendText(" and new data")
        assertEquals("first part and new data", original.readText())
    }

    @Test fun rejectsModifiedPreviewWithoutDeletingIt() {
        val dir = folder.newFolder("resume")
        val original = File(dir, "video.part").apply { writeText("original") }
        val preview = File(folder.root, "partial.mp4").apply { writeText("original") }
        ResumablePrefix.commit(dir, preview, preview.length(), original, 1)
        preview.writeText("modified")
        assertThrows(IOException::class.java) { ResumablePrefix.restore(dir, original, folder.root) }
        assertEquals("modified", preview.readText())
        assertFalse(original.exists())
    }

    @Test fun missingRecordKeepsOriginal() {
        val dir = folder.newFolder("resume")
        val original = File(dir, "video.part").apply { writeText("original") }
        ResumablePrefix.restore(dir, original, folder.root)
        assertEquals("original", original.readText())
    }
}
