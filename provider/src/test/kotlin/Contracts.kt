package io.exempale.provider

import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class Contracts {
    @Test
    fun loginProtection() {
        val one = Login("1234567890")
        val two = Login("1234567890")
        assertTrue(one.url.startsWith("https://oauth.yandex.ru/authorize?"))
        assertTrue(one.url.contains("code_challenge_method=S256"))
        assertNotEquals(one.url, two.url)
        assertFalse(one.url.contains("code_verifier"))
        assertFalse(one.url.contains("client_secret"))
    }

    @Test
    fun pkceVector() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
    }

    private val requests = mutableListOf<Request>()

    private fun api(vararg data: String): MusicProvider {
        val iterator = data.iterator()
        val client =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    requests.add(request)
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            ("{\"result\":" + iterator.next() + "}").toResponseBody(
                                "application/json".toMediaType()
                            )
                        )
                        .build()
                }
                .build()
        return Yandex("fixture", client)
    }

    @Test
    fun discoveryAndMultiDiscAlbum() = runBlocking {
        val a = api(
            """{"albums":{"results":[{"id":42,"title":"Same"},{"id":43,"title":"Same"}]}}""",
            """{"title":"Same","volumes":[[{"id":3,"title":"A"},{"id":1,"title":"B"}],[{"id":7,"title":"C"}]]}""",
            """{"chart":{"tracks":[{"track":{"id":8,"title":"Hit"}}]}}""",
            """{"newReleases":[4,5]}""",
            """[{"station":{"id":{"type":"genre","tag":"rock"},"name":"Rock"}}]""",
            """{"sequence":[{"track":{"id":9,"title":"Song"}}]}"""
        )
        val albums = a.search("Same").albums
        assertEquals(listOf("42","43"), albums.map { it.id })
        assertEquals(listOf("3","1","7"), a.album(requireNotNull(albums.last().id)).map { it.id })
        assertTrue(requests.last().url.encodedPath.endsWith("/albums/43/with-tracks"))
        assertEquals("8",a.chart().single().id)
        assertEquals(listOf("4","5"),a.releases())
        assertEquals("9",a.station(a.stations().single().id).single().id)
    }

    @Test
    fun artistNavigationAndRadio() = runBlocking {
        val provider = api(
            """{"artists":{"results":[{"name":"A","id":13},{"name":"A","id":17}]}}""",
            """{"artist":{"name":"A","id":17,"cover":{"uri":"avatars.yandex.net/photo/%%"}},"popularTracks":[{"id":"4","title":"Hit"}],"albums":[{"id":7,"title":"LP"}],"similarArtists":[{"id":2,"name":"B"}]}""",
            """{"sequence":[{"track":{"id":8,"title":"Next"}}]}"""
        )
        val id = requireNotNull(provider.search("A").artists.last().id)
        val info = provider.artist(id)
        assertTrue(requests.last().url.encodedPath.endsWith("/artists/17/brief-info"))
        assertEquals("https://avatars.yandex.net/photo/400x400", info.artist.photo)
        assertEquals("4", info.tracks.single().id)
        assertEquals("7", info.albums.single().id)
        assertEquals("2", info.similar.single().id)
        assertEquals("8", provider.station("artist:$id").single().id)
        assertTrue(requests.last().url.encodedPath.endsWith("/rotor/station/artist:17/tracks"))
    }

    @Test
    fun artistCatalogueUsesPageAndPreservesCredits() = runBlocking {
        val provider = api("""{"tracks":[{"id":"4","title":"Hit","artists":[{"id":17,"name":"A"},{"id":2,"name":"B"}]}]}""")
        val track = provider.artistTracks("17", 2).single()
        assertEquals(listOf("17", "2"), track.performers.map { it.id })
        assertTrue(requests.last().url.encodedPath.endsWith("/artists/17/tracks"))
        assertEquals("2", requests.last().url.queryParameter("page"))
        assertEquals("50", requests.last().url.queryParameter("page-size"))
    }

    @Test
    fun accountAndLibrary() = runBlocking {
        val a =
            api(
                """{"account":{"uid":15}}""",
                """{"library":{"tracks":[{"id":"19"},{"id":19},{"id":6}]}}""",
            )
        assertEquals(setOf("19", "6"), a.likes(a.account()))
        assertEquals("/users/15/likes/tracks", requests.last().url.encodedPath)
    }

    @Test
    fun writes() = runBlocking {
        val a = api("""{"revision":7}""", """{"revision":8}""")
        a.change("1", "7", true)
        a.change("1", "7", false)
        assertEquals("add-multiple", requests[0].url.pathSegments.last())
        assertEquals("remove", requests[1].url.pathSegments.last())
        assertEquals("7", (requests[0].body as FormBody).value(0))
    }

    @Test
    fun invalidLibraryDoesNotBecomeEmpty() = runBlocking {
        val a = api("""{"wrong":[]}""")
        assertTrue(runCatching { a.likes("1") }.isFailure)
    }

    @Test
    fun pagingAndWave() = runBlocking {
        val a =
            api(
                """{"tracks":{"results":[{"id":7,"title":"B"}]}}""",
                """{"sequence":[{"track":{"id":8,"title":"C"}}]}""",
            )
        assertEquals("7", a.search("abc", 2).songs.first().id)
        assertEquals("2", requests[0].url.queryParameter("page"))
        assertEquals("8", a.wave().first().id)
    }

    @Test
    fun yandexWaveContinuationKeepsServiceOrder() = runBlocking {
        val a = api("""{"sequence":[{"track":{"id":8,"title":"C"}},{"track":{"id":3,"title":"A"}}]}""")
        assertEquals(listOf("8","3"),a.wave("7").map { it.id })
        assertEquals("/rotor/station/user:onyourwave/tracks",requests.single().url.encodedPath)
        assertEquals("7",requests.single().url.queryParameter("queue"))
    }

    @Test
    fun playlistResolution() = runBlocking {
        val a =
            api(
                """{"tracks":[{"id":5},{"id":3,"track":{"id":3,"title":"B"}}]}""",
                """[{"id":5,"title":"A"}]""",
            )
        assertEquals(listOf("A", "B"), a.playlist("1", "2").map { it.title })
    }

    @Test
    fun downloadInfoParses() = runBlocking {
        val a =
            api(
                """[{"codec":"mp3","bitrate_in_kbps":320,"gain":false,"preview":false,""" +
                    """"download_info_url":"https://music.yandex.net/xml/3.xml","direct":false}]"""
            )
        val v = a.downloadInfo("3").single()
        assertEquals("mp3", v.codec)
        assertEquals(320, v.kbps)
        assertFalse(v.preview)
    }

    @Test
    fun downloadInfoRejectsForeignHost() = runBlocking {
        val a =
            api(
                """[{"codec":"mp3","bitrate_in_kbps":320,"preview":false,""" +
                    """"download_info_url":"https://evil.example.org/x.xml"}]"""
            )
        assertTrue(a.downloadInfo("3").isEmpty())
    }

    private fun variant(codec: String, kbps: Int, preview: Boolean = false) =
        AudioVariant(codec, kbps, "https://music.yandex.net/x.xml", preview)

    @Test
    fun bestOrderPrefersLossless() {
        val list = listOf(variant("mp3", 320), variant("flac", 1411), variant("mp3", 128))
        assertEquals(
            listOf("flac", 320, 128),
            pickVariants(list, null).map { if (it.codec == "flac") "flac" else it.kbps },
        )
    }

    @Test
    fun capLimitsAndFallsBack() {
        val list = listOf(variant("mp3", 320), variant("mp3", 128), variant("flac", 1411))
        val picked = pickVariants(list, 128)
        assertEquals(listOf(128, 320), picked.map { it.kbps })
        assertFalse(picked.any { it.codec == "flac" })
    }

    @Test
    fun previewsExcluded() {
        assertTrue(pickVariants(listOf(variant("mp3", 64, preview = true)), null).isEmpty())
    }

    @Test
    fun fileInfoSignVector() {
        assertEquals(
            "tbeTp+1/4PaFvrZPSuXzmjrD6Qr8QEDx+au3PNh8SGc",
            fileInfoSign("12345", "hq", listOf("mp3"), "raw", 1700000000L),
        )
    }

    @Test
    fun filesParsesRawUrls() = runBlocking {
        val a =
            api(
                """{"downloadInfo":{"track_id":"3","quality":"hq","codec":"mp3","transport":"raw",""" +
                    """"urls":["https://storage.mds.yandex.net/f","http://insecure/x"]}}"""
            )
        assertEquals(listOf("https://storage.mds.yandex.net/f"), a.files("3", "hq", listOf("mp3")))
    }

    @Test
    fun filesParsesSnakeCaseFallback() = runBlocking {
        val a =
            api(
                """{"download_info":{"transport":"raw","urls":["https://storage.mds.yandex.net/f"]}}"""
            )
        assertEquals(listOf("https://storage.mds.yandex.net/f"), a.files("3", "hq", listOf("mp3")))
    }

    @Test
    fun filesSkipsEncryptedTransport() = runBlocking {
        val a = api("""{"downloadInfo":{"transport":"encraw","key":"ff","urls":["https://s/f"]}}""")
        assertTrue(a.files("3", "hq", listOf("mp3")).isEmpty())
    }

    @Test
    fun storageSignVector() {
        val xml =
            "<download-info><host>music-storage.yandex.net</host>" +
                "<path>/3_2</path><ts>123</ts><s>abc</s></download-info>"
        assertEquals(
            "https://music-storage.yandex.net/get-mp3/85f4193a3c718c852ec66f0cfac4f7d8/123/3_2",
            Storage.link(xml.toByteArray()),
        )
    }

    @Test
    fun storageRejectsSuspiciousXml() {
        fun xml(host: String = "music-storage.yandex.net", path: String = "/3_2") =
            "<download-info><host>$host</host><path>$path</path><ts>123</ts><s>abc</s>" +
                "</download-info>"
        assertTrue(
            runCatching { Storage.link(xml(host = "evil.example.org").toByteArray()) }.isFailure
        )
        assertTrue(runCatching { Storage.link(xml(path = "/a/../../etc").toByteArray()) }.isFailure)
        assertTrue(runCatching { Storage.link(xml(path = "/a b").toByteArray()) }.isFailure)
    }
}
