package io.exempale.xmp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServicePageTest {
    @Test fun providerPages() {
        assertTrue(trustedPage("https://music.youtube.com/", true))
        assertTrue(trustedPage("https://accounts.google.com:443/", true))
        assertTrue(trustedPage("https://oauth.yandex.ru/authorize", false))
        assertTrue(trustedPage("https://music.yandex.ru/#done", false))
    }

    @Test fun providerIsolation() {
        assertFalse(trustedPage("https://music.youtube.com", false))
        assertFalse(trustedPage("https://passport.yandex.ru", true))
    }

    @Test fun rejectsOtherDestinations() {
        for (url in listOf("file:///data/", "http://google.com", "https://notgoogle.com",
            "https://google.com.example.org", "https://other@google.com", "https://google.com:444", "bad url")) {
            assertFalse(url, trustedPage(url, true))
        }
    }
}
