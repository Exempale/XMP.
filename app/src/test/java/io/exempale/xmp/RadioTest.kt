package io.exempale.xmp

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RadioTest {
    @Test fun expiredHistoryPreviewIsUnavailable() {
        val track = obj("""{"preview_url":"https://example.org/a.mp3?hdnea=exp=1798153353~acl=/a*~data=x"}""")
        assertNull(track.stationAudio(1798153354))
        assertNull(track.stationAudio(1798153345))
        assertNotNull(track.stationAudio(1798153300))
    }

    @Test fun fallsThroughToValidPreview() {
        val track = obj("""{"custom_clip_url":"https://example.org/a?expires=1700000000","preview_url":"/uploads/b.mp3"}""")
        assertEquals("https://www.radiomedved.ru/uploads/b.mp3", track.stationAudio(1798153354))
    }

    @Test fun creditOrderMayDifferButMustIncludeEveryone() {
        val row = AirSong("One", "A/B", null, null)
        assertTrue(row.matches("One", "B, A"))
        assertFalse(row.matches("One", "B"))
        assertFalse(row.matches("One (live)", "B, A"))
    }

    @Test fun liveChannelsUseSeparateStreamsAndMetadata() {
        val zoomer = Broadcast.ZOOMER
        assertEquals("https://air.radiomedved.ru/mzr320_main", zoomer.url)
        assertEquals("now-playing?channel=zoomer", zoomer.nowPath)
        assertEquals("history?channel=zoomer", zoomer.historyPath)
        assertEquals("history?channel=medved", Broadcast.MEDVED.historyPath)
        assertNotEquals(Broadcast.MEDVED.url, zoomer.url)
        assertEquals(zoomer, zoomer.mediaId.broadcast())
        assertEquals(Broadcast.MEDVED, LIVE_ID.broadcast())
    }

    @Test fun onlyLiveStreamsBypassTheCache() {
        assertTrue("stream-zoomer".isLiveRadio())
        assertTrue(LIVE_ID.isLiveRadio())
        assertFalse("stream-medved-track-123".isLiveRadio())
        assertFalse("stream-podcast-456".isLiveRadio())
        assertFalse(null.isLiveRadio())
    }

    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun pastPlaysKeepEarlierRepeats() {
        val now =
            obj("""{"title":"Test","artist":"One","startedAt":"2026-12-21T18:15:13.010Z"}""")
                .airSong()
        val history =
            obj(
                    """{"items":[
 {"title":"Test","artist":"One","played_at":"2026-12-21T18:15:13.008Z"},
 {"title":"Test","artist":"One","played_at":"2026-12-21T17:15:13.008Z"},
 {"title":"Private","hidden":true}]}"""
                )
                .airHistory(now)
        assertEquals(1, history.size)
        assertEquals(17, history.single().at!!.atZone(java.time.ZoneOffset.UTC).hour)
    }

    @Test
    fun matchRequiresArtistAndVersion() {
        val row = AirSong("Ёлка", "ABC/DEF", null, null)
        assertTrue(row.matches("елка", "Abc, Def"))
        assertFalse(row.matches("Ёлка (Remix)", "ABC/DEF"))
        assertFalse(row.matches("Ёлка", "ABC"))
    }

    @Test
    fun podcastLinksAndDurations() {
        val episodes =
            obj(
                    """{"items":[{"id":"00003","title":"Zoomer Club","episodes":[
 {"id":1,"duration":"01:01:32","preview_url":"/uploads/podcasts/one.mp3"},
 {"id":2,"duration":"59:24","preview_url":"/uploads/podcasts/two.mp3"},
 {"id":3,"preview_url":"https://other.invalid/file.mp3"},
 {"id":4,"preview_url":null}]},
 {"is_hidden":true,"episodes":[{"id":5,"preview_url":"/uploads/podcasts/five.mp3"}]}]}"""
                )
                .shows()
        assertEquals(listOf(3692000L, 3564000L), episodes.map { it.ms })
        assertEquals("https://www.radiomedved.ru/uploads/podcasts/one.mp3", episodes.first().url)
    }

    @Test
    fun stationAudioUsesTrackIdAndPrefersUploadedClip() {
        assertEquals(18L, obj("""{"id":18,"title":"A","artist":"B"}""").airSong()?.stationId)
        assertEquals(19L, obj("""{"trackId":19,"title":"A","artist":"B"}""").airSong()?.stationId)
        assertEquals("https://www.radiomedved.ru/uploads/clip.mp3",
            obj("""{"track":{"custom_clip_url":"/uploads/clip.mp3","preview_url":"https://example.com/demo.m4a"}}""").stationAudio())
        assertEquals("https://example.com/demo.m4a",
            obj("""{"track":{"custom_clip_url":null,"preview_url":"https://example.com/demo.m4a"}}""").stationAudio())
        assertNull(obj("""{"track":{"preview_url":null}}""").stationAudio())
    }

    @Test
    fun medvedShowMatchesOnlyItsOwnBroadcastDateInMoscow() {
        val rows = obj("""{"items":[{"id":"3","title":"Zoomer Club","episodes":[
            {"id":61,"num":"008","date":"16-12-2026","preview_url":"/uploads/podcasts/one.mp3"},
            {"id":60,"num":"007","date":"09-12-2026","preview_url":"/uploads/podcasts/two.mp3"}]}]}""").shows()
        val show = obj("""{"title":"Medved Zoomer Club","artist":"Radio Medved","track_id":945,
            "played_at":"2026-12-15T21:15:00Z"}""").airSong()!!
        assertEquals(945L, show.stationId)
        assertEquals("Zoomer Club · №008", show.episodeOnAirDate(rows)?.name)
        val missing = show.copy(at = java.time.Instant.parse("2026-12-23T18:00:00Z"))
        assertNull(missing.episodeOnAirDate(rows))
        assertEquals(2, missing.episodesIn(rows).size)
        assertTrue(show.copy(artist = "Another artist").episodesIn(rows).isEmpty())
        assertTrue(show.copy(title = "Other show").episodesIn(rows).isEmpty())
    }

    @Test
    fun missingTitleDoesNotInventSong() {
        assertNull(obj("""{"title":null}""").airSong())
    }
}
