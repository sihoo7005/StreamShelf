package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CimeSegmentStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun createsSeekablePlaylistOnlyFromCompletedParts() {
        val dir = folder.newFolder(".cime-resume-test")
        (0..2).forEach { File(dir, CimeSegmentStore.partName(it)).writeText("part$it") }
        CimeSegmentStore.saveTitle(dir, "테스트 영상")
        val manifest = CimeSegmentStore.publish(dir, listOf(1.5, 2.25, 2.0), 3)!!
        assertEquals("테스트 영상", CimeSegmentStore.title(dir))
        val text = manifest.readText()
        assertTrue(text.contains("#EXT-X-MAP:URI=\"segment-000000.m4s\""))
        assertTrue(text.contains("#EXTINF:2.250000,"))
        assertFalse(text.contains("segment-000003.m4s"))
        assertTrue(MediaFiles.isCimeSegmentPreview(manifest))
        assertTrue(MediaFiles.isPartialVideo(manifest))
        assertEquals(15L, MediaFiles.displaySize(manifest))
    }

    @Test fun refusesToAdvertiseMissingSegments() {
        val dir = folder.newFolder(".cime-resume-missing")
        File(dir, CimeSegmentStore.partName(0)).writeText("init")
        assertThrows(IllegalArgumentException::class.java) {
            CimeSegmentStore.publish(dir, listOf(1.0), 2)
        }
        assertFalse(File(dir, CimeSegmentStore.PLAYLIST).exists())
    }

    @Test fun stagesOnlyVerifiedEarlyPartsAndCanRestoreAfterInterruption() {
        val dir = folder.newFolder(".cime-resume-full")
        (0..5).forEach { File(dir, CimeSegmentStore.partName(it)).writeText("part$it") }
        val durations = List(5) { 10.0 }
        val count = CimeSegmentStore.reclaimableSegments(durations, 45_000L, safetyMs = 15_000L)
        assertEquals(3, count)
        for (i in 1..count) CimeSegmentStore.stagePart(dir, i)
        assertTrue(File(dir, CimeSegmentStore.partName(1)).isFile)
        assertFalse(File(dir, CimeSegmentStore.partName(2)).exists())
        assertTrue(File(dir, ".held-${CimeSegmentStore.partName(2)}").isFile)
        CimeSegmentStore.restoreHeld(dir)
        assertEquals("part2", File(dir, CimeSegmentStore.partName(2)).readText())
        CimeSegmentStore.stagePart(dir, 2)
        CimeSegmentStore.removeHeld(dir)
        assertFalse(File(dir, CimeSegmentStore.partName(2)).exists())
        assertTrue(File(dir, CimeSegmentStore.partName(4)).exists())
    }

    @Test fun missingSourceRangeRequiresRedownloadBeforeReencoding() {
        val dir = folder.newFolder(".cime-resume-repair")
        val durations = List(5) { 10.0 }
        (0..5).forEach { File(dir, CimeSegmentStore.partName(it)).writeText("part$it") }
        assertTrue(CimeSegmentStore.hasRange(dir, durations, 20_000L, 40_000L))
        File(dir, CimeSegmentStore.partName(3)).delete()
        assertFalse(CimeSegmentStore.hasRange(dir, durations, 20_000L, 40_000L))
        assertEquals(1, CimeSegmentStore.reclaimableSegments(durations, 25_000L))
    }
}
