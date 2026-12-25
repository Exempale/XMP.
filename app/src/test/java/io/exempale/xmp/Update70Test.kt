package io.exempale.xmp

import io.exempale.provider.Remote
import io.exempale.provider.Results
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class Update70Test {
    private val now = 1800000000000L
    private val track = Remote("1", "Полёт", "Лето", "", null, 180000, "indie", 2024)
    private val other = track.copy(id = "2", title = "Зима", artist = "Снег", genre = "pop")
    private val local = track.asSong().copy(path = "file")
    private val event = PlaybackHistory(id = "yd-3", at = now, heard = 179000, skipped = false,
        title = "Ветер", artist = track.artist, genre = track.genre, duration = 180000, finished = true)

    @Test fun combinedSearchNormalizesWordsAndPrefersDeviceCopy() {
        val copy = track.copy(source = "sc", title = "Полет", ms = 181500)
        val rows = unifiedTracks(listOf(local), listOf(copy, track), "  полет   ЛЕТО ")
        assertEquals(listOf(local), rows)
    }

    @Test fun sameIdInTwoServicesAndDifferentVersionsSurvive() {
        val rows = listOf(track, other.copy(id = track.id, source = "sc"),
            track.copy(id = "3", title = "Полёт (Live)"), track.copy(id = "4", ms = 190000))
        assertEquals(4, unifiedTracks(emptyList(), rows, "полет").size)
    }

    @Test fun exactTitleBeatsSubstring() {
        val partial = track.copy(id = "8", title = "Полёт домой").asSong().copy(path = "file")
        assertEquals("1", unifiedTracks(listOf(partial), listOf(track), "полёт").first().track.remote)
    }

    @Test fun unavailableCatalogDoesNotDiscardOtherPages() = runBlocking {
        val result = searchCatalogs(listOf("ya", "sc", "sp")) {
            if (it == "sc") error("offline")
            Results(listOf(track.copy(source = it), other.copy(source = it)), emptyList(), emptyList())
        }
        assertEquals(listOf("sc"), result.failed)
        assertEquals(listOf("ya", "sp", "ya", "sp"), result.results.songs.map { it.source })
    }

    @Test fun fastCatalogDoesNotWaitForSlowOne() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val page = searchCatalogs(listOf("slow", "fast"), onPartial = {
            assertEquals(listOf(other), it.songs)
            gate.complete(Unit)
        }) {
            if (it == "slow") gate.await()
            Results(listOf(if (it == "slow") track else other), emptyList(), emptyList())
        }
        assertTrue(gate.isCompleted)
        assertEquals(listOf(track, other), page.results.songs)
    }

    @Test fun duetRespectsPreviousArtistEvenAcrossSourceGroups() {
        val result = mixByFreshness(listOf("A, B", "C", "D"), Profile(), { true }, { it }, "A")
        assertEquals("C", result.first())
    }

    @Test fun searchCancellationPropagates() {
        assertThrows(CancellationException::class.java) {
            runBlocking { searchCatalogs(listOf("ya")) { throw CancellationException() } }
        }
    }

    @Test fun closestCopyRequiresDurationTitleAndArtist() {
        val target = local.track.recording()
        assertNull(target.closest(listOf(track.copy(artist = "Кавер"), track.copy(ms = 0),
            track.copy(ms = 182001), track.copy(title = "Полёт Remix"))))
        assertEquals(track, target.closest(listOf(track.copy(ms = 181000), track)))
        assertNull(target.copy(ms = 0).closest(listOf(track)))
    }

    @Test fun duplicateGuardAcrossQueuePages() {
        val seen = RecordingSet()
        assertTrue(seen.add(local.track.recording()))
        assertFalse(seen.add(Recording(" полет", "ЛЕТО", 181999)))
        assertTrue(seen.add(Recording("Полёт", "Лето", 184500)))
    }

    @Test fun onlyOrdinaryQueueTailMayContinue() {
        fun accept(on: Boolean = true, wave: Boolean = false, loading: Boolean = false,
            shuffle: Boolean = false, repeat: Int = 0, id: String = "yd-4", next: Boolean = false) =
            shouldContinue(on, wave, loading, shuffle, repeat, id, next)
        assertTrue(accept())
        assertFalse(accept(wave = true))
        assertFalse(accept(on = false))
        assertFalse(accept(loading = true))
        assertFalse(accept(shuffle = true))
        assertFalse(accept(repeat = 1))
        assertFalse(accept(next = true))
        assertFalse(accept(id = "stream-medved"))
        assertFalse(accept(id = "stream-podcast-1"))
    }

    @Test fun earlySkipAndCompletionHaveOppositeEffects() {
        val rows = listOf(other, track)
        fun first(h: PlaybackHistory) = discovery(rows, emptyList(), Profile(), now = now,
            history = listOf(h)).first()
        assertEquals(track, first(event))
        assertEquals(track, first(event.copy(skipped = true)))
        assertEquals(other, first(event.copy(skipped = true, heard = 5000)))
    }

    @Test fun recentListeningChangesLocalRankingToo() {
        val rows = listOf(other.asSong().copy(path = "two"), local)
        assertEquals(local, rank(rows, Profile(), null, 0, emptySet(), now, listOf(event)).first())
    }

    @Test fun oldSignalsFadeAndRadioIsIgnored() {
        fun score(h: PlaybackHistory) = RecentTaste(listOf(h), now).score("День", "Лето", "indie", Profile())
        assertTrue(score(event) > score(event.copy(at = now - 14L * 86400000)))
        assertEquals(0.0, score(event.copy(id = "stream-radio")), .0001)
        assertEquals(0.0, score(event.copy(finished = false)), .0001)
    }

    @Test fun trackFatigueAppliesAcrossServices() {
        val taste = RecentTaste(listOf(event.copy(title = "Полёт")), now)
        assertTrue(taste.score("Полет", "Лето", "indie", Profile()) <
            taste.score("Новый", "Лето", "indie", Profile()))
    }

    @Test fun multipleTastesAndHalfTimeTempo() {
        val slow = local.copy(bpm = 75, energy = .1f, spectrum = "1,0")
        val fast = other.asSong().copy(bpm = 174, energy = .96f, spectrum = "0,1")
        val model = SoundProfile(listOf(slow, fast))
        val mismatch = slow.copy(bpm = 111, energy = .9f, spectrum = "0,1")
        assertTrue(model.fit(slow.copy(bpm = 150)) > model.fit(mismatch))
        assertTrue(model.fit(fast) > model.fit(mismatch))
        assertTrue(model.fit(fast.copy(spectrum = "bad,NaN")).isFinite())
    }

    @Test fun consensusBeatsOneCatalogRepeatingItself() {
        val rows = fuseRecommendations(listOf(listOf(track, track, track, other), listOf(other)))
        assertEquals(listOf(other, track), rows)
    }

    @Test fun dislikedCopyCannotReturnFromAnotherCatalog() {
        val disliked = local.copy(track = local.track.copy(banned = true))
        val rows = listOf(track.copy(source = "sc"))
        assertTrue(discovery(rows, listOf(local, disliked), Profile()).isEmpty())
    }

    @Test fun providerSearchUsesSavedStateEvenWhenQueryIsTransliterated() {
        assertEquals(local, unifiedTracks(listOf(local), listOf(track), "polet").single())
    }

    @Test fun discoveryMixRewardsUnfamiliarArtists() {
        val favorite = local.copy(track = local.track.copy(liked = true, addedAt = now))
        val same = track.copy(id = "7", title = "Ещё")
        val fresh = other.copy(genre = track.genre)
        val profile = Profile(values = Profile().values.toMutableList().apply { set(4, 100) })
        assertEquals(fresh, discovery(listOf(same, fresh), listOf(favorite), profile,
            mix = 3, now = now).first())
    }

    @Test fun paletteAvoidsNearlyIdenticalHuesAndNoise() {
        val bins = FloatArray(36)
        assertNull(paletteBins(bins))
        bins[35] = 9f
        bins[0] = 8f
        bins[10] = .01f
        assertEquals(35 to 35, paletteBins(bins))
        bins[10] = 3f
        assertEquals(35 to 10, paletteBins(bins))
    }
}
