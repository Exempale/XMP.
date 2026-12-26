package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class LabelsTest {
    @Test fun preserveUnicode() {
        for (text in listOf("ハスキー", "Хаски", "مرحبا", "한글", "𝄞 ♫", "👩‍🎤", "е́", "Why???"))
            assertEquals(text, text.recoverText("other"))
    }
    @Test fun restoreOnlyDamagedFields() {
        val track = Track("1", "???? (???? …)", "????", "Авторское", liked = true)
        assertEquals(track.copy(title = "夢", artist = "歌手"),
            track.repairLabels("夢", "歌手", "other"))
    }
    @Test fun invalidReplacementIsIgnored() {
        assertEquals("????", "????".recoverText("���"))
        assertEquals("Тест", "Т�ст".recoverText("Тест"))
    }
    @Test fun paleBlueBeatsSmallGoldDetail() {
        val sampler = CoverSampler()
        repeat(70) { sampler.add(218f, .14f, .88f) }
        repeat(5) { sampler.add(42f, .66f, .72f) }
        val colors = requireNotNull(sampler.colors())
        assertTrue(colors.first.blue > colors.first.red)
        assertTrue(colors.first.red > .55f)
        assertTrue(colors.second.red > colors.second.blue)
    }
    @Test fun grayDoesNotInventHue() {
        val sampler = CoverSampler()
        sampler.add(0f, .01f, .9f)
        assertNull(sampler.colors())
    }

    @Test fun lyricsHandleAnnotationsAndMultipleArtists() {
        val t = Track("id", "Полёт (feat. A)", "Б, A", ms = 100000)
        assertTrue(t.lyricMatch("Полет", "Б", 101000))
        assertFalse(t.lyricMatch("Полёт", "В", 101000))
        assertFalse(t.lyricMatch("Полёт", "Б", 151000))
        assertFalse(t.lyricMatch("Полёт (Live)", "Б", 101000))
    }
    @Test fun multipleTimestampsAndOffset() {
        val lines = parseLyrics("[offset:-250]\n[00:02.30][00:01.2]例")
        assertEquals(listOf(950L, 2050L), lines.map { it.time })
    }
    @Test fun unicodeFiles() {
        val text = "ᚠ 漢字 🎧"
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val result = readLyricFile(("\uFEFF" + text).byteInputStream(charset))
            assertEquals(Verse(null, text), parseLyrics(result).single())
        }
    }

    @Test fun missingLyricsStayEmpty() = kotlinx.coroutines.runBlocking {
        val session = LyricsSession(this) { emptyList() }
        session.enabled = true
        session.start(Track("id", "Title", "Artist"))
        assertTrue(requireNotNull(session.existing("id")).await().isEmpty())
    }

    @Test fun preloadOnceAndClearOnTrackChange() = kotlinx.coroutines.runBlocking {
        var requests = 0
        val session = LyricsSession(this) {
            requests++
            listOf(Verse(null, it.title))
        }
        val track = Track("id", "Title", "Artist")
        session.start(track)
        assertNull(session.existing("id"))
        session.enabled = true
        session.start(track)
        session.start(track)
        assertEquals("Title", requireNotNull(session.existing("id")).await().single().words)
        assertEquals(1, requests)
        session.start(track.copy(id = "next"))
        assertNull(session.existing("id"))
        session.stop()
        assertNull(session.existing("next"))
    }

    @Test fun badgeRequiresCatalogIdentity() {
        val file = Track("local", "Song", "Artist")
        assertNull(file.badgeSource())
        for (src in listOf("ya", "yt", "sc", "sp"))
            assertEquals(src, file.copy(source = src, remote = "42").badgeSource())
    }
}
