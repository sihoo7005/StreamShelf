package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CimeParallelTransferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun resumedTransferUsesOriginalSegmentIndices() {
        val cache = folder.newFolder("cache")
        java.io.File(cache, "segment-000002").writeText("cached-two")
        val output = ByteArrayOutputStream()
        CimeParallelTransfer.copy(listOf("two", "three"), folder.root, output,
            transfer = { part, sink -> sink.write(part.toByteArray()); part.length.toLong() },
            checkCanceled = {}, abort = { fail("Unexpected abort") }, cacheDir = cache,
            indexOffset = 2, progress = { _, _ -> })
        assertEquals("cached-twothree", output.toString("UTF-8"))
        assertEquals("three", java.io.File(cache, "segment-000003").readText())
    }

    @Test fun keepsOneCachedCopyAndReusesItWithoutDownloadingAgain() {
        val cache = folder.newFolder("single-copy")
        val calls = AtomicInteger()
        fun transferOnce() = CimeParallelTransfer.copy(listOf("init", "one", "two"), folder.root, null,
            transfer = { part, sink -> calls.incrementAndGet(); sink.write(part.toByteArray()); part.length.toLong() },
            checkCanceled = {}, abort = {}, cacheDir = cache, cacheSuffix = ".m4s", progress = { _, _ -> })
        assertEquals(10L, transferOnce())
        assertEquals(3, calls.get())
        assertEquals(10L, transferOnce())
        assertEquals(3, calls.get())
        assertEquals(setOf("segment-000000.m4s", "segment-000001.m4s", "segment-000002.m4s"),
            cache.listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test fun writesOutOfOrderDownloadsInOrderWithAtMostFiveWorkers() {
        val started = CountDownLatch(5)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val progress = mutableListOf<Int>()
        val output = ByteArrayOutputStream()
        val parts = (0 until 10).map(Int::toString)
        val total = CimeParallelTransfer.copy(parts, folder.root, output,
            transfer = { part, sink ->
                val now = active.incrementAndGet()
                peak.updateAndGet { old -> maxOf(old, now) }
                try {
                    started.countDown()
                    check(started.await(10, TimeUnit.SECONDS))
                    Thread.sleep((5 - part.toInt() % 5) * 10L)
                    val bytes = "[$part]".toByteArray()
                    sink.write(bytes)
                    bytes.size.toLong()
                } finally { active.decrementAndGet() }
            }, checkCanceled = {}, abort = { fail("Unexpected abort") },
            progress = { count, _ -> progress.add(count) })
        assertEquals(parts.joinToString("") { "[$it]" }, output.toString("UTF-8"))
        assertEquals(output.size().toLong(), total)
        assertEquals(5, peak.get())
        assertEquals((1..10).toList(), progress)
        assertTrue(folder.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun failureStopsOtherWorkersAndRemovesTemporaryFiles() {
        val started = CountDownLatch(5)
        val release = CountDownLatch(1)
        val aborted = AtomicBoolean()
        assertThrows(IOException::class.java) {
            CimeParallelTransfer.copy((0 until 5).map(Int::toString), folder.root,
                ByteArrayOutputStream(), transfer = { part, sink ->
                    started.countDown()
                    check(started.await(10, TimeUnit.SECONDS))
                    if (part == "2") throw IOException("segment failed")
                    release.await(10, TimeUnit.SECONDS)
                    sink.write(1)
                    1L
                }, checkCanceled = {}, abort = {
                    aborted.set(true)
                    release.countDown()
                }, progress = { _, _ -> })
        }
        assertTrue(aborted.get())
        assertTrue(folder.root.listFiles().orEmpty().isEmpty())
    }
}
