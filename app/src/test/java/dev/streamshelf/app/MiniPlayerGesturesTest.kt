package dev.streamshelf.app

import org.junit.Assert.*
import org.junit.Test

class MiniPlayerGesturesTest {
    @Test fun bottomDismissRequiresDownwardDragToBottom() {
        assertTrue(MiniPlayerGestures.dismiss(10f, 80f, 710f, 800, 100, 1f))
        assertFalse(MiniPlayerGestures.dismiss(10f, 80f, 300f, 800, 100, 1f))
        assertFalse(MiniPlayerGestures.dismiss(100f, 80f, 710f, 800, 100, 1f))
    }
    @Test fun horizontalDragHidesOnlyAtEdges() {
        assertEquals(-1, MiniPlayerGestures.hiddenEdge(-60f, 200, 400, 0f, 1000))
        assertEquals(1, MiniPlayerGestures.hiddenEdge(260f, 200, 400, 0f, 1000))
        assertEquals(0, MiniPlayerGestures.hiddenEdge(100f, 200, 400, 0f, 1000))
    }
}
