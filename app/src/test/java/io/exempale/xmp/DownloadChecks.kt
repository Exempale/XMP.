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
    fun stableId() {
        assertEquals(digest("A".toByteArray()), digest("A".toByteArray()))
        assertNotEquals(digest("A".toByteArray()), digest("B".toByteArray()))
    }
}
