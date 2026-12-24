package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class PersonalMixTest {
    private val now = 1800000000000L
    private val recent =
        Song(
            Track(
                "new",
                "Recent",
                "Current",
                ms = 100000,
                remote = "1",
                liked = true,
                addedAt = now,
            ),
            "file",
            100L,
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
    private val old =
        recent.copy(
            track =
                recent.track.copy(
                    id = "old",
                    title = "Old",
                    artist = "Past",
                    remote = "2",
                    addedAt = now - 100L * 86400000,
                )
        )
    private val saved = listOf(old, recent)
    private val profile = Profile()

    private fun song(id: Int) =
        recent.copy(
            track =
                recent.track.copy(
                    artist = "Artist $id",
                    title = "Track $id",
                    remote = "$id",
                    id = "song-$id",
                    addedAt = now - id * 10000,
                )
        )

    @Test
    fun artistOverlayRestoresControls() {
        assertTrue(showPlaybackBar("player", true, false))
        assertFalse(showPlaybackBar("player", false, false))
        assertTrue(showPlaybackBar("", false, false))
        assertFalse(showPlaybackBar("", true, true))
    }

    @Test
    fun newestFavoriteLeadsLocalAndRemoteRecommendations() {
        assertEquals(recent, rank(saved, profile, null, 0, emptySet(), now).first())
        val rows =
            saved.map { it.track.asRemote().copy(id = "alt-" + it.track.id, title = "Different") }
        assertEquals("Current", discovery(rows, saved, profile, now = now).first().artist)
        assertEquals(
            "Past",
            discovery(
                    rows,
                    saved.map {
                        it.copy(track = it.track.copy(addedAt = if (it == old) now else 1))
                    },
                    profile,
                    now = now,
                )
                .first()
                .artist,
        )
    }

    @Test
    fun seedsRotateWithoutLosingRecentLike() {
        val library = (1..10).map(::song).reversed() + recent + recent
        val first = recommendationSeeds(library, profile, 0, now)
        val next = recommendationSeeds(library, profile, 2, now)
        assertEquals(recent, first.first())
        assertEquals(recent, next.first())
        assertEquals(1, first.intersect(next.toSet()).size)
    }

    @Test
    fun noBannedOrExcludedArtistsInSeeds() {
        val banned = recent.copy(track = recent.track.copy(banned = true))
        val p = profile.copy(filters = listOf("", "", "", "", "past", "", ""))
        assertTrue(recommendationSeeds(listOf(old, banned), p).isEmpty())
        val duet = recent.track.asRemote().copy(artist = "Current, Past")
        assertTrue(discovery(listOf(duet), saved, p).isEmpty())
    }

    @Test
    fun filtersUseLocalMetadataEvenWhenStreaming() {
        val p = profile.copy(filters = listOf("105-125", "", "", "", "", "ru", "Вокал"))
        val rows = listOf(recent.track.asRemote())
        assertTrue(discovery(rows, listOf(recent.copy(bpm = 145)), p).isEmpty())
        assertTrue(
            discovery(rows, listOf(recent.copy(track = recent.track.copy(language = "en"))), p)
                .isEmpty()
        )
        assertTrue(
            discovery(
                    rows,
                    listOf(recent.copy(track = recent.track.copy(vocals = "Инструментал"))),
                    p,
                )
                .isEmpty()
        )
        assertEquals(rows, discovery(rows, listOf(recent.copy(bpm = 115)), p))
    }

    @Test
    fun energyMixChangesStreamingOrder() {
        val library = listOf(song(1).copy(energy = .05f), song(2).copy(energy = .96f))
        val rows = library.map { it.track.asRemote() }
        assertEquals("2", discovery(rows, library, profile, mix = 4, now = now).first().id)
        assertEquals("1", discovery(rows, library, profile, mix = 5, now = now).first().id)
    }

    @Test
    fun firstThreeTracksIncludeOneFamiliarAtDefaultShare() {
        val items = (0..19).toList()
        val mix = mixByFreshness(items, profile, { it < 10 }, { it.toString() })
        assertEquals(2, mix.take(3).count { it < 10 })
        assertEquals(7, mix.take(10).count { it < 10 })
        assertEquals(items.size, mix.toSet().size)
    }

    @Test
    fun strictShareNeverFallsBackToWrongCategory() {
        for (share in listOf(0, 100)) {
            val p = profile.copy(values = profile.values.toMutableList().apply { set(0, share) })
            val mix = mixByFreshness(listOf("new", "old"), p, { it == "new" }, { it })
            assertEquals(listOf(if (share == 0) "old" else "new"), mix)
        }
    }
}
