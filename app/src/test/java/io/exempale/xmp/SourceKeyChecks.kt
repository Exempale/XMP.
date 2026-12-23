package io.exempale.xmp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ключи треков разных сервисов: mediaId и ключи очереди синхронизации. */
class SourceKeyChecks {
    @Test
    fun confirmationNeverAcknowledgesAnotherServicesIdenticalId() {
        val actions = listOf(
            PendingSyncAction("42", true),
            PendingSyncAction("sc-42", false),
            PendingSyncAction("sp-42", true),
        )
        assertEquals(listOf(actions[0]), confirmedForSource("ya", actions, setOf("42")))
        assertEquals(emptyList<PendingSyncAction>(), confirmedForSource("sc", actions, setOf("42")))
        assertEquals(listOf(actions[1]), confirmedForSource("sc", actions, emptySet()))
        assertEquals(listOf(actions[2]), confirmedForSource("sp", actions, setOf("42")))
    }

    @Test
    fun searchResultsUseOnlySelectedService() {
        val ya = io.exempale.provider.Remote("42", "Song", "Artist", "", null, 1000, null, null)
        val sc = ya.copy(source = "sc")
        val saved = ya.asSong().copy(track = ya.asSong().track.copy(liked = true))
        val selected = mergeSearchTracks("sc", listOf(saved), listOf(ya, sc))
        assertEquals(listOf("sc"), selected.map { it.track.source })
        assertFalse(selected.single().track.liked)
        val yandex = mergeSearchTracks("ya", listOf(saved), listOf(ya, sc))
        assertTrue(yandex.single().track.liked)
    }

    @Test
    fun yandexKeepsHistoricPrefix() {
        assertEquals("yd-123", trackKey("ya", "123"))
        assertEquals("yd-123", trackKey("ya", "123" as String?))
        assertEquals(Pair("ya", "123"), parseTrackKey("yd-123"))
    }

    @Test
    fun serviceIdsUseSourcePrefix() {
        assertEquals("sc-42", trackKey("sc", "42"))
        assertEquals("sp-abc", trackKey("sp", "abc"))
        assertEquals("yt-dQw4w9WgXcQ", trackKey("yt", "dQw4w9WgXcQ"))
        assertEquals(Pair("sc", "42"), parseTrackKey("sc-42"))
        assertEquals(Pair("sp", "abc"), parseTrackKey("sp-abc"))
    }

    @Test
    fun youtubeIdsKeepInnerDashes() {
        // videoId YouTube может содержать дефис и подчёркивание — их нельзя потерять.
        val key = trackKey("yt", "ab-_-XYZ789")
        assertEquals("yt-ab-_-XYZ789", key)
        assertEquals(Pair("yt", "ab-_-XYZ789"), parseTrackKey(key!!))
    }

    @Test
    fun nonTrackKeysDoNotParse() {
        assertNull(parseTrackKey("stream-medved"))
        assertNull(parseTrackKey("device-1"))
        assertNull(parseTrackKey("stream-abc"))
        assertNull(parseTrackKey("abc-def"))
    }

    @Test
    fun syncKeysAreNamespacedForOtherServices() {
        assertEquals("123", syncKey("ya", "123"))
        assertEquals("sc-42", syncKey("sc", "42"))
        assertEquals(Pair("ya", "123"), parseSyncKey("123"))
        assertEquals(Pair("sc", "42"), parseSyncKey("sc-42"))
        assertEquals(Pair("yt", "ab-_-XYZ789"), parseSyncKey("yt-ab-_-XYZ789"))
    }
}
