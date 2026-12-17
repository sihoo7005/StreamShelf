package dev.streamshelf.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class HexKeyTest {
    @Test fun matchesExistingKeysForAllBytesAndTruncatedHashes() {
        val bytes = ByteArray(256) { it.toByte() }
        val expected = bytes.joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
        assertEquals(expected, bytes.hexKey())
        assertEquals(expected.take(24), bytes.hexKey(12))
        assertEquals("", byteArrayOf().hexKey())
    }
}
