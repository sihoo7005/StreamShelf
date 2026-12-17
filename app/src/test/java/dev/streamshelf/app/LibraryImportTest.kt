package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.IOException

class LibraryImportTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun duplicatesKeepBothFiles() {
        val original = temp.newFile("clip.mp4").apply { writeText("first") }
        val result = LibraryImport.copy(temp.root, "clip.MP4", 3, "new".byteInputStream())
        assertEquals("clip (2).mp4", result.name)
        assertEquals("first", original.readText())
        assertEquals("new", result.readText())
    }

    @Test fun failedCopiesLeaveNoPartialMedia() {
        for (expected in listOf(0L, 10L)) {
            assertThrows(IllegalStateException::class.java) {
                LibraryImport.copy(temp.root, "song.m4a", expected, ByteArray(0).inputStream())
            }
        }
        assertThrows(IllegalStateException::class.java) {
            LibraryImport.copy(temp.root, "song.m4a", 10, ByteArray(8).inputStream())
        }
        assertThrows(IOException::class.java) {
            LibraryImport.copy(temp.root, "bad.mp4", -1, object: InputStream() {
                override fun read(): Int = throw IOException()
            })
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun audioAndNamesStayInsideLibrary() {
        val target = LibraryImport.copy(temp.root, "../a:b.ogg", -1, "abc".byteInputStream())
        assertTrue(MediaFiles.isAudio(target))
        assertEquals(temp.root, target.canonicalFile.parentFile)
        assertFalse(target.name.startsWith("."))
        assertThrows(IllegalArgumentException::class.java) { LibraryImport.unique(temp.root, "a.txt") }
    }
}
