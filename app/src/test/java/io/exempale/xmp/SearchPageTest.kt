package io.exempale.xmp

import io.exempale.provider.*
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchPageTest {
    private val a = Album(null, "A", "Artist", null)
    private val b = a.copy(title = "B")
    private val artist = Performer("1", "Artist")
    private val first = Results(emptyList(), listOf(artist), listOf(a, a, b))

    @Test fun firstPageKeepsDifferentAlbumsWithoutIds() {
        assertEquals(listOf(a, b), first.mergePage(null).albums)
    }

    @Test fun changedArtworkDoesNotDuplicateArtists() {
        val next = first.copy(artists = listOf(artist.copy(photo = "new")))
        assertEquals(listOf(artist), next.mergePage(first).artists)
    }

    @Test fun idsAreScopedToService() {
        val other = artist.copy(source = Sources.SPOTIFY)
        assertEquals(listOf(artist, other), first.copy(artists = listOf(other)).mergePage(first).artists)
    }
}
