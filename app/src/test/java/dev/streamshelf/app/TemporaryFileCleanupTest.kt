package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TemporaryFileCleanupTest {
    @get:Rule val folder = TemporaryFolder()

    private fun write(path: String, bytes: Int): File {
        val file = File(folder.root, path)
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(bytes) { 17 })
        return file
    }

    @Test fun completedCompressionSegmentsAreRecognizedAsResumeVideos() {
        val part = write(".chzzk-hevc-123-720/batch-00000-00002.mp4", 2048)
        val working = write(".chzzk-hevc-123-720/working-0.mp4", 2048)
        assertTrue(MediaFiles.isCheckpointVideo(part))
        assertTrue(MediaFiles.isPartialVideo(part))
        assertFalse(MediaFiles.isCheckpointVideo(working))
        TemporaryFileCleanup.remove(folder.root, false)
        assertTrue(part.exists())
        assertFalse(working.exists())
    }

    @Test fun completedSegmentsAreOrderedByVideoTimeAcrossOldAndNewNames() {
        val later = File("batch-00003-00005.mp4")
        val first = File("segment-00000.mp4")
        val second = File("batch-00001-00002.mp4")
        assertEquals(listOf(first, second, later), MediaFiles.orderCheckpointParts(listOf(later, first, second)))
    }

    @Test fun audioResumeFilesSurviveOrdinaryCleanup() {
        val part = write(".audio-work-abc/sample.m4a.part", 30)
        assertEquals(1, TemporaryFileCleanup.inspect(folder.root, false).resumeSessions)
        TemporaryFileCleanup.remove(folder.root, false)
        assertTrue(part.exists())
        TemporaryFileCleanup.remove(folder.root, true)
        assertFalse(part.exists())
    }

    @Test fun ordinaryCleanupPreservesCompletedVideosAndHevcResumeData() {
        val video = write("my-video.mp4", 18)
        val checkpoint = write(".chzzk-hevc-123-720/resume.json", 22)
        val done = write(".chzzk-hevc-123-720/batch-0-3.mp4", 31)
        write(".chzzk-hevc-123-720/source-buffer/page-0.cache", 44)
        write(".chzzk-hevc-123-720/working-0.mp4", 47)
        write(".chzzk-hevc-123-720/joined.part", 48)
        write(".section-123/part-1.mp4", 55)
        write(".chzzk-abc.part", 61)
        write(".cime-abc.part", 62)
        val resumable = write("sample-id.mp4.part", 63)

        val inventory = TemporaryFileCleanup.inspect(folder.root, false)
        assertEquals(2, inventory.resumeSessions)
        assertEquals(44+47+48+55+61+62L, inventory.bytes)
        val outcome = TemporaryFileCleanup.remove(folder.root, false)
        assertEquals(0, outcome.failedEntries)
        assertTrue(video.exists())
        assertTrue(checkpoint.exists())
        assertTrue(done.exists())
        assertTrue(resumable.exists())
        assertFalse(File(folder.root, ".section-123").exists())
        assertFalse(File(folder.root, ".chzzk-hevc-123-720/source-buffer").exists())
        assertFalse(File(folder.root, ".chzzk-hevc-123-720/working-0.mp4").exists())
    }

    @Test fun explicitResumeCleanupDeletesCompletedSegmentsAndCheckpointNotVideos() {
        val video = write("saved.mp4", 100)
        val checkpoint = write(".chzzk-hevc-77-1080/resume.json", 12)
        val part = write(".chzzk-hevc-77-1080/batch-0-3.mp4", 22)
        val inventory = TemporaryFileCleanup.inspect(folder.root, true)
        assertEquals(1, inventory.resumeSessions)
        assertEquals(34L, inventory.bytes)
        val outcome = TemporaryFileCleanup.remove(folder.root, true)
        assertEquals(0, outcome.failedEntries)
        assertFalse(checkpoint.exists())
        assertFalse(part.exists())
        assertTrue(video.exists())
    }

    @Test fun neverDeletesUnknownFilesOrUnrelatedDirectory() {
        val known = write("stream.mp4", 12)
        val weird = write("notes.txt", 14)
        val other = write("personal/kept.mp4", 20)
        val unrecognized = write(".other-app-123/temporary.part", 25)
        val result = TemporaryFileCleanup.remove(folder.root, true)
        assertEquals(0, result.filesDeleted)
        assertTrue(known.exists())
        assertTrue(weird.exists())
        assertTrue(other.exists())
        assertTrue(unrecognized.exists())
    }

    @Test fun managedDeletionOnlyRemovesListedWorkAndKeepsOtherFiles() {
        val task = write(".chzzk-hevc-1-720/batch-00000-00002.mp4", 20)
        val working = write(".chzzk-hevc-1-720/working-0.mp4", 30)
        val unrelated = write("personal/keep.mp4", 40)
        val entries = TemporaryFileCleanup.managedEntries(folder.root)
        assertEquals(1, entries.size)
        assertEquals(50L, entries.single().second)
        assertFalse(TemporaryFileCleanup.removeManaged(folder.root, unrelated))
        assertTrue(unrelated.exists())
        assertTrue(TemporaryFileCleanup.removeManaged(folder.root, entries.single().first))
        assertFalse(task.exists())
        assertFalse(working.exists())
    }

    @Test fun cacheManagementOnlyDeletesKnownCompressionCache() {
        val cache = write("cime-compression-abc/content", 20)
        val other = write("other-cache/content", 30)
        val entries = TemporaryFileCleanup.managedCacheEntries(folder.root)
        assertEquals(1, entries.size)
        assertEquals(20L, entries.single().second)
        assertFalse(TemporaryFileCleanup.removeManagedCache(folder.root, other.parentFile!!))
        assertTrue(TemporaryFileCleanup.removeManagedCache(folder.root, entries.single().first))
        assertFalse(cache.exists())
        assertTrue(other.exists())
    }

    @Test fun oldCimePlaybackCacheIsManagedButOtherCacheIsNot() {
        val preview = write("cime-seekable-123.mp4", 20)
        val playlist = write("cime-preview-123.m3u8", 10)
        val other = write("unrelated.mp4", 30)
        val entries = TemporaryFileCleanup.managedCacheEntries(folder.root).map { it.first }.toSet()
        assertEquals(setOf(preview, playlist), entries)
        assertFalse(TemporaryFileCleanup.removeManagedCache(folder.root, other))
    }
}
