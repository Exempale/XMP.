package io.exempale.provider

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Мост воспроизведения Spotify Premium (протокол librespot). Клиент каталога работает без него:
 * Web API не отдаёт аудиопоток, расшифровка оригинальных записей возможна только через
 * librespot-сессию. Приложение подключает реализацию, если она доступна.
 */
interface SpotifyAudio {
    /** Прямая ссылка или локальный адрес расшифрованной записи, null — нет потока. */
    suspend fun stream(id: String): String?

    /** Сохраняет расшифрованную запись во временный файл для скачивания, null — нет потока. */
    suspend fun download(id: String): String?
}

object SpotifyBridge {
    @Volatile var audio: SpotifyAudio? = null
}

/**
 * Клиент Spotify по мотивам SpotAPI: каталог и аккаунт через Web API с токеном веб-плеера,
 * который обменивается на cookie sp_dc. Публичные данные доступны и без cookie, но для
 * медиатеки нужна своя сессия. Управление воспроизведением не используется: плеер Spotify
 * недоступен на устройстве XMP.
 */
class Spotify internal constructor(private val spDc: String, testing: OkHttpClient?) : MusicProvider {
    constructor(spDc: String) : this(spDc, null)

    companion object {
        const val SOURCE = "sp"
        private const val API = "https://api.spotify.com/v1"
        private val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    }

    private val client =
        testing
            ?: OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val builder = request.newBuilder().header("Accept", "application/json")
                    if (request.url.host == "api.spotify.com")
                        builder.header("app-platform", "WebPlayer")
                    chain.proceed(builder.build())
                }
                .build()

    private val tokenMutex = Mutex()
    private var cachedToken: String? = null
    private var cachedUntil: Long = 0

    /** Токен веб-плеера: новый эндпоинт /api/token, при его отсутствии — старый get_access_token. */
    private suspend fun accessToken(): String = withContext(Dispatchers.IO) {
        tokenMutex.withLock {
            val now = System.currentTimeMillis()
            cachedToken?.takeIf { now < cachedUntil }?.let { return@withContext it }
            val hosts = listOf(
                "https://open.spotify.com/api/token?reason=transport&productType=web_player",
                "https://open.spotify.com/get_access_token?reason=transport&productType=web_player",
            )
            var token: String? = null
            var until = 0L
            for (host in hosts) {
                val request =
                    Request.Builder()
                        .url(host.toHttpUrl())
                        .header("User-Agent", UA)
                        .header("Cookie", "sp_dc=$spDc")
                        .get()
                        .build()
                client.newCall(request).execute().use { r ->
                    if (!r.isSuccessful) return@use
                    val data = json.parseToJsonElement(requireNotNull(r.body).string()).jsonObject
                    token = data.str("accessToken") ?: return@use
                    until = data.long("accessTokenExpirationTimestamp") ?: now + 3_000_000
                }
                if (token != null) break
            }
            val value =
                token ?: throw ProviderException("Сессия Spotify недействительна. Войдите снова.")
            cachedToken = value
            cachedUntil = if (until > now) until - 60_000 else now + 3_000_000
            value
        }
    }

    private suspend fun call(build: (HttpUrl.Builder) -> Request.Builder): JsonElement =
        withContext(Dispatchers.IO) {
            var refreshed = false
            while (true) {
                var retry = false
                var error: ProviderException? = null
                var result: JsonElement? = null
                val request =
                    build((API).toHttpUrl().newBuilder())
                        .header("Authorization", "Bearer ${accessToken()}")
                        .build()
                client.newCall(request).execute().use { r ->
                    val body = requireNotNull(r.body).string()
                    when {
                        r.code == 401 && !refreshed -> {
                            refreshed = true
                            cachedToken = null
                            retry = true
                        }
                        r.code == 401 ->
                            error = ProviderException("Сессия Spotify истекла. Войдите снова.")
                        !r.isSuccessful -> {
                            val reason =
                                runCatching {
                                    json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.str("message")
                                }.getOrNull()
                            error = ProviderException(reason ?: "Spotify · HTTP ${r.code}")
                        }
                        else -> result = json.parseToJsonElement(body.ifBlank { "{}" })
                    }
                }
                if (retry) continue
                error?.let { throw it }
                return@withContext result ?: json.parseToJsonElement("{}")
            }
            @Suppress("UNREACHABLE_CODE") json.parseToJsonElement("{}")
        }

    private suspend fun get(path: String, params: Map<String, String> = emptyMap()) = call { b ->
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        Request.Builder().url(b.build()).get()
    }

    private suspend fun send(method: String, path: String, params: Map<String, String>) = call { b ->
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        val body = "{}".toRequestBody("application/json".toMediaType())
        if (method == "PUT") Request.Builder().url(b.build()).put(body)
        else Request.Builder().url(b.build()).delete()
    }

    private fun parseTrack(t: JsonElement): Remote? {
        if (t !is JsonObject) return null
        if (t.str("type") != null && t.str("type") != "track") return null
        val id = t.str("id") ?: return null
        val album = t.obj("album")
        val cover = album?.array("images")?.firstOrNull()?.str("url")
        val artists = t.array("artists")
        return Remote(
            id,
            t.str("name") ?: return null,
            artists.mapNotNull { it.str("name") }.joinToString(),
            album?.str("name").orEmpty(),
            cover,
            t.long("duration_ms") ?: 0,
            null,
            album?.str("release_date")?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull(),
            album?.str("id"),
            artists.mapNotNull { a ->
                Performer(a.str("id"), a.str("name") ?: return@mapNotNull null, null, SOURCE)
            },
            SOURCE,
        )
    }

    private fun parseAlbum(a: JsonElement): Album? {
        if (a !is JsonObject) return null
        val id = a.str("id") ?: return null
        val title = a.str("name") ?: return null
        val artist = a.array("artists").mapNotNull { it.str("name") }.joinToString()
        return Album(id, title, artist, a.array("images").firstOrNull()?.str("url"), SOURCE)
    }

    private fun parsePerformer(a: JsonElement): Performer? {
        if (a !is JsonObject) return null
        val id = a.str("id") ?: return null
        val name = a.str("name") ?: return null
        return Performer(id, name, a.array("images").firstOrNull()?.str("url"), SOURCE)
    }

    /** Статус подписки из профиля; поле product Spotify постепенно убирает из Web API. */
    suspend fun product(): String? = runCatching { get("/me").str("product") }.getOrNull()

    /**
     * Определение Premium без поля product: для аккаунтов Free эфемерный плеер отвечает
     * 403 PREMIUM_REQUIRED, Premium-аккаунт получает обычный ответ (даже без активных устройств).
     */
    suspend fun premium(): Boolean? {
        product()?.let { return it == "premium" }
        return withContext(Dispatchers.IO) {
            val request =
                Request.Builder().url((API + "/me/player").toHttpUrl())
                    .header("Authorization", "Bearer ${accessToken()}")
                    .get()
                    .build()
            client.newCall(request).execute().use { r ->
                if (r.isSuccessful) {
                    true
                } else {
                    val body = requireNotNull(r.body).string()
                    val reason =
                        runCatching {
                            json.parseToJsonElement(body).jsonObject["error"]?.jsonObject?.str("reason")
                        }.getOrNull()
                    when (reason) {
                        "PREMIUM_REQUIRED" -> false
                        else -> null
                    }
                }
            }
        }
    }

    override suspend fun account(): String =
        get("/me").str("id") ?: throw ProviderException("Нет профиля Spotify")

    override suspend fun downloadInfo(id: String): List<AudioVariant> {
        // Оригинальный поток доступен только через librespot-мост, Web API его не отдаёт.
        val bridge = SpotifyBridge.audio ?: return emptyList()
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val stream = bridge.stream(id) ?: return emptyList()
        return listOf(AudioVariant("ogg_vorbis", 320, stream, false, SOURCE))
    }

    override suspend fun files(id: String, quality: String, codecs: List<String>): List<String> {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val bridge = SpotifyBridge.audio ?: return emptyList()
        val stream = bridge.stream(id) ?: return emptyList()
        return listOf(stream)
    }

    override suspend fun entries(uid: String): Map<String, Long?> {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        val out = mutableMapOf<String, Long?>()
        var offset = 0
        while (true) {
            val page = get("/me/tracks", mapOf("limit" to "50", "offset" to offset.toString()))
            val rows = page.array("items")
            if (rows.isEmpty()) break
            for (row in rows) {
                val track = row.obj("track") ?: continue
                val id = track.str("id") ?: continue
                val at = row.str("added_at")?.let { t ->
                    runCatching { format.parse(t)?.time }.getOrNull()
                }
                out[id] = at
            }
            offset += 50
            if (rows.size < 50 || offset >= 2000) break
        }
        return out
    }

    override suspend fun change(uid: String, id: String, value: Boolean) {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        if (value) send("PUT", "/me/tracks", mapOf("ids" to id))
        else send("DELETE", "/me/tracks", mapOf("ids" to id))
    }

    override suspend fun details(ids: List<String>): List<Remote> =
        ids.chunked(50).flatMap { chunk ->
            val r = get("/tracks", mapOf("ids" to chunk.joinToString(",")))
            r.array("tracks").mapNotNull(::parseTrack)
        }

    override suspend fun playlists(uid: String): List<CollectionRef> {
        val out = mutableListOf<CollectionRef>()
        var offset = 0
        while (true) {
            val page = get("/me/playlists", mapOf("limit" to "50", "offset" to offset.toString()))
            val rows = page.array("items")
            if (rows.isEmpty()) break
            for (row in rows) {
                val id = row.str("id") ?: continue
                val name = row.str("name") ?: continue
                // Показываем только свои и совместные списки: чужие не переносятся в медиатеку.
                val own = row.obj("owner")?.str("id") == uid || row.bool("collaborative") == true
                if (own) out += CollectionRef(id, name)
            }
            offset += 50
            if (rows.size < 50) break
        }
        return out
    }

    override suspend fun playlist(uid: String, kind: String): List<Remote> {
        require(kind.matches(Regex("[A-Za-z0-9]+")))
        val out = mutableListOf<Remote>()
        var offset = 0
        while (true) {
            val page =
                get("/playlists/$kind/tracks", mapOf("limit" to "100", "offset" to offset.toString()))
            val rows = page.array("items")
            if (rows.isEmpty()) break
            rows.mapNotNull { it.obj("track")?.let(::parseTrack) }.forEach { out += it }
            offset += 100
            if (rows.size < 100 || offset >= 1000) break
        }
        return out
    }

    override suspend fun search(text: String, page: Int): Results {
        val offset = (page * 50).toString()
        val r =
            get(
                "/search",
                mapOf(
                    "q" to text,
                    "type" to "track,artist,album",
                    "limit" to "50",
                    "offset" to offset,
                ),
            )
        val tracks = r.obj("tracks")?.array("items").orEmpty()
        val artists = r.obj("artists")?.array("items").orEmpty()
        val albums = r.obj("albums")?.array("items").orEmpty()
        return Results(
            tracks.mapNotNull(::parseTrack),
            artists.mapNotNull(::parsePerformer),
            albums.mapNotNull(::parseAlbum),
        )
    }

    override suspend fun artist(id: String): ArtistPage {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val info = get("/artists/$id")
        val artist = parsePerformer(info) ?: throw ProviderException("Исполнитель не найден")
        val top =
            get("/artists/$id/top-tracks", mapOf("market" to "from_token"))
                .array("tracks")
                .mapNotNull(::parseTrack)
        val albums =
            get("/artists/$id/albums", mapOf("limit" to "20", "include_groups" to "album,single"))
                .array("items")
                .mapNotNull(::parseAlbum)
        return ArtistPage(artist, top, albums, emptyList())
    }

    override suspend fun artistTracks(id: String, page: Int): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        if (page > 0) return emptyList()
        return get("/artists/$id/top-tracks", mapOf("market" to "from_token"))
            .array("tracks")
            .mapNotNull(::parseTrack)
    }

    override suspend fun album(id: String): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val data = get("/albums/$id", mapOf("market" to "from_token"))
        val title = data.str("name").orEmpty()
        val year = data.str("release_date")?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()
        val cover = data.array("images").firstOrNull()?.str("url")
        val artists = data.array("artists").mapNotNull { it.str("name") }.joinToString()
        return data.array("tracks").mapNotNull { row ->
            parseTrack(row)?.copy(album = title, year = year, cover = cover, artist = artists)
        }
    }

    override suspend fun chart() = emptyList<Remote>()

    override suspend fun releases() = emptyList<String>()

    override suspend fun stations() = emptyList<Station>()

    override suspend fun station(id: String) = emptyList<Remote>()

    override suspend fun wave(after: String?) = emptyList<Remote>()

    override suspend fun similar(id: String) = emptyList<Remote>()
}
