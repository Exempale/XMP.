package io.exempale.xmp

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RadioTest {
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
    fun missingTitleDoesNotInventSong() {
        assertNull(obj("""{"title":null}""").airSong())
    }
}
