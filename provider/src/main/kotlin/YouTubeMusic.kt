package io.exempale.provider

import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

private val youtubeCoverSize = Regex("""=w(\d+)-h(\d+)(?=-|$)""")

fun youtubeCoverUrl(raw: String): String {
    val url = raw.toHttpUrlOrNull() ?: return raw
    if (!url.isHttps || !url.host.endsWith(".googleusercontent.com")) return raw
    val path = url.encodedPath
    val size = youtubeCoverSize.find(path) ?: return raw
    val width = size.groupValues[1].toIntOrNull() ?: return raw
    val height = size.groupValues[2].toIntOrNull() ?: return raw
    val longest = maxOf(width, height)
    if (minOf(width, height) < 1 || longest >= 1080) return raw
    val resized = "=w${width * 1080 / longest}-h${height * 1080 / longest}"
    return url.newBuilder().encodedPath(path.replaceRange(size.range, resized)).build().toString()
}

/**
 * Клиент YouTube Music по мотивам ytmusicapi: внутренний InnerTube API
 * music.youtube.com/youtubei/v1 в контексте WEB_REMIX. Авторизация — cookie веб-сессии
 * (SAPISID и __Secure-…PAPISID), в заголовке SAPISIDHASH. Плеер и каталог
 * используют одну и ту же веб-сессию.
 */
class YouTubeMusic internal constructor(
    cookie: String,
    testing: OkHttpClient?,
    private val publicAudio: suspend (String) -> List<AudioVariant> = PublicYouTubeAudio::formats,
) : MusicProvider {
    constructor(cookie: String) : this(cookie, null)

    companion object {
        const val SOURCE = "yt"
        private const val API = "https://music.youtube.com/youtubei/v1/"
        private const val ORIGIN = "https://music.youtube.com"
        private const val WEB_REMIX = "WEB_REMIX"
        private val WEB_REMIX_VERSION: String
            get() = "1." + java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE) + ".01.00"

        internal fun sapisid(cookie: String): String? {
            val parts = cookie.split(';').map { it.trim() }
            return listOf("SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID").firstNotNullOfOrNull { key ->
                parts.firstOrNull { it.startsWith("$key=") && it.length > key.length + 1 }?.substringAfter('=')
            }
        }
    }

    private val cookie = cookie.trim()

    private fun sapisid(): String? = sapisid(this.cookie)

    private val client =
        testing
            ?: OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
                        .header("Accept-Language", "en-US,en;q=0.9")
                        .build()
                )
            }.build()

    /** Подпись SAPISIDHASH: <время>_<sha1(время + " " + SAPISID + " " + origin)>. */
    private fun sapisidHash(): String? {
        val sid = sapisid() ?: return null
        val ts = System.currentTimeMillis() / 1000
        val hash =
            MessageDigest.getInstance("SHA-1")
                .digest("$ts $sid $ORIGIN".toByteArray())
                .joinToString("") { "%02x".format(it) }
        return "SAPISIDHASH ${ts}_$hash"
    }

    private fun context(client: String, version: String) = buildJsonObject {
        putJsonObject("client") {
            put("clientName", client)
            put("clientVersion", version)
            put("hl", "en")
            put("gl", Locale.getDefault().country.takeIf { it.length == 2 } ?: "US")
        }
        putJsonObject("user") {}
    }

    private suspend fun post(endpoint: String, body: String, authenticated: Boolean = true): JsonElement =
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url((API + endpoint).toHttpUrl().newBuilder()
                .addQueryParameter("alt", "json").build())
            val requestBuilder = builder
                .header("X-Goog-Api-Format-Version", "2")
                .header("X-Youtube-Client-Name", "67")
                .header("X-Youtube-Client-Version", WEB_REMIX_VERSION)
                .header("X-Goog-AuthUser", "0")
                .header("X-Origin", ORIGIN)
                .header("Origin", ORIGIN)
                .header("Referer", ORIGIN + "/")
            if (authenticated && cookie.isNotEmpty()) {
                requestBuilder.header("Cookie", cookie)
                sapisidHash()?.let { requestBuilder.header("Authorization", it) }
            }
            val request =
                requestBuilder
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
            client.newCall(request).execute().use { r ->
                val text = requireNotNull(r.body).string()
                when {
                    r.code == 401 || r.code == 403 ->
                        throw ProviderException("Сессия YouTube Music недействительна. Войдите снова.", r.code)
                    !r.isSuccessful ->
                        throw ProviderException("YouTube Music · HTTP ${r.code}", r.code)
                    else -> json.parseToJsonElement(text.ifBlank { "{}" })
                }
            }
        }

    private suspend fun browse(browseId: String, params: String? = null) =
        post("browse", json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("browseId", browseId)
            if (params != null) put("params", params)
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        }))

    private suspend fun collectionRows(id: String, params: String? = null): List<Remote> {
        val data = browse(id, params)
        var page = objects(data, "musicPlaylistShelfRenderer").firstOrNull()
            ?: objects(data, "musicShelfRenderer").singleOrNull()
            ?: throw ProviderException("YouTube Music: коллекция недоступна")
        val rows = mutableListOf<Remote>()
        val seen = mutableSetOf<String>()
        while (true) {
            // Sync interprets missing IDs as removed likes. Never use a partial page or a
            // continuation belonging to the recommendations outside the playlist.
            val items = (page["contents"] ?: page["continuationItems"]) as? JsonArray
                ?: throw ProviderException("YouTube Music: неполный ответ коллекции")
            val parsed = listItems(items).mapNotNull(::parseItem)
            val marker = objects(items, "continuationItemRenderer").lastOrNull()
            val token = marker?.let { objects(it, "continuationCommand").firstNotNullOfOrNull { cmd -> cmd.str("token") } }
                ?: objects(page, "nextContinuationData").firstNotNullOfOrNull { it.str("continuation") }
            if ((items.isNotEmpty() && parsed.isEmpty()) || (marker != null && token.isNullOrBlank()))
                throw ProviderException("YouTube Music: неполная страница коллекции")
            rows += parsed
            if (token == null) break
            if (!seen.add(token)) throw ProviderException("YouTube Music: повтор страницы")
            val next = post("browse", buildJsonObject {
                put("continuation", token)
                put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
            }.toString())
            page = objects(next, "appendContinuationItemsAction").firstOrNull()
                ?: objects(next, "musicPlaylistShelfContinuation").firstOrNull()
                ?: objects(next, "musicShelfContinuation").firstOrNull()
                ?: throw ProviderException("YouTube Music: неполный ответ коллекции")
        }
        return rows.distinctBy { it.id }
    }

    private suspend fun player(videoId: String): JsonElement =
        post("player", buildJsonObject {
            put("videoId", videoId)
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
            putJsonObject("playbackContext") {
                putJsonObject("contentPlaybackContext") {
                    put("signatureTimestamp", java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay() - 1)
                }
            }
        }.toString())

    // ——— Обход дерева InnerTube: точные пути меняются, ищем по именам ключей. ———

    private fun walk(node: JsonElement, visit: (JsonElement) -> Unit) {
        visit(node)
        when (node) {
            is JsonObject -> node.values.forEach { walk(it, visit) }
            is JsonArray -> node.forEach { walk(it, visit) }
            else -> {}
        }
    }

    private fun findAll(node: JsonElement, key: String): List<JsonElement> {
        val out = mutableListOf<JsonElement>()
        walk(node) { if (it is JsonObject && it.containsKey(key)) out += it }
        return out
    }

    /** Returns the values of renderer and endpoint keys, rather than their enclosing objects. */
    private fun objects(node: JsonElement, key: String): List<JsonObject> =
        findAll(node, key).mapNotNull { it.obj(key) }

    private fun videoId(item: JsonObject): String? =
        item.obj("playlistItemData")?.str("videoId")
            ?: item.obj("navigationEndpoint")?.obj("watchEndpoint")?.str("videoId")
            ?: objects(item, "watchEndpoint").firstNotNullOfOrNull { it.str("videoId") }
            ?: item.str("videoId")

    private fun browseIds(item: JsonElement): List<String> =
        objects(item, "browseEndpoint").mapNotNull { it.str("browseId") }

    private fun firstObject(node: JsonElement, vararg path: String): JsonObject? {
        var cur: JsonElement = node
        for (key in path) {
            cur = (cur as? JsonObject)?.obj(key) ?: return null
        }
        return cur as? JsonObject
    }

    private fun runs(node: JsonElement?): String {
        if (node == null) return ""
        val all = findAll(node, "runs")
        val texts = mutableListOf<String>()
        for (r in all) {
            for (run in r.array("runs")) texts += run.str("text").orEmpty()
        }
        val simple = (node as? JsonObject)?.str("simpleText")
        return texts.joinToString("").ifBlank { simple.orEmpty() }
    }

    private fun runsFirst(node: JsonElement?): String {
        if (node == null) return ""
        val r = findAll(node, "runs").firstOrNull()?.array("runs")?.firstOrNull()
        return r?.str("text") ?: (node as? JsonObject)?.str("simpleText").orEmpty()
    }

    private fun bestThumbnail(thumbnails: List<JsonElement>): String? =
        thumbnails.mapNotNull { item ->
            val url = item.str("url") ?: return@mapNotNull null
            url to ((item.long("width") ?: 0) * (item.long("height") ?: 0))
        }.maxByOrNull { it.second }?.first?.let(::youtubeCoverUrl)

    private fun thumb(node: JsonElement): String? {
        val thumbnails = findAll(node, "musicThumbnailRenderer").firstOrNull()
            ?.obj("thumbnail")?.array("thumbnails")
            ?: findAll(node, "thumbnails").firstOrNull()?.array("thumbnails").orEmpty()
        return bestThumbnail(thumbnails)
    }

    private fun shelfTitle(shelf: JsonObject): String {
        val runs = shelf.obj("title") ?: carouselHeader(shelf)?.obj("title")
        return runsFirst(runs)
    }

    private fun carouselHeader(shelf: JsonObject) =
        shelf.obj("header")?.obj("musicCarouselShelfBasicHeaderRenderer")

    /** Строка musicResponsiveListItemRenderer или playlistPanelVideoRenderer → Remote. */
    private fun parseItem(item: JsonObject): Remote? {
        val videoId = videoId(item) ?: return null
        // Панель очереди: playlistPanelVideoRenderer с прямыми полями.
        if (item.containsKey("longBylineText")) {
            val byline = runs(item.obj("longBylineText"))
            val parts = byline.split(" • ")
            val length = runs(item.obj("lengthText"))
            return Remote(
                videoId,
                runsFirst(item.obj("title")),
                parts.firstOrNull().orEmpty(),
                "",
                thumb(item),
                clockMs(length),
                null, null, null, emptyList(),
                SOURCE,
            )
        }
        // Универсальная строка списка.
        val columns = item.array("flexColumns")
        if (columns.isEmpty()) return null
        val title = runsFirst(columns.firstOrNull()?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
        if (title.isBlank()) return null
        val meta = runs(columns.getOrNull(1)?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
        // Формат: "Исполнитель • Альбом • N просмотров" или "Исполнитель • Альбом".
        val parts = meta.split(" • ").map { it.trim() }.filter { it.isNotBlank() }
        val length = item.array("fixedColumns").firstOrNull()
            ?.obj("musicResponsiveListItemFixedColumnRenderer")?.obj("text")?.let { runs(it) }
            ?: parts.lastOrNull { ':' in it && clockMs(it) > 0L }
            ?: item.str("lengthText")
        val credits = columns.drop(1).flatMap { column ->
            column.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text")?.array("runs").orEmpty()
        }.mapNotNull { run ->
            val id = run.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId") ?: return@mapNotNull null
            val label = run.str("text")?.trim()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            id to label
        }
        val release = credits.firstOrNull { it.first.startsWith("MPREb_") }
        val performers = credits.filter { it.first.startsWith("UC") }.distinctBy { it.first }
            .map { (id, name) -> Performer(id, name, null, SOURCE) }
        val year = parts.firstOrNull { p -> p.toIntOrNull() != null && p.length == 4 }?.toIntOrNull()
        val artistName = performers.joinToString { it.name }.ifBlank {
            parts.firstOrNull { it !in listOf("Song", "Video", "Песня", "Трек", "Видео") &&
                (':' !in it || clockMs(it) == 0L) && !it.endsWith(" plays") }.orEmpty()
        }
        val album = release?.second
        return Remote(
            videoId,
            title,
            artistName,
            album.orEmpty(),
            thumb(item),
            clockMs(length),
            null,
            year,
            release?.first,
            performers,
            SOURCE,
        )
    }

    /** All music rows, including playlist entries with playlistItemData.videoId. */
    private fun listItems(node: JsonElement): List<JsonObject> =
        (objects(node, "musicResponsiveListItemRenderer") + objects(node, "playlistPanelVideoRenderer"))
            .mapNotNull { row -> videoId(row)?.let { it to row } }
            .distinctBy { it.first }
            .map { it.second }

    /** Карточка musicTwoRowItemRenderer → альбом или исполнитель. */
    private sealed class Card {
        data class AsAlbum(val id: String, val title: String, val artist: String, val cover: String?, val year: Int?) : Card()
        data class AsArtist(val id: String, val name: String, val photo: String?) : Card()
    }

    private fun parseCard(item: JsonObject): Card? {
        val browseId = item.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
            ?: return null
        val title = runsFirst(item.obj("title"))
        val subtitle = runs(item.obj("subtitle")).split(" • ").map { it.trim() }
        val cover = thumb(item)
        return when {
            browseId.startsWith("MPREb_") -> Card.AsAlbum(
                browseId,
                title,
                subtitle.firstOrNull().orEmpty(),
                cover,
                subtitle.firstOrNull { it.toIntOrNull() != null && it.length == 4 }?.toIntOrNull(),
            )
            browseId.startsWith("UC") -> Card.AsArtist(browseId, title, cover)
            browseId.startsWith("VL") || browseId.startsWith("PL") -> null
            else -> null
        }
    }

    private val detailCache = ConcurrentHashMap<String, Remote>()

    // ——— Реализация MusicProvider ———

    suspend fun verifyConnection() {
        val data = post("account/account_menu", buildJsonObject {
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        }.toString())
        if (objects(data, "activeAccountHeaderRenderer").isEmpty())
            throw ProviderException("Войдите в аккаунт YouTube Music")
    }

    private fun sessionKey(sid: String) =
        MessageDigest.getInstance("SHA-256").digest(sid.toByteArray()).joinToString("") { "%02x".format(it) }

    fun containsSessionKey(key: String) =
        cookie.split(';').any { part -> sapisid(part)?.let { sessionKey(it) == key } == true }

    override suspend fun account(): String {
        // Keep the 0.56 account key independent of the order preferred for signing.
        val sid = cookie.split(';').firstNotNullOfOrNull { sapisid(it) }
            ?: throw ProviderException("Нет сессии YouTube Music")
        return sessionKey(sid)
    }

    override suspend fun downloadInfo(id: String): List<AudioVariant> {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val data = player(id)
        val playability = data.obj("playabilityStatus")
        val status = playability?.str("status")
        if (status != "OK") {
            val reason = playability?.str("reason").orEmpty()
            if (status == "LOGIN_REQUIRED" || reason.equals("Please sign in", ignoreCase = true))
                throw ProviderException("Подтвердите вход в YouTube Music в профиле XMP", 401)
            throw ProviderException("YouTube Music: " + reason.ifBlank { "Аудио недоступно" })
        }
        if (data.obj("videoDetails")?.str("videoId")?.let { it != id } == true)
            throw ProviderException("YouTube Music вернул другой трек")
        val formats = data.obj("streamingData")?.array("adaptiveFormats").orEmpty()
        val direct = formats.mapNotNull { f ->
            val mime = f.str("mimeType") ?: return@mapNotNull null
            if (!mime.startsWith("audio/")) return@mapNotNull null
            val url = f.str("url")?.takeIf(::isYouTubeAudioUrl) ?: return@mapNotNull null
            val codec =
                when {
                    mime.contains("mp4") -> "m4a"
                    mime.contains("webm") -> "opus"
                    mime.contains("mp3") -> "mp3"
                    else -> mime.substringAfter("audio/").substringBefore(';')
                }
            val kbps = (f.long("bitrate") ?: 0L).toInt() / 1000
            if (kbps == 0) return@mapNotNull null
            AudioVariant(codec, kbps, url, false, SOURCE)
        }.sortedByDescending { it.kbps }
        if (direct.isNotEmpty()) return direct
        return try {
            publicAudio(id).sortedByDescending { it.kbps }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ProviderException) {
            throw e
        } catch (e: java.io.IOException) {
            throw e
        } catch (e: Exception) {
            throw ProviderException("YouTube Music: публичный аудиопоток недоступен")
        }
    }

    override suspend fun files(id: String, quality: String, codecs: List<String>): List<String> {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val variants = downloadInfo(id)
        val matching = variants.filter { it.codec in codecs }
        val candidates = matching.ifEmpty { variants }
        val cap = when (quality) {
            "lossless" -> Int.MAX_VALUE
            "hq" -> 320
            "low" -> 128
            else -> 192
        }
        val picked =
            candidates.filter { it.kbps <= cap }.ifEmpty { candidates.minByOrNull { it.kbps }?.let { listOf(it) } }
                .orEmpty().ifEmpty { candidates }
        return picked.sortedByDescending { it.kbps }.map { it.url }.distinct()
    }

    override suspend fun entries(uid: String): Map<String, Long?> =
        likedRows().associate { it.id to null }

    /** Разобранные строки плейлиста «Понравившиеся» (VLLM): кэшируются для details(). */
    private suspend fun likedRows(): List<Remote> {
        val rows = collectionRows("VLLM")
        rows.forEach { detailCache[it.id] = it }
        return rows
    }

    override suspend fun change(uid: String, id: String, value: Boolean) {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val endpoint = if (value) "like/like" else "like/removelike"
        val body = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            putJsonObject("context") { putJsonObject("client") {
                put("clientName", WEB_REMIX)
                put("clientVersion", WEB_REMIX_VERSION)
            } }
            putJsonObject("target") { put("videoId", id) }
        })
        post(endpoint, body)
    }

    override suspend fun details(ids: List<String>): List<Remote> {
        val cached = ids.mapNotNull { detailCache[it] }
        val missing = ids.filter { !detailCache.containsKey(it) }
        val fetched = missing.mapNotNull { single(it) }
        fetched.forEach { detailCache[it.id] = it }
        return (cached + fetched).distinctBy { it.id }
    }

    /** Метаданные одного трека: /player содержит videoDetails, этого достаточно. */
    private suspend fun single(id: String): Remote? {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        val data = player(id)
        val details = data.obj("videoDetails") ?: return null
        val title = details.str("title") ?: return null
        val thumbs = bestThumbnail(details.obj("thumbnail")?.array("thumbnails")
            ?: details.array("thumbnails"))
        val length = details.long("lengthSeconds")?.let { it * 1000 } ?: 0
        val author = details.str("author").orEmpty()
        return Remote(
            details.str("videoId") ?: id,
            title,
            author,
            "",
            thumbs,
            length,
            null, null, null,
            emptyList(),
            SOURCE,
        )
    }

    override suspend fun playlists(uid: String): List<CollectionRef> {
        val data = browse("FEmusic_liked_playlists")
        val out = mutableListOf<CollectionRef>()
        for (row in objects(data, "musicResponsiveListItemRenderer") + objects(data, "musicTwoRowItemRenderer")) {
                run {
                val browseId = browseIds(row).firstOrNull() ?: return@run
                if (!browseId.startsWith("VL") && !browseId.startsWith("PL")) return@run
                val title =
                    runsFirst(row.array("flexColumns").firstOrNull()?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
                out += CollectionRef(browseId.removePrefix("VL"), title.ifBlank { runsFirst(row.obj("title")).ifBlank { browseId } })
            }
        }
        return out.distinctBy { it.kind }
    }

    override suspend fun playlist(uid: String, kind: String): List<Remote> {
        require(kind.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        val rows = collectionRows("VL" + kind)
        rows.forEach { detailCache[it.id] = it }
        return rows
    }

    override suspend fun search(text: String, page: Int): Results {
        if (page > 0 || text.isBlank()) return Results(emptyList(), emptyList(), emptyList())
        val body = buildJsonObject {
            put("query", text)
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        }.toString()
        val data = try {
            post("search", body)
        } catch (e: ProviderException) {
            if (e.statusCode !in setOf(401, 403) || cookie.isEmpty()) throw e
            post("search", body, authenticated = false)
        }
        val songs = mutableListOf<Remote>()
        val artists = mutableListOf<Performer>()
        val albums = mutableListOf<Album>()
        for (row in objects(data, "musicResponsiveListItemRenderer")) {
            val textColumns = row.array("flexColumns")
            val title = runsFirst(textColumns.firstOrNull()?.obj("musicResponsiveListItemFlexColumnRenderer")?.obj("text"))
            if (title.isBlank()) continue
            val endpoint = row.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
                ?: browseIds(textColumns.firstOrNull() ?: row).firstOrNull()
            when {
                endpoint?.startsWith("UC") == true ->
                    artists += Performer(endpoint, title, thumb(row), SOURCE)
                endpoint?.startsWith("MPREb_") == true ->
                    albums += Album(endpoint, title, runs(textColumns.getOrNull(1)).split(" • ")
                        .firstOrNull { it !in listOf("Album", "Single", "Альбом", "Сингл") && it.toIntOrNull() == null }.orEmpty(), thumb(row), SOURCE)
                else -> parseItem(row)?.let(songs::add)
            }
        }
        for (card in objects(data, "musicCardShelfRenderer")) {
            val title = runsFirst(card.obj("title"))
            if (title.isBlank()) continue
            val endpoint = card.obj("navigationEndpoint")?.obj("browseEndpoint")?.str("browseId")
                ?: browseIds(card.obj("title") ?: card).firstOrNull()
            val subtitle = runs(card.obj("subtitle")).split(" • ").filter { it.isNotBlank() }
            when {
                endpoint?.startsWith("UC") == true -> {
                    artists.add(0, Performer(endpoint, title, thumb(card), SOURCE))
                    val cardIds = listItems(card).mapNotNull { videoId(it) }.toSet()
                    for (i in songs.indices) if (songs[i].id in cardIds && songs[i].artist.isBlank())
                        songs[i] = songs[i].copy(artist = title, performers = listOf(Performer(endpoint, title, thumb(card), SOURCE)))
                }
                endpoint?.startsWith("MPREb_") == true ->
                    albums.add(0, Album(endpoint, title, subtitle.lastOrNull().orEmpty(), thumb(card), SOURCE))
                else -> {
                    val id = videoId(card)
                    if (id != null)
                        songs.add(0, Remote(id, title, subtitle.firstOrNull { it !in listOf("Song", "Video", "Песня", "Видео") }.orEmpty(),
                            "", thumb(card), subtitle.filter { ':' in it }.maxOfOrNull { clockMs(it) } ?: 0L, null, null, source = SOURCE))
                }
            }
        }
        for (card in objects(data, "musicTwoRowItemRenderer").mapNotNull(::parseCard)) {
            when (card) {
                is Card.AsArtist -> artists += Performer(card.id, card.name, card.photo, SOURCE)
                is Card.AsAlbum -> albums += Album(card.id, card.title, card.artist, card.cover, SOURCE)
            }
        }
        if (songs.isEmpty()) songs += listItems(data).mapNotNull(::parseItem)
        songs.forEach { detailCache[it.id] = it }
        return Results(songs.distinctBy { it.id }.take(50), artists.distinctBy { it.id }.take(20), albums.distinctBy { it.id }.take(20))
    }

    private fun artistHeader(data: JsonElement) = listOf(
        "musicImmersiveHeaderRenderer", "musicImmersiveBaseHeaderRenderer",
        "musicVisualHeaderRenderer", "musicDetailHeaderRenderer", "musicResponsiveHeaderRenderer",
    ).firstNotNullOfOrNull { key -> firstObject(data, "header", key) }

    private fun artistName(data: JsonElement): String {
        val title = runsFirst(artistHeader(data)?.obj("title"))
        return title.ifBlank { firstObject(data, "microformat", "microformatDataRenderer")?.str("title").orEmpty() }
    }

    override suspend fun artist(id: String): ArtistPage {
        require(id.startsWith("UC") || id.matches(Regex("[A-Za-z0-9_-]{6,40}")))
        val data = browse(id)
        val header = artistHeader(data)
        val name = artistName(data)
        val photo = header?.let { thumb(it) }
        val tracks = mutableListOf<Remote>()
        val albums = mutableListOf<Album>()
        val similar = mutableListOf<Performer>()
        for (shelf in objects(data, "musicShelfRenderer")) {
            val rows = shelf.array("contents").mapNotNull { it as? JsonObject }
            if (tracks.isEmpty())
                tracks += rows.mapNotNull { parseItem(it.obj("musicResponsiveListItemRenderer") ?: it) }.map { it.copy(artist = it.artist.ifBlank { name }) }
        }
        for (carousel in objects(data, "musicCarouselShelfRenderer")) {
            val title = shelfTitle(carousel)
            val cards = objects(carousel, "musicTwoRowItemRenderer").mapNotNull { parseCard(it) }
            when {
                title.contains("Album") || title.contains("альбом") || title.contains("Single") || title.contains("сингл") ->
                    cards.forEach { if (it is Card.AsAlbum) albums += Album(it.id, it.title, name, it.cover, SOURCE) }
                title.contains("Fans") || title.contains("fanat") || title.contains("похож") || title.contains("similar") ->
                    cards.forEach { if (it is Card.AsArtist && it.id != id) similar += Performer(it.id, it.name, it.photo, SOURCE) }
            }
        }
        if (albums.isEmpty()) {
            objects(data, "musicTwoRowItemRenderer").mapNotNull { parseCard(it) }
                .forEach { if (it is Card.AsAlbum) albums += Album(it.id, it.title, name, it.cover, SOURCE) }
        }
        return ArtistPage(Performer(id, name, photo, SOURCE), tracks, albums.distinctBy { it.id }, similar)
    }

    private suspend fun <T> optionalRelease(load: suspend () -> T): T? = try {
        load()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: ProviderException) {
        if (e.statusCode == 429 || e.statusCode == 401) throw e
        null
    } catch (_: java.io.IOException) {
        null
    }

    override suspend fun artistCatalog(id: String): List<Remote> =
        loadArtistCatalog(id) {}

    suspend fun loadArtistCatalog(id: String, onSongs: (List<Remote>) -> Unit): List<Remote> {
        val page = browse(id)
        val songShelves = objects(page, "musicShelfRenderer").filter { listItems(it).isNotEmpty() }
        val songs = songShelves.flatMap { shelf ->
            val endpoint = shelf.obj("bottomEndpoint")?.obj("browseEndpoint")
            val browseId = endpoint?.str("browseId")
            val expanded = browseId?.let { optionalRelease { collectionRows(it, endpoint.str("params")) } }
            expanded ?: listItems(shelf).mapNotNull(::parseItem)
        }
        if (songs.isNotEmpty()) onSongs(songs.distinctBy { it.id })
        // Some artist pages only list a selection of songs alongside their releases.
        val releases = objects(page, "musicCarouselShelfRenderer")
            .filter { carousel ->
                val title = shelfTitle(carousel).lowercase(Locale.ROOT)
                listOf("album", "single", "release", "appears on").any { it in title }
            }
            .flatMap { carousel ->
                val more = carouselHeader(carousel)?.obj("moreContentButton")?.obj("buttonRenderer")
                    ?.obj("navigationEndpoint")?.obj("browseEndpoint")
                val extra = more?.str("browseId")?.let { optionalRelease { browse(it, more.str("params")) } }
                objects(carousel, "musicTwoRowItemRenderer") +
                    extra?.let { objects(it, "musicTwoRowItemRenderer") }.orEmpty()
            }
            .mapNotNull(::parseCard).filterIsInstance<Card.AsAlbum>().distinctBy { it.id }
        val name = artistName(page)
        val releasedTracks = releases.chunked(4).flatMap { batch ->
            coroutineScope { batch.map { release -> async { optionalRelease { album(release.id) }.orEmpty() } }.awaitAll() }.flatten()
        }.filter { row ->
            row.performers.any { it.id == id } || (name.isNotBlank() && row.artist.equals(name, ignoreCase = true))
        }
        return (songs + releasedTracks).distinctBy { it.id }
    }

    override suspend fun artistTracks(id: String, page: Int): List<Remote> {
        if (page > 0) return emptyList()
        return artist(id).tracks
    }

    override suspend fun album(id: String): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        val browseId = if (id.startsWith("MPREb_") || id.startsWith("VL") || id.startsWith("OLAK")) id else "MPREb_$id"
        val data = browse(browseId)
        val header = firstObject(data, "header", "musicDetailHeaderRenderer")
            ?: objects(data, "musicResponsiveHeaderRenderer").firstOrNull()
        val title = header?.let { runsFirst(it.obj("title")) }.orEmpty()
        val cover = header?.let { thumb(it) }
        val subtitle = header?.let { runs(it.obj("subtitle")) }.orEmpty()
        val parts = subtitle.split(" • ").map { it.trim() }
        val artistName = header?.obj("straplineTextOne")?.let(::runs).orEmpty().ifBlank {
            parts.firstOrNull { it !in listOf("Album", "Single", "EP") && it.toIntOrNull() == null }.orEmpty()
        }
        val year = parts.firstOrNull { it.toIntOrNull() != null && it.length == 4 }?.toIntOrNull()
        return listItems(data).mapNotNull { parseItem(it) }.map {
            it.copy(album = it.album.ifBlank { title }, artist = it.artist.ifBlank { artistName }, year = it.year ?: year, cover = it.cover ?: cover)
        }.also { rows -> rows.forEach { detailCache[it.id] = it } }
    }

    /** Чарты: раздел FEmusic_charts, первая полка. */
    override suspend fun chart(): List<Remote> {
        val data = runCatching { browse("FEmusic_charts") }.getOrNull() ?: return emptyList()
        return listItems(data).mapNotNull { parseItem(it) }.distinctBy { it.id }.take(50)
    }

    override suspend fun releases(): List<String> {
        val data = runCatching { browse("FEmusic_new_releases") }.getOrNull() ?: return emptyList()
        return objects(data, "musicTwoRowItemRenderer")
            .mapNotNull { card -> parseCard(card) }
            .filterIsInstance<Card.AsAlbum>()
            .map { it.id }
            .distinct()
            .take(30)
    }

    override suspend fun stations() = listOf(Station("chart", "Популярное"), Station("personal", "Для вас"))

    override suspend fun station(id: String) = when (id) {
        "chart" -> chart()
        "personal" -> wave()
        else -> emptyList()
    }

    /** Персональная волна: радиостанция по последним понравившимся трекам (/next RDAMVM). */
    override suspend fun wave(after: String?): List<Remote> {
        val seed = detailCache.keys.firstOrNull { !it.startsWith("name:") }
            ?: likedRows().firstOrNull()?.id
            ?: return emptyList()
        return radio(seed)
    }

    override suspend fun similar(id: String): List<Remote> {
        require(id.matches(Regex("[A-Za-z0-9_-]{6,16}")))
        return runCatching { radio(id) }.getOrDefault(emptyList())
    }

    private suspend fun radio(videoId: String): List<Remote> {
        val body = json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("videoId", videoId)
            put("playlistId", "RDAMVM$videoId")
            put("context", context(WEB_REMIX, WEB_REMIX_VERSION))
        })
        val data = post("next", body)
        val rows = listItems(data).mapNotNull { parseItem(it) }.filter { it.id != videoId }
        rows.forEach { detailCache[it.id] = it }
        return rows.distinctBy { it.id }.take(50)
    }
}
