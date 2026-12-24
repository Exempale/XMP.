package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class DownloadChecks {
    @Test
    fun allowed() {
        assertEquals("/my%20file.flac", publicAudio("https://example.org/my%20file.flac").rawPath)
    }

    @Test
    fun rejectOtherSchemes() {
        listOf(
                "http://example.org/test.mp3",
                "file:///tmp/x.mp3",
                "https://example.org/x.html",
                "https://me:password@example.org/x.mp3",
            )
            .forEach { url -> assertTrue(runCatching { publicAudio(url) }.isFailure) }
    }

    @Test
    fun resumeUsesFullObjectSizeEvenWhenServerCapsTheRange() {
        assertEquals(1000L, resumedLength("bytes 100-199/1000", 100, 100))
        assertEquals(1000L, resumedLength("bytes 100-999/1000", 100, -1))
        for (invalid in listOf(null, "bytes 0-99/1000", "bytes 100-200/1000", "bytes 100-199/199", "bytes 100-199/*"))
            assertTrue(runCatching { resumedLength(invalid, 100, 100) }.isFailure)
    }

    @Test
    fun stableId() {
        assertEquals(digest("A".toByteArray()), digest("A".toByteArray()))
        assertNotEquals(digest("A".toByteArray()), digest("B".toByteArray()))
    }
}
