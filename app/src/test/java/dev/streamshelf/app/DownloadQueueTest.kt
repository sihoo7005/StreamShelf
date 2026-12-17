package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class DownloadQueueTest {
    private fun item(id: String, status: String = "waiting") =
        DownloadQueue.Item(id, "https://example.com/$id", 0, 0, emptyList(), status)

    @Test fun selectsFirstWaitingAndKeepsFailedItems() {
        val items = mutableListOf(item("failed", "failed"), item("a"), item("b"))
        assertEquals("a", DownloadQueue.takeNextWaiting(items)?.id)
        assertEquals(listOf("failed", "running", "waiting"), items.map { it.status })
        items.removeAt(1)
        assertEquals("b", DownloadQueue.takeNextWaiting(items)?.id)
        assertEquals("failed", items.first().status)
    }

    @Test fun movesWaitingItemsWithoutMovingTheRunningItem() {
        val items = mutableListOf(item("running", "running"), item("a"), item("failed", "failed"), item("b"))
        assertTrue(DownloadQueue.moveWaiting(items, "b", -1))
        assertEquals(listOf("running", "b", "a", "failed"), items.map { it.id })
        assertFalse(DownloadQueue.moveWaiting(items, "running", 1))
        assertFalse(DownloadQueue.moveWaiting(items, "b", -1))
        assertTrue(DownloadQueue.moveWaiting(items, "b", 1))
        assertEquals(listOf("running", "a", "b", "failed"), items.map { it.id })
    }
}
