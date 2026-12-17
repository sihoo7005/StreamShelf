package dev.streamshelf.app

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CimePrefixStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun resumesByteExactPrefixAndKeepsLaterCachedParts() {
        val dir = folder.newFolder("resume")
        File(dir, "segment-000000").writeText("init")
        File(dir, "segment-000001").writeText("first")
        val later = File(dir, "segment-000003").apply { writeText("later") }
        val preview = File(folder.root, "partial.mp4").apply { writeText("initfirst") }
        CimePrefixStore.save(dir, preview, 2, null)
        assertFalse(File(dir, "segment-000000").exists())
        assertTrue(later.exists())
        val stored = CimePrefixStore.load(dir, folder.root, 4)!!
        val output = File(dir, "working")
        CimePrefixStore.copyTo(stored, output)
        output.appendText("second")
        assertEquals("initfirstsecond", output.readText())
        assertTrue(preview.exists())
    }

    @Test fun refusesModifiedPrefixWithoutDeletingIt() {
        val dir = folder.newFolder("resume")
        val preview = File(folder.root, "partial.mp4").apply { writeText("first") }
        CimePrefixStore.save(dir, preview, 2, null)
        preview.writeText("other")
        assertThrows(IOException::class.java) { CimePrefixStore.load(dir, folder.root, 4) }
        assertEquals("other", preview.readText())
    }

    @Test fun replacingPrefixDoesNotDeleteChangedOldFile() {
        val dir = folder.newFolder("resume")
        val old = File(folder.root, "old.mp4").apply { writeText("old") }
        CimePrefixStore.save(dir, old, 1, null)
        val previous = CimePrefixStore.load(dir, folder.root, 4)!!
        old.writeText("changed")
        val next = File(folder.root, "next.mp4").apply { writeText("next") }
        CimePrefixStore.save(dir, next, 2, previous)
        assertEquals("changed", old.readText())
        assertEquals(next, CimePrefixStore.load(dir, folder.root, 4)!!.file)
    }
    @Test fun refusesMissingPrefixWithoutDeletingCachedParts() {
        val dir = folder.newFolder("missing")
        val preview = File(folder.root, "missing.mp4").apply { writeText("first") }
        CimePrefixStore.save(dir, preview, 1, null)
        val later = File(dir, "segment-000001").apply { writeText("later") }
        assertTrue(preview.delete())
        assertThrows(IOException::class.java) { CimePrefixStore.load(dir, folder.root, 3) }
        CimePrefixStore.setAsideMissingPrefix(dir)
        assertNull(CimePrefixStore.load(dir, folder.root, 3))
        assertTrue(File(dir, "playable-prefix.properties.unavailable").isFile)
        assertEquals("later", later.readText())
    }

    @Test fun storesPlaybackRangesWithoutChangingTheResumePrefix() {
        val dir = folder.newFolder(".cime-resume-indexed")
        val preview = File(folder.root, "test-미완성.mp4").apply { writeText("initfirstsecond") }
        CimePrefixStore.save(dir, preview, 3, null, listOf(4L, 5L, 6L), listOf(1.5, 2.25))
        val saved = CimePrefixStore.load(dir, folder.root, 3)!!
        assertEquals(listOf(4L, 5L, 6L), saved.lengths)
        assertEquals(listOf(1.5, 2.25), saved.durations)
        assertEquals(saved.lengths, CimePrefixStore.findForPlayback(preview)!!.lengths)
        val manifest = CimePreviewPlaylist.build("file:///video.mp4", saved.lengths, saved.durations)
        assertTrue(manifest.contains("BYTERANGE=\"4@0\""))
        assertTrue(manifest.contains("#EXT-X-BYTERANGE:5@4"))
        assertTrue(manifest.contains("#EXT-X-BYTERANGE:6@9"))
        assertTrue(manifest.contains("#EXTINF:2.250000,"))
        val restored = File(dir, "restored")
        CimePrefixStore.copyTo(saved, restored)
        assertEquals("initfirstsecond", restored.readText())
    }

    @Test fun olderPrefixRemainsAvailableWithoutPlaybackIndex() {
        val dir = folder.newFolder(".cime-resume-old")
        val preview = File(folder.root, "old-미완성.mp4").apply { writeText("initfirst") }
        CimePrefixStore.save(dir, preview, 2, null)
        assertTrue(CimePrefixStore.findForPlayback(preview)!!.lengths.isEmpty())
        assertEquals("initfirst", preview.readText())
    }
}
