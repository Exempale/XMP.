package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class CatalogTest {
    val row =
        Song(
            Track("ym-1", "Song", "Artist", ms = 200000, remote = "1", liked = true),
            null,
            null,
            null,
            null,
            null,
            null,
            null,
            0,
            0,
            null,
            0,
        )
    val phone =
        row.copy(
            track = row.track.copy(id = "device-3", remote = null, liked = false),
            path = "content://media/external/audio/media/3",
        )

    @Test
    fun mergeKeepsLikeAndProviderId() {
        val result = playableCatalog(listOf(row), listOf(phone)).single()
        assertTrue(result.track.liked)
        assertEquals("1", result.track.remote)
        assertEquals(phone.path, result.path)
    }

    @Test
    fun differentDurationStaysSeparate() {
        val list =
            playableCatalog(listOf(row), listOf(phone.copy(track = phone.track.copy(ms = 212000))))
        assertEquals(2, list.size)
        assertNull(list.first().path)
    }

    @Test
    fun ambiguousSourcesRemainSeparate() {
        val list =
            playableCatalog(
                listOf(row),
                listOf(phone, phone.copy(track = phone.track.copy(id = "device-4"))),
            )
        assertEquals(3, list.size)
        assertNull(list.first().path)
    }

    @Test
    fun independentDeviceCollection() {
        assertEquals(listOf(phone), playableCatalog(emptyList(), listOf(phone)))
    }

    @Test
    fun importedCopyPreferred() {
        val list = playableCatalog(listOf(row.copy(path = "/private/test.mp3")), listOf(phone))
        assertEquals("/private/test.mp3", list.single().path)
    }
}
