package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaFileNamesTest {
    @Test fun sanitizesAndLimitsNames() {
        assertEquals("a_b_________c", MediaFiles.safeName(" a/b\\:*?\"<>|\nc ", 100, "fallback"))
        assertEquals("abc", MediaFiles.safeName("  abcdef  ", 3, "fallback"))
        assertEquals("fallback", MediaFiles.safeName("   ", 10, "fallback"))
    }
}
