package io.exempale.provider

import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Автоматическое определение client_id веб-клиента SoundCloud: главная страница ссылается на
 * JS-ассеты a-v2.sndcdn.com, в одном из них лежит текущий идентификатор. Кандидаты проверяются
 * публичным запросом к поиску api-v2. Приём используется yt-dlp и другими утилитами, поэтому
 * пользователю достаточно вставить один oauth_token из браузера.
 */
object SoundcloudId {
    internal val assets = Regex("(?:https:)?//a-v2\\.sndcdn\\.com/assets/[A-Za-z0-9._/-]+\\.js")
    internal val clientId = Regex("\"?client_id\"?\\s*[:=]\\s*\"([A-Za-z0-9]{32})\"")

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    /** client_id, найденные в тексте JS-ассета, в порядке появления. */
    fun extract(script: String?): List<String> =
        script
            ?.let { clientId.findAll(it).map { m -> m.groupValues[1] } }
            ?.distinct()
            ?.toList()
            .orEmpty()

    /** Все уникальные кандидаты из списка загруженных ассетов. */
    fun candidates(scripts: List<String?>): List<String> = scripts.flatMap(::extract).distinct()

    /** Адреса ассетов из HTML главной страницы. */
    fun assetUrls(html: String): List<String> =
        assets
            .findAll(html)
            .map { m -> m.value.takeIf { it.startsWith("https:") } ?: "https:${m.value}" }
            .distinct()
            .toList()

    /** Рабочий client_id: свежие ассеты плюс проверка публичным запросом к api-v2. */
    suspend fun fetch(testing: OkHttpClient? = null): String =
        withContext(Dispatchers.IO) {
            val client =
                (testing ?: OkHttpClient()).newBuilder().callTimeout(Duration.ofSeconds(20)).build()
            val html =
                get(client, "https://soundcloud.com/")
                    ?: throw ProviderException("Не удалось открыть soundcloud.com — проверьте сеть")
            val pages = assetUrls(html).take(15)
            val found =
                coroutineScope {
                        pages
                            .map { asset ->
                                async { runCatching { get(client, asset) }.getOrNull() }
                            }
                            .awaitAll()
                    }
                    .let(::candidates)
            found.firstOrNull { probe(client, it) }
                ?: throw ProviderException(
                    "client_id SoundCloud не определён — введите его вручную"
                )
        }

    /** Публичный поиск api-v2 отвечает 200 только для действующего client_id. */
    internal suspend fun probe(client: OkHttpClient, id: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                    client
                        .newCall(
                            Request.Builder()
                                .url(
                                    "https://api-v2.soundcloud.com/search/tracks?q=test&limit=1&client_id=$id"
                                )
                                .header("User-Agent", UA)
                                .get()
                                .build()
                        )
                        .execute()
                        .use { it.isSuccessful }
                }
                .getOrDefault(false)
        }

    private fun get(client: OkHttpClient, url: String): String? =
        runCatching {
                client
                    .newCall(Request.Builder().url(url).header("User-Agent", UA).get().build())
                    .execute()
                    .use { r -> if (r.isSuccessful) requireNotNull(r.body).string() else null }
            }
            .getOrNull()
}
