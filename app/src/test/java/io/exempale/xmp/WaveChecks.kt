package io.exempale.xmp

import io.exempale.provider.Remote
import org.junit.Assert.*
import org.junit.Test

class WaveChecks {
    val t = Track("a", "One", "Artist", ms = 50000)
    val s = Song(t, "file", 1L, null, null, null, null, null, 0, 0, null, 0)
    val r = Remote("34", "One", "Artist", "", null, 50000, null, null)

    @Test
    fun artistWaveRequiresSelectedPerformer() {
        val selected = io.exempale.provider.Performer("10", "Artist")
        val unrelated = io.exempale.provider.Performer("20", "Other")
        assertTrue(belongsToArtist(r.copy(performers = listOf(selected)), selected))
        assertTrue(belongsToArtist(r.copy(artist = "Artist, Other", performers = listOf(selected, unrelated)), selected))
        assertFalse(belongsToArtist(r.copy(artist = "Artist", performers = listOf(unrelated.copy(name = "Artist"))), selected))
        assertFalse(belongsToArtist(r.copy(artist = "Other", performers = listOf(unrelated)), selected))
        assertFalse(belongsToArtist(r.copy(artist = "Artist Two"), selected))
        assertTrue(belongsToArtist(r, selected))
    }

    @Test
    fun savedTracksSearch() {
        val song = s.copy(track = t.copy(title = "Огонёк", album = "Ночь"))
        val rows = listOf(s, song)
        assertEquals(listOf(song), filterSavedTracks(rows, "  НОЧЬ  artist огонек "))
        assertEquals(rows, filterSavedTracks(rows, "Artist"))
        assertEquals(rows, filterSavedTracks(rows, " "))
        assertTrue(filterSavedTracks(rows, "нет такого").isEmpty())
    }

    @Test
    fun playbackProgressMatchesClock() {
        assertEquals(82f/89f,PlaybackTime(82000,89000).fraction,0.00001f)
        assertEquals(1f,PlaybackTime(95000,89000).fraction,0f)
        assertEquals(0f,PlaybackTime(8000,0).fraction,0f)
        assertEquals(0f,PlaybackTime(-1,89000).fraction,0f)
    }

    @Test
    fun exactConfirmation() {
        val actions =
            listOf(
                PendingSyncAction("a", true),
                PendingSyncAction("b", false),
                PendingSyncAction("c", true),
            )
        assertEquals(actions.take(2), confirmed(actions, setOf("a")))
    }

    @Test
    fun offlineIgnoresCandidates() {
        val p = Profile(mode = "OFFLINE", own = false)
        assertTrue(rank(listOf(s), p, null, 0, setOf("a")).isEmpty())
        assertEquals(1, rank(listOf(s), p.copy(mode = "ONLINE"), null, 0, setOf("a")).size)
    }

    @Test
    fun ambiguousMatch() {
        assertTrue("a" in matchCandidates(listOf(s), listOf(r)))
        assertFalse("a" in matchCandidates(listOf(s, s.copy(track = t.copy(id = "b"))), listOf(r)))
    }

    @Test
    fun filters() {
        val p = Profile(filters = listOf("", "", "", "", "", "ru", "Вокал"))
        val b = s.copy(track = t.copy(language = "en", vocals = "Инструментал"))
        assertEquals(listOf(s), rank(listOf(s, b), p, null, 0, emptySet()))
    }

    @Test
    fun remoteDislikes() {
        assertTrue(
            discovery(
                    listOf(r),
                    listOf(s.copy(track = t.copy(remote = "34", banned = true))),
                    Profile(),
                )
                .isEmpty()
        )
    }

    @Test
    fun mood() {
        val a = s.copy(track = t.copy(mood = 5))
        val b = s.copy(track = t.copy(id = "b", mood = 98))
        val p = Profile(values = Profile().values.toMutableList().apply { set(3, 95) })
        assertEquals(b, rank(listOf(a, b), p, null, 0, emptySet()).first())
    }
    @Test
    fun strictNewTracks() {
        val fresh = s.copy(track = t.copy(id = "fresh"))
        val liked = s.copy(track = t.copy(liked = true))
        val heard = s.copy(track = t.copy(id = "heard"), countPlayed = 1)
        val profile = Profile(values = Profile().values.toMutableList().apply { set(0, 100) })
        assertTrue(rank(listOf(liked, heard, fresh), profile, null, 0, emptySet()).isEmpty())
        assertTrue(discovery(listOf(r), listOf(fresh), profile).isEmpty())
        assertTrue(discovery(listOf(r), listOf(fresh), Profile(downloaded=false)).isEmpty())
        assertTrue(discovery(listOf(r), listOf(liked.copy(track = liked.track.copy(remote = r.id))), profile).isEmpty())
        assertTrue(discovery(listOf(r), emptyList(), profile, setOf("yd-${r.id}")).isEmpty())
        assertEquals(listOf(r), discovery(listOf(r), emptyList(), profile))
    }
    @Test
    fun sliderBoundaries() {
        val noRepeats=Profile(values=Profile().values.toMutableList().apply { set(7,0) })
        assertTrue(discovery(listOf(r),emptyList(),noRepeats,setOf("yd-34")).isEmpty())
        assertTrue(rank(listOf(s.copy(countPlayed=2)), noRepeats,null,0,emptySet()).isEmpty())
        val noOld=Profile(values=Profile().values.toMutableList().apply { set(8,0) })
        assertTrue(rank(listOf(s),noOld,null,0,emptySet()).isEmpty())
        assertTrue(discovery(listOf(r),listOf(s),noOld).isEmpty())
        assertEquals(listOf(r),discovery(listOf(r),emptyList(),noOld))
    }

    @Test
    fun releaseVersions() {
        assertTrue(newerTag("v0.25","0.24"))
        assertTrue(newerTag("XMP 0.100","0.99"))
        assertFalse(newerTag("0.24.0","0.24"))
        assertFalse(newerTag("v0.9","0.24"))
    }

    @Test
    fun artistsAreDistributed() {
        val rows = listOf("a1", "a2", "a3", "b1", "b2", "c1")
        val ordered = diverseArtists(rows, { it.take(1) })
        assertEquals(listOf("a1", "b1", "c1", "a2", "b2", "a3"), ordered)
    }
}
