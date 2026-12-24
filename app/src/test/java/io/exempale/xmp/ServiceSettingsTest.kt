package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class ServiceSettingsTest {
    @Test fun validateApplicationSettings() {
        val url = "https://music.example.org/soundcloud/token"
        assertTrue(validOAuthSettings("example-123", url))
        assertFalse(validOAuthSettings("", url))
        for (bad in listOf("https:", "http://example.org", "https://user@example.org", "$url?test", "$url#test", "https://host:99999")) {
            assertFalse(validOAuthSettings("example-123", bad))
        }
    }

    @Test fun androidSearchMatchesArtistsTitlesAndAlbums() {
        val track = Track("1", "Часы", "Группа", "Время")
        for (term in listOf("", "часы", "ГРУППА", "Время", "Группа Часы", "часы группа"))
            assertTrue(track.matchesMediaSearch(term))
        assertFalse(track.matchesMediaSearch("чужой трек"))
    }
}
