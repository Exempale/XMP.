package io.exempale.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Правила сопоставления записей Spotify с YouTube Music. */
class MatchChecks {
    private fun remote(
        id: String,
        title: String,
        artist: String,
        album: String = "",
        ms: Long,
    ) = Remote(id, title, artist, album, null, ms, null, null, null, emptyList())

    @Test
    fun exactMatch() {
        val origin = remote("sp1", "Nightcall", "Kavinsky", "OutRun", 258_000)
        val candidate = remote("yt1", "Nightcall", "Kavinsky", "OutRun", 258_000)
        val best = TrackMatch.best(origin, listOf(candidate))
        assertNotNull(best)
        assertEquals("yt1", best!!.id)
    }

    @Test
    fun remixDoesNotReplaceOriginal() {
        val origin = remote("sp1", "Nightcall", "Kavinsky", "OutRun", 258_000)
        val remix = remote("yt1", "Nightcall (Remix)", "Kavinsky", "", 258_000)
        val original = remote("yt2", "Nightcall", "Kavinsky", "", 257_000)
        val best = TrackMatch.best(origin, listOf(remix, original))
        assertNotNull(best)
        assertEquals("yt2", best!!.id)
    }

    @Test
    fun wrongArtistRejected() {
        val origin = remote("sp1", "Nightcall", "Kavinsky", "", 258_000)
        val candidate = remote("yt1", "Nightcall", "The Weeknd", "", 258_000)
        assertNull(TrackMatch.best(origin, listOf(candidate)))
    }

    @Test
    fun durationMismatchPenalised() {
        val origin = remote("sp1", "Nightcall", "Kavinsky", "", 258_000)
        val close = remote("yt1", "Nightcall", "Kavinsky", "", 258_500)
        val far = remote("yt2", "Nightcall", "Kavinsky", "", 120_000)
        val scoreClose = TrackMatch.score(origin, close)
        val scoreFar = TrackMatch.score(origin, far)
        assertTrue(scoreClose > scoreFar)
        assertNull(TrackMatch.best(origin, listOf(far)))
    }

    @Test
    fun versionKeywordsMustMatch() {
        val origin = remote("sp1", "Sunrise (Live)", "Artist", "", 300_000)
        val live = remote("yt1", "Sunrise Live", "Artist", "", 300_000)
        val studio = remote("yt2", "Sunrise", "Artist", "", 299_000)
        val best = TrackMatch.best(origin, listOf(live, studio))
        assertNotNull(best)
        assertEquals("yt1", best!!.id)
    }

    @Test
    fun queryIncludesArtist() {
        val origin = remote("sp1", "Nightcall", "Kavinsky", "", 1)
        assertEquals("Kavinsky Nightcall", TrackMatch.query(origin))
    }

    @Test
    fun normalizedTextIgnoresDecorations() {
        val origin = remote("sp1", "Nightcall (Official Video)", "Kavinsky ft. Someone", "", 1)
        val candidate = remote("yt1", "Nightcall", "Kavinsky", "", 1)
        assertTrue(TrackMatch.score(origin, candidate) > 0.5)
    }

    @Test
    fun unrelatedTitlesRejected() {
        val origin = remote("sp1", "Nightcall", "Kavinsky", "", 258_000)
        val candidate = remote("yt1", "Midnight City", "M83", "", 258_000)
        assertFalse(TrackMatch.score(origin, candidate) > 0.7)
    }
}
