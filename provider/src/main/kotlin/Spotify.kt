package io.exempale.provider

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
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

/** In-process audio transport. Spotify audio is retained in the client's encrypted cache. */
interface SpotifyAudio {
    suspend fun stream(id: String, quality: String): String?
    suspend fun cache(id: String, quality: String, progress: suspend (Long) -> Unit): Long
    suspend fun disconnect()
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
class Spotify internal constructor(private val spDc: String, testing: OkHttpClient?, private val oauth: (suspend (Boolean) -> String)? = null) : MusicProvider {
    constructor(tokens: suspend (Boolean) -> String) : this("", null, tokens)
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
    private suspend fun accessToken(refresh: Boolean = false): String = withContext(Dispatchers.IO) {
        oauth?.let { return@withContext it(refresh) }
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
                    val data = runCatching { json.parseToJsonElement(requireNotNull(r.body).string()).jsonObject }.getOrNull()
                        ?: return@use
                    if (data.bool("isAnonymous") == true) return@use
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

    /** Credentials for the embedded Premium playback session, kept in memory only. */
    suspend fun nativeSessionCredentials(): Pair<String, String> {
        val uid = account()
        if (product()?.let { it != "premium" } == true)
            throw ProviderException("Для Spotify нужен Premium")
        return uid to accessToken()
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
                        .header("Authorization", "Bearer ${accessToken(refreshed)}")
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
                            error = ProviderException(reason ?: "Spotify · HTTP ${r.code}", r.code)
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
        b.addPathSegments(path.trimStart('/'))
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        Request.Builder().url(b.build()).get()
    }

    private suspend fun send(method: String, path: String, params: Map<String, String> = emptyMap(), payload: String = "{}") = call { b ->
        b.addPathSegments(path.trimStart('/'))
        params.forEach { (k, v) -> b.addQueryParameter(k, v) }
        val body = payload.toRequestBody("application/json".toMediaType())
        Request.Builder().url(b.build()).method(method, body)
    }

    suspend fun startPlayback(ids: List<String>) {
        require(ids.isNotEmpty() && ids.all { it.matches(Regex("[A-Za-z0-9]+")) })
        val body = buildJsonObject {
            putJsonArray("uris") { ids.take(50).forEach { add("spotify:track:$it") } }
        }
        send("PUT", "/me/player/play", payload = body.toString())
    }

    suspend fun addToQueue(id: String) {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        send("POST", "/me/player/queue", mapOf("uri" to "spotify:track:$id"))
    }

    private val offlineMutex = Mutex()
    /** Creates or reuses the user's private playlist for offline use in Spotify. */
    suspend fun offlinePlaylist(id: String): String = offlineMutex.withLock {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val uid = account()
        val title = "XMP · Offline"
        val playlistId = playlists(uid).filter { it.title == title }.firstOrNull { ref ->
            val info = get("/playlists/${ref.kind}")
            info.obj("owner")?.str("id") == uid && info.bool("public") == false && info.str("description") == "XMP"
        }?.kind ?: send("POST", "/me/playlists", payload = buildJsonObject {
                put("name", title)
                put("description", "XMP")
                put("public", false)
            }.toString()).str("id")
            ?: throw ProviderException("Spotify не создал плейлист")
        if (playlist(uid, playlistId).none { it.id == id })
            send("POST", "/playlists/$playlistId/items", payload = buildJsonObject {
                putJsonArray("uris") { add("spotify:track:$id") }
            }.toString())
        playlistId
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
            t.obj("external_ids")?.str("isrc"),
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
    suspend fun product(): String? = get("/me").str("product")

    /**
     * Определение Premium без поля product: для аккаунтов Free эфемерный плеер отвечает
     * 403 PREMIUM_REQUIRED подтверждает отсутствие подписки; обычный ответ не доказывает Premium.
     */
    suspend fun premium(): Boolean? {
        when (product()) {
            "premium" -> return true
            "free", "open" -> return false
        }
        return withContext(Dispatchers.IO) {
            val request =
                Request.Builder().url((API + "/me/player").toHttpUrl())
                    .header("Authorization", "Bearer ${accessToken()}")
                    .get()
                    .build()
            client.newCall(request).execute().use { r ->
                if (r.isSuccessful) {
                    null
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
        get("/me").str("id")?.takeIf(String::isNotBlank) ?: throw ProviderException("Нет профиля Spotify")

    override suspend fun downloadInfo(id: String): List<AudioVariant> {
        val stream = SpotifyBridge.audio?.stream(id, "hq") ?: return emptyList()
        return listOf(AudioVariant("ogg_vorbis", 320, stream, false, SOURCE))
    }

    override suspend fun files(id: String, quality: String, codecs: List<String>): List<String> {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        if ("ogg_vorbis" !in codecs) return emptyList()
        val bridge = SpotifyBridge.audio ?: return emptyList()
        val stream = bridge.stream(id, quality) ?: return emptyList()
        return listOf(stream)
    }

    @Volatile private var savedDetails: Map<String, Remote> = emptyMap()

    private suspend fun collection(path: String, legacy: String? = null, consume: (JsonElement) -> Unit) {
        var offset = 0
        var route = path
        val seen = mutableSetOf<String>()
        var total: Long? = null
        while (true) {
            val params = mapOf("limit" to "50", "offset" to offset.toString())
            val page = try { get(route, params) } catch (e: ProviderException) {
                if (offset != 0 || legacy == null || e.statusCode !in setOf(404, 405)) throw e
                route = legacy
                get(route, params)
            }
            val rows = (page as? JsonObject)?.get("items") as? kotlinx.serialization.json.JsonArray
                ?: throw ProviderException("Spotify: неполный ответ коллекции")
            val next = page.str("next")?.takeIf { it.isNotBlank() }
            val size = page.long("total")
            if (total != null && size != null && total != size)
                throw ProviderException("Spotify: коллекция изменилась во время синхронизации")
            if (total == null) total = size
            if (page.long("offset")?.let { it != offset.toLong() } == true ||
                next != null && (rows.isEmpty() || !seen.add(next)))
                throw ProviderException("Spotify: неверный порядок страниц")
            offset += rows.size
            if (total != null && (offset > total || next == null && offset < total))
                throw ProviderException("Spotify: неполный ответ коллекции")
            rows.forEach(consume)
            if (next == null) return
        }
    }

    override suspend fun entries(uid: String): Map<String, Long?> {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        val out = mutableMapOf<String, Long?>()
        val details = mutableMapOf<String, Remote>()
        var unresolved = false
        collection("/me/tracks") { row ->
            if (row is kotlinx.serialization.json.JsonNull) {
                unresolved = true
                return@collection
            }
            if (row !is JsonObject || ("track" !in row && "item" !in row))
                throw ProviderException("Spotify: некорректная запись в лайках")
            val track = row.obj("track") ?: row.obj("item")
            if (track == null) {
                unresolved = true
                return@collection
            }
            if (track.bool("is_local") == true) return@collection
            val id = track.str("id")?.takeIf { it.isNotBlank() }
                ?: throw ProviderException("Spotify: не удалось прочитать список лайков")
            parseTrack(track)?.let { details[id] = it }
            val at = row.str("added_at")?.let { t ->
                runCatching { format.parse(t)?.time }.getOrNull()
            }
            out[id] = at
        }
        if (unresolved && out.isEmpty()) throw ProviderException("Spotify: все записи временно недоступны")
        savedDetails = details
        return out
    }

    override suspend fun change(uid: String, id: String, value: Boolean) {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val method = if (value) "PUT" else "DELETE"
        try {
            send(method, "/me/library", mapOf("uris" to "spotify:track:$id"))
        } catch (e: ProviderException) {
            if (e.statusCode !in setOf(404, 405)) throw e
            send(method, "/me/tracks", mapOf("ids" to id))
        }
    }

    override suspend fun details(ids: List<String>): List<Remote> =
        ids.distinct().mapNotNull { id ->
            require(id.matches(Regex("[A-Za-z0-9]+")))
            savedDetails[id] ?: parseTrack(get("/tracks/$id"))
        }

    override suspend fun playlists(uid: String): List<CollectionRef> {
        val out = mutableListOf<CollectionRef>()
        collection("/me/playlists") { row ->
            if (row !is JsonObject) return@collection
            val id = row.str("id") ?: return@collection
            val name = row.str("name") ?: return@collection
            if (row.obj("owner")?.str("id") == uid || row.bool("collaborative") == true)
                out += CollectionRef(id, name)
        }
        return out
    }

    override suspend fun playlist(uid: String, kind: String): List<Remote> {
        require(kind.matches(Regex("[A-Za-z0-9]+")))
        val out = mutableListOf<Remote>()
        collection("/playlists/$kind/items", "/playlists/$kind/tracks") { row ->
            if (row is kotlinx.serialization.json.JsonNull) return@collection
            if (row !is JsonObject || ("item" !in row && "track" !in row))
                throw ProviderException("Spotify: некорректная запись плейлиста")
            (row.obj("item") ?: row.obj("track"))?.let(::parseTrack)?.let(out::add)
        }
        return out
    }

    override suspend fun search(text: String, page: Int): Results {
        val offset = (page * 10).toString()
        val r =
            get(
                "/search",
                mapOf(
                    "q" to text,
                    "type" to "track,artist,album",
                    "limit" to "10",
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
        val top = try {
            artistTracks(id)
        } catch (e: ProviderException) {
            if (e.statusCode !in setOf(403, 404)) throw e
            emptyList()
        }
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

    override suspend fun artistCatalog(id: String): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val albums = linkedSetOf<String>()
        var offset = 0
        do {
            val response = get("/artists/$id/albums", mapOf(
                "limit" to "50", "offset" to offset.toString(),
                "include_groups" to "album,single,compilation,appears_on", "market" to "from_token",
            ))
            val entries = response.array("items")
            if (entries.isEmpty()) break
            val before = albums.size
            entries.filterIsInstance<JsonObject>().mapNotNullTo(albums) { it.str("id") }
            if (albums.size == before && response.str("next") != null)
                throw ProviderException("Spotify: повтор страницы альбомов")
            offset += entries.size
        } while (response.str("next") != null)
        return albums.flatMap {
            try {
                album(it)
            } catch (e: ProviderException) {
                if (e.statusCode != 404) throw e
                emptyList()
            }
        }.filter { track ->
            track.performers.any { it.id == id }
        }.distinctBy { it.id }
    }

    override suspend fun album(id: String): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9]+")))
        val data = get("/albums/$id", mapOf("market" to "from_token"))
        val title = data.str("name").orEmpty()
        val year = data.str("release_date")?.take(4)?.toIntOrNull()
        val cover = data.array("images").firstOrNull()?.str("url")
        val rows = mutableListOf<Remote>()
        var page = data.obj("tracks") ?: return emptyList()
        val seen = mutableSetOf<String>()
        var offset = 0
        while (true) {
            val entries = page.array("items")
            if (entries.isEmpty()) break
            rows += entries.mapNotNull { parseTrack(it)?.copy(album = title, year = year, cover = cover, albumId = id) }
            val next = page.str("next") ?: break
            if (!seen.add(next)) throw ProviderException("Spotify: повтор страницы альбома")
            offset += entries.size
            page = get("/albums/$id/tracks", mapOf("market" to "from_token", "limit" to "50", "offset" to offset.toString())).jsonObject
        }
        return rows
    }

    private suspend fun topTracks() =
        get("/me/top/tracks", mapOf("limit" to "20", "time_range" to "short_term"))
            .array("items").mapNotNull(::parseTrack)

    private suspend fun recentlyPlayed() =
        get("/me/player/recently-played", mapOf("limit" to "20"))
            .array("items").mapNotNull { it.obj("track")?.let(::parseTrack) }

    private suspend fun optionalTracks(load: suspend () -> List<Remote>): List<Remote> =
        try { load() } catch (e: CancellationException) { throw e } catch (_: ProviderException) { emptyList() }

    override suspend fun chart() = optionalTracks { topTracks() }.ifEmpty { recentlyPlayed() }

    override suspend fun releases() = get("/browse/new-releases", mapOf("limit" to "20"))
        .obj("albums")?.array("items").orEmpty().mapNotNull { it.str("id") }

    override suspend fun stations() = listOf(Station("top", "Любимые исполнители"), Station("recent", "Недавние прослушивания"))

    override suspend fun station(id: String) = when (id) {
        "top" -> topTracks()
        "recent" -> recentlyPlayed()
        else -> emptyList()
    }

    override suspend fun wave(after: String?): List<Remote> {
        val seeds = (optionalTracks { topTracks() } + optionalTracks { recentlyPlayed() })
            .distinctBy { it.id }.ifEmpty {
                details(entries(account()).keys.take(5))
            }
        val artists = seeds.flatMap { it.performers }.filter { it.id != null }.distinctBy { it.id }.take(5)
        val rows = artists.flatMap { artist ->
            optionalTracks { artistTracks(requireNotNull(artist.id)) }
                .ifEmpty { optionalTracks { search(artist.name, 0).songs } }
        }
        return (rows + seeds).distinctBy { it.id }.filter { it.id != after }.take(50)
    }

    override suspend fun similar(id: String): List<Remote> {
        val seed = details(listOf(id)).firstOrNull() ?: return emptyList()
        return seed.performers.filter { it.id != null }.distinctBy { it.id }.take(4).flatMap { artist ->
            optionalTracks { artistTracks(requireNotNull(artist.id)) }
                .ifEmpty { optionalTracks { search(artist.name, 0).songs } }
        }.distinctBy { it.id }.filter { it.id != id }.take(50)
    }
}
