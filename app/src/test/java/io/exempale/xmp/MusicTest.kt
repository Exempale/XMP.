package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class MusicTest {
    @Test
    fun queueSeparatesOldErrorsAndCompletedCachesFromRunningWork() {
        for (state in listOf("Ошибка · YouTube Music: Please sign in", "Нет вариантов · нужна подписка Плюс",
                "Нет доступных аудиоформатов YouTube Music", "Подключите YouTube Music в профиле")) {
            val row = DownloadTask("yt-test", state)
            assertTrue(row.failed)
            assertFalse(row.active)
        }
        for (state in listOf(SPOTIFY_CACHED, "Пауза", "Готово")) {
            val row = DownloadTask("test", state)
            assertFalse(row.failed)
            assertFalse(row.active)
        }
        assertTrue(DownloadTask("test", "Ожидание Wi-Fi").active)
        assertTrue(DownloadTask("test", "В очереди").active)
        assertEquals("low", youtubeQuality(128))
        assertEquals("hq", youtubeQuality(null))
    }

    @Test
    fun favoriteTimeRecordsTheLikeInsteadOfTheEarlierPlaylistImport() {
        val old = Track("yt-a", "Title", "Artist", source = "yt", remote = "a", addedAt = 10L)
        val recent = old.withFavorite(true, 100L)
        assertEquals(100L, recent.addedAt)
        assertEquals(100L, recent.withFavorite(true, 200L).addedAt)
        val removed = recent.withFavorite(false, 300L)
        assertEquals(100L, removed.addedAt)
        assertEquals(400L, removed.withFavorite(true, 400L).addedAt)
    }

    @Test
    fun followedArtistsOpenInTheirOwnServiceIncludingLegacyIds() {
        assertEquals("yt", FollowedArtist("UCwLZi-vbr6x1IpXFZiDvDqA", "METAN", null).performer().source)
        assertEquals("sc", FollowedArtist("sc:123", "A", null).performer().source)
        assertEquals("123", FollowedArtist("sc:123", "A", null).performer().id)
        assertEquals("ya", FollowedArtist("123", "A", null).performer().source)
        assertEquals("sp", FollowedArtist("sp:abc", "A", null).performer().source)
    }

    @Test
    fun oldYoutubeCacheIsUpgradedOnlyOnceAndLocalArtIsKept() {
        val dir = java.io.File("covers")
        val key = java.util.UUID.nameUUIDFromBytes("yt-test".toByteArray())
        val track = Track("yt-test", "Test", "Artist", source = "yt")
        assertTrue(track.copy(art = java.io.File(dir, "$key-hd.jpg").path).needsYoutubeCoverUpdate(dir))
        assertFalse(track.copy(art = java.io.File(dir, coverFileName(track)).path).needsYoutubeCoverUpdate(dir))
        assertFalse(track.copy(art = "custom.jpg").needsYoutubeCoverUpdate(dir))
    }

    val t = Track("a", "One", "Artist", ms = 50000)
    val s = Song(t, "file", 1L, null, null, null, null, null, 0, 0, null, 0)

    @Test
    fun matchingRequiresDuration() {
        assertTrue(matches(t, "ONE", "artist", 51500))
        assertFalse(matches(t, "One", "Artist", 53000))
        assertFalse(matches(t, "One", "Artist", 0))
    }

    @Test
    fun excludesUnavailable() {
        assertEquals(
            listOf(s),
            rank(
                listOf(s, s.copy(path = null), s.copy(track = t.copy(banned = true))),
                Profile(),
                null,
                0,
                emptySet(),
            ),
        )
    }

    @Test
    fun unknownTempoIsNotZero() {
        val p = Profile(filters = listOf("90-130", "", "", "", "", "", ""))
        assertEquals(listOf(s), rank(listOf(s, s.copy(bpm = 140)), p, null, 0, emptySet()))
    }

    @Test
    fun acousticPreference() {
        val a = s.copy(energy = .05f)
        val b = s.copy(energy = .98f)
        assertEquals(b, rank(listOf(a, b), Profile(), null, 4, emptySet()).first())
        assertEquals(a, rank(listOf(b, a), Profile(), null, 5, emptySet()).first())
    }

    @Test
    fun avoidsRepeats() {
        val b =
            s.copy(
                track = t.copy(id = "b"),
                lastAt = System.currentTimeMillis(),
                countPlayed = 1,
                skips = 1,
            )
        assertEquals(s, rank(listOf(b, s), Profile(), b, 0, emptySet()).first())
    }

    @Test
    fun steadySilence() {
        val m = Measure(8000)
        repeat(80000) { m.sample(0.0) }
        assertNull(m.result("a").bpm)
    }

    @Test
    fun pureTone() {
        val m = Measure(44100)
        repeat(441000) { m.sample(.125 * kotlin.math.sin(2 * Math.PI * 110 * it / 44100)) }
        assertNull(m.result("sine").bpm)
    }

    @Test
    fun pulseTrain() {
        val m = Measure(8000)
        repeat(80000) { m.sample(if (it % 4000 < 80) .5 else 0.0) }
        assertEquals(120, m.result("a").bpm)
    }
}
