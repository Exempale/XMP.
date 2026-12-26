package io.exempale.xmp

import android.content.Context
import android.net.*
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.room.withTransaction
import androidx.work.*
import io.exempale.provider.Storage
import io.exempale.provider.failure
import io.exempale.provider.pickVariants
import java.io.*
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import io.exempale.provider.Sources

fun digest(bytes: ByteArray) =
    java.math
        .BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes))
        .toString(16)
        .padStart(64, '0')

fun publicAudio(raw: String): URI {
    val uri = URI(raw)
    require(
        uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.fragment == null
    )
    require(
        uri.path.substringAfterLast('.').lowercase() in
            listOf("mp3", "flac", "m4a", "aac", "wav", "ogg", "opus", "webm")
    )
    return uri
}

// Never import a partial response as a complete audio file.
internal fun resumedLength(range: String?, offset: Long, length: Long): Long {
    val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(range.orEmpty())
        ?: throw IOException("Content-Range")
    val (start, end, size) = match.destructured
    val total = size.toLongOrNull() ?: throw IOException("Content-Range")
    val last = end.toLongOrNull() ?: throw IOException("Content-Range")
    if (start.toLongOrNull() != offset || last < offset || last >= total ||
        (length >= 0 && last - offset + 1 != length)) throw IOException("Content-Range")
    return total
}

private fun stage(c: Context, id: String) = File(c.filesDir, "parts/$id")

private fun enqueue(c: Context, id: String) {
    val task =
        OneTimeWorkRequestBuilder<FetchAudio>()
            .setInputData(workDataOf("id" to id))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .build()
    WorkManager.getInstance(c).enqueueUniqueWork("audio-$id", ExistingWorkPolicy.REPLACE, task)
}

fun Model.addUrl(raw: String, checksum: String) = task {
    withContext(Dispatchers.IO) {
        if (
            runCatching { publicAudio(raw) }.isFailure ||
                checksum.isNotBlank() && !checksum.matches(Regex("[A-Fa-f0-9]{64}"))
        ) {
            notice.value =
                "Нужна прямая HTTPS-ссылка с расширением аудио и корректная контрольная сумма, если указана"
            return@withContext
        }
        val id = digest(raw.toByteArray())
        if (dao.transfer(id) != null) {
            notice.value = "Ссылка уже добавлена"
            return@withContext
        }
        Vault(c, "src-$id").save(raw + "\n" + checksum.lowercase())
        dao.saveTask(DownloadTask(id, "В очереди"))
        enqueue(c, id)
    }
}

// Includes unfinished tasks stored by versions through 0.56.
internal val DownloadTask.failed: Boolean
    get() = state.startsWith("Ошибка") || state.startsWith("Нет вариантов") ||
        state.startsWith("Нет доступных аудиоформатов") || state.startsWith("Подключите ")

internal val DownloadTask.active: Boolean
    get() = !failed && state != "Готово" && state != "Пауза" && state != SPOTIFY_CACHED

internal fun Model.retryFailedDownloads(items: List<DownloadTask>) = task {
    withContext(Dispatchers.IO) {
        for (item in items) {
            if (!item.failed || item.id.startsWith("stream-podcast-")) continue
            if (dao.transfer(item.id) != item) continue
            dao.saveTask(item.copy(state = "В очереди", done = 0))
            enqueue(c, item.id)
        }
    }
}

fun Model.transferAction(item: DownloadTask, action: String) = task {
    withContext(Dispatchers.IO) {
        val id = item.id
        if (action == "start") {
            dao.saveTask(item.copy(state = "В очереди"))
            enqueue(c, id)
        } else {
            dao.saveTask(item.copy(state = "Пауза"))
            WorkManager.getInstance(c).cancelUniqueWork("audio-$id").result.get()
            if (action == "remove") {
                val parsed = parseTrackKey(id)
                if (parsed?.first == Sources.SPOTIFY &&
                    (io.exempale.provider.SpotifyBridge.audio as? NativeSpotifyAudio)?.removeCached(parsed.second) == false) {
                    dao.saveTask(item)
                    notice.value = "Spotify: трек сейчас воспроизводится"
                    return@withContext
                }
                stage(c, id).listFiles()?.forEach { it.delete() }
                stage(c, id).delete()
                Vault(c, "src-$id").clear()
                dao.dropTask(id)
            }
        }
    }
}

private val oneAtTime = kotlinx.coroutines.sync.Mutex()
private val priorityGate = kotlinx.coroutines.sync.Mutex()

suspend fun enqueuePriority(repo: Repository, track: Track, manual: Boolean = false) {
    val remote = track.remote ?: return
    if (track.source == Sources.SPOTIFY && io.exempale.provider.SpotifyBridge.audio == null) return
    val c = repo.context
    if (!manual && (!track.liked || track.source !in connectedSyncSources(c) ||
            c.settings.data.first()[booleanPreferencesKey("autoDl")] == false)) return
    if (repo.dao.audio(track.id) != null) return
    val id = requireNotNull(trackKey(track.source, remote))
    val current = repo.dao.transfer(id)
    if (!manual && current?.state == "Пауза") return
    if (current?.state == SPOTIFY_CACHED || current?.state?.startsWith("Загрузка") == true || current?.state == "Импорт" || current?.state?.startsWith("Запрос") == true) return
    repo.dao.saveTask(DownloadTask(id, "Приоритетная загрузка"))
    WorkManager.getInstance(c).enqueueUniqueWork("audio-$id", ExistingWorkPolicy.REPLACE,
        OneTimeWorkRequestBuilder<FetchAudio>()
            .setInputData(workDataOf("id" to id, "priority" to true))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresStorageNotLow(true).build())
            .apply { if (android.os.Build.VERSION.SDK_INT >= 31) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .build())
}

/**
 * Ставит в очередь загрузку лайкнутых треков Яндекса без локальной копии. Вызывается после
 * синхронизации; задачи видны в разделе «Загрузки» как записи «yd-…».
 */
suspend fun enqueueLiked(repo: Repository) {
    val c = repo.context
    val prefs = c.getSharedPreferences("private", 0)
    val anyService =
        prefs.contains("auth") ||
            setOf(Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE)
                .any { prefs.getBoolean("svc-$it", false) }
    if (!anyService) return
    if (c.settings.data.first()[booleanPreferencesKey("autoDl")] == false) return
    val wm = WorkManager.getInstance(c)
    val constraints =
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresStorageNotLow(true)
            .build()
    for (song in repo.dao.songs().first()) {
        val remote = song.track.remote ?: continue
        if (!song.track.liked || song.path != null) continue
        if (song.track.source !in connectedSyncSources(c)) continue
        if (song.track.source == Sources.SPOTIFY &&
            (io.exempale.provider.SpotifyBridge.audio == null || prefs.getString("spPremium", null) == "false")) continue
        val id = requireNotNull(trackKey(song.track.source, remote))
        val current = repo.dao.transfer(id)
        if (current != null && (current.state in setOf("Готово", "Пауза", SPOTIFY_CACHED) || current.failed)) continue
        if (current == null) repo.dao.saveTask(DownloadTask(id, "В очереди"))
        wm.enqueueUniqueWork(
            "audio-$id",
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<FetchAudio>()
                .setInputData(workDataOf("id" to id))
                .setConstraints(constraints)
                .build(),
        )
    }
    for (task in repo.dao.transfers().first()) {
        val parsed = parseTrackKey(task.id) ?: continue
        val track = repo.dao.byRemote(parsed.second, parsed.first)
        val terminal =
            task.state == "Готово" || task.failed
        val obsolete =
            track == null ||
                !track.liked ||
                (task.state == "Готово" && repo.dao.audio(track.id) != null)
        if (terminal && obsolete) repo.dao.dropTask(task.id)
    }
}

private class Paused : Exception()

/** Локальный файл скачанного выпуска подкаста; существование файла = выпуск офлайн. */
fun podcastFile(c: Context, id: String) = File(File(c.filesDir, "podcasts"), "$id.mp3")

private const val PODCAST_SITE = "https://www.radiomedved.ru/uploads/podcasts/"

/**
 * Скачивает выпуск MEDVED RADIO в приватную папку приложения. Прогресс пишется в таблицу
 * DownloadTask с тем же идентификатором выпуска; ссылка выпуска хранится в Vault до старта.
 */
class PodcastFetch(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val id = inputData.getString("id") ?: return@withContext Result.failure()
            val c = applicationContext
            val dao = (c as Xmp).repo.dao
            val raw =
                try {
                    Vault(c, "podcast-$id").read()
                } catch (e: Exception) {
                    null
                } ?: run {
                    dao.progress(id, "Ошибка", 0)
                    return@withContext Result.failure()
                }
            val url =
                runCatching { publicAudio(raw) }.getOrNull()?.takeIf {
                    it.toASCIIString().startsWith(PODCAST_SITE) && it.path.endsWith(".mp3", true)
                } ?: run {
                    dao.progress(id, "Ошибка", 0)
                    return@withContext Result.failure()
                }
            val dir = File(c.filesDir, "podcasts").apply { mkdirs() }
            val part = File(dir, "$id.part")
            try {
                val cm = c.getSystemService(ConnectivityManager::class.java)
                suspend fun checkNetwork() {
                    if (
                        c.settings.data.first()[booleanPreferencesKey("wifi")] == true &&
                            cm.getNetworkCapabilities(cm.activeNetwork)
                                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
                    )
                        throw IOException("wifi")
                }
                checkNetwork()
                val con = url.toURL().openConnection() as HttpsURLConnection
                try {
                    con.connectTimeout = 10000
                    con.readTimeout = 20000
                    con.instanceFollowRedirects = false
                    con.setRequestProperty("Accept-Encoding", "identity")
                    val status = con.responseCode
                    if (status >= 500 || status == 429) throw IOException("HTTP $status")
                    require(status == 200) { "HTTP $status" }
                    val total = con.contentLengthLong
                    require(
                        total <= 536870912 &&
                            dir.availableBytesNow() > maxOf(total, 0L) * 2 + 33554432
                    )
                    var last = 0L
                    con.inputStream.use { input ->
                        FileOutputStream(part, false).use { output ->
                            val buf = ByteArray(65536)
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                if (android.os.SystemClock.elapsedRealtime() - last > 500) {
                                    checkNetwork()
                                    val bytes = part.length()
                                    require(
                                        bytes <= 536870912 &&
                                            dir.availableBytesNow() > bytes + 16777216
                                    )
                                    if (
                                        dao.progress(
                                            id,
                                            if (total > 0) "${bytes * 100 / total} %" else "Загрузка",
                                            bytes,
                                        ) == 0
                                    )
                                        return@withContext Result.success()
                                    last = android.os.SystemClock.elapsedRealtime()
                                }
                            }
                        }
                    }
                    require(total < 0 || part.length() == total)
                } finally {
                    con.disconnect()
                }
                ensureActive()
                if (!isAudio(part)) throw IOException("не аудио")
                val target = podcastFile(c, id)
                check(part.renameTo(target))
                dao.progress(id, "Готово", target.length())
                Vault(c, "podcast-$id").clear()
                Result.success()
            } catch (e: Exception) {
                ensureActive()
                part.delete()
                val waiting = e is IOException && e.message == "wifi"
                dao.progress(id, if (waiting) "Ожидание Wi-Fi" else "Ошибка", part.length())
                if (waiting || (e is IOException && runAttemptCount < 3)) Result.retry()
                else Result.failure()
            }
        }
}

class FetchAudio(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val id = inputData.getString("id") ?: return@withContext Result.failure()
            val c = applicationContext
            val repo = (c as Xmp).repo
            val dao = repo.dao
            val gate = if (inputData.getBoolean("priority", false)) priorityGate else oneAtTime
            gate.lock()
            var file: File? = null
            try {
                if (dao.transfer(id)?.active != true) return@withContext Result.success()
                if (parseTrackKey(id) != null) return@withContext downloadLiked(repo, id)
                val spec =
                    Vault(c, "src-$id").read()?.split("\n") ?: run {
                        dao.progress(id, "Ошибка · добавьте ссылку заново", 0)
                        return@withContext Result.failure()
                    }
                val url = publicAudio(spec.first())
                val dir = stage(c, id).apply { mkdirs() }
                val name = url.path.substringAfterLast('/').takeLast(96)
                val part = File(dir, name)
                file = part
                val validator = File(dir, "etag")
                val cm = c.getSystemService(ConnectivityManager::class.java)
                suspend fun checkNetwork() {
                    if (
                        c.settings.data.first()[booleanPreferencesKey("wifi")] == true &&
                            cm.getNetworkCapabilities(cm.activeNetwork)
                                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
                    )
                        throw IOException("wifi")
                }
                checkNetwork()
                val offset = if (validator.exists()) part.length() else 0
                val con = url.toURL().openConnection() as HttpsURLConnection
                try {
                    con.connectTimeout = 10000
                    con.readTimeout = 16000
                    con.instanceFollowRedirects = false
                    con.setRequestProperty("Accept-Encoding", "identity")
                    if (offset > 0) {
                        con.setRequestProperty("Range", "bytes=$offset-")
                        con.setRequestProperty("If-Range", validator.readText())
                    }
                    val status = con.responseCode
                    if (status == 416) {
                        validator.delete()
                        throw IOException()
                    }
                    if (status >= 500 || status == 429) throw IOException()
                    require(status == 200 || status == 206)
                    val append = status == 206
                    val size = con.contentLengthLong
                    val total = if (append) {
                        try {
                            val etag = con.getHeaderField("ETag")
                            if (etag != null && offset > 0 && etag != validator.readText()) throw IOException("ETag")
                            resumedLength(con.getHeaderField("Content-Range"), offset, size)
                        } catch (e: IOException) {
                            validator.delete()
                            throw e
                        }
                    } else size
                    require(total <= 1073741824 && dir.availableBytesNow() > maxOf(0, total) * 2 + 33554432)
                    if (!append) {
                        part.delete()
                        validator.delete()
                    }
                    con.getHeaderField("ETag")
                        ?.takeUnless { it.startsWith("W/") }
                        ?.let { validator.writeText(it) }
                    var last = 0L
                    con.inputStream.use { input ->
                        FileOutputStream(part, append).use { output ->
                            val buf = ByteArray(65536)
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                if (android.os.SystemClock.elapsedRealtime() - last > 500) {
                                    checkNetwork()
                                    val bytes = part.length()
                                    require(
                                        bytes <= 1073741824 && dir.availableBytesNow() > bytes + 16777216
                                    )
                                    if (
                                        dao.progress(
                                            id,
                                            if (total > 0) "${bytes*100/total} %" else "Загрузка",
                                            bytes,
                                        ) == 0
                                    )
                                        return@withContext Result.success()
                                    last = android.os.SystemClock.elapsedRealtime()
                                }
                            }
                        }
                    }
                    if (total >= 0 && part.length() != total) throw IOException()
                } finally {
                    con.disconnect()
                }
                if (spec.last().isNotBlank()) {
                    val hash = MessageDigest.getInstance("SHA-256")
                    part.inputStream().use { stream ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            hash.update(buf, 0, n)
                        }
                    }
                    if (
                        java.math.BigInteger(1, hash.digest()).toString(16).padStart(64, '0') !=
                            spec.last()
                    ) {
                        part.delete()
                        validator.delete()
                        error("digest")
                    }
                }
                ensureActive()
                val bytes = part.length()
                check(repo.import(listOf(Uri.fromFile(part)), false, "Загрузки") {} == 1)
                dao.progress(id, "Готово", bytes)
                part.delete()
                validator.delete()
                dir.delete()
                Vault(c, "src-$id").clear()
                analyzeLater(c)
                Result.success()
            } catch (e: Exception) {
                ensureActive()
                val waiting = e is IOException && e.message == "wifi"
                val retry = waiting || e is IOException && runAttemptCount < 3
                val status = if (waiting) "Ожидание Wi-Fi" else if (retry) "Повтор позже" else "Ошибка"
                dao.progress(id, status, file?.length() ?: 0)
                if (retry) Result.retry() else Result.failure()
            } finally {
                gate.unlock()
            }
        }

    private suspend fun downloadLiked(repo: Repository, id: String): Result =
        withContext(Dispatchers.IO) {
            val c = repo.context
            val dao = repo.dao
            val (source, remote) = parseTrackKey(id) ?: return@withContext Result.failure()
            val track = dao.byRemote(remote, source) ?: run {
                dao.dropTask(id)
                return@withContext Result.failure()
            }
            if (dao.audio(track.id) != null) { dao.progress(id, "Готово", 0); return@withContext Result.success() }
            val prefs = c.settings.data.first()
            val cap = prefs[intPreferencesKey("dlq")].takeIf { it != 0 }
            val cm = c.getSystemService(ConnectivityManager::class.java)
            suspend fun netCheck() {
                if (
                    prefs[booleanPreferencesKey("wifi")] == true &&
                        cm.getNetworkCapabilities(cm.activeNetwork)
                            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true
                )
                    throw IOException("wifi")
            }
            if (prefs[booleanPreferencesKey("wifi")] == true && cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
                dao.progress(id, "Ожидание Wi-Fi", 0)
                return@withContext Result.retry()
            }
            if (source == Sources.SPOTIFY) {
                val bridge = io.exempale.provider.SpotifyBridge.audio
                    ?: return@withContext Result.failure()
                val quality = when (cap) { 128 -> "low"; 192 -> "nq"; else -> "hq" }
                return@withContext try {
                    val bytes = bridge.cache(remote, quality) { done ->
                        netCheck()
                        if (dao.progress(id, "Загрузка · Spotify", done) == 0) throw Paused()
                    }
                    dao.progress(id, SPOTIFY_CACHED, bytes)
                    Result.success()
                } catch (e: Paused) {
                    Result.success()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val retry = e is IOException && runAttemptCount < 3
                    dao.progress(id, if (retry) "Повтор позже" else "Ошибка Spotify · " + failure(e), 0)
                    if (retry) Result.retry() else Result.failure()
                }
            }
            val api =
                try {
                    repo.searchProvider(source)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    dao.progress(id, "Ошибка · " + failure(e), 0)
                    return@withContext Result.failure()
                }
            val dir = stage(c, id).apply { mkdirs() }
            var last: Exception? = null
            var offered = false
            // Ссылки других сервисов ведут на их CDN: разрешаем редиректы на любой HTTPS-адрес.
            val ownRedirects = source == "ya"

            // Одна попытка скачать по готовой ссылке. true — успех; Paused пробрасывается выше.
            suspend fun attempt(url: String, ext: String, label: String): Boolean {
                val part = File(dir, "track.$ext")
                try {
                    netCheck()
                    if (dao.progress(id, "Загрузка · $label", 0) == 0) throw Paused()
                    val marker = if (source == Sources.YOUTUBE) File(dir, "track.$ext.etag") else null
                    var retry = marker != null
                    while (true) {
                        try {
                            pull(url, part, ownRedirects, marker) { read, total ->
                                val percent = if (total > 0) " · " + (100 * read / total) + "%" else ""
                                if (dao.progress(id, "Загрузка · $label$percent", read) == 0) throw Paused()
                                netCheck()
                            }
                            break
                        } catch (e: IOException) {
                            if (!retry || e.message == "wifi" ||
                                e.message == "HTTP 429" || marker?.isFile != true) throw e
                            retry = false
                            kotlinx.coroutines.delay(750)
                            netCheck()
                        }
                    }
                    marker?.delete()
                    if (!isAudio(part)) throw IOException("не аудио")
                    val hash = sha256File(part)
                    ensureActive()
                    if (dao.progress(id, "Импорт", part.length()) == 0) throw Paused()
                    val bytes = part.length()
                    val actualExt = audioExtension(part) ?: throw IOException("не аудио")
                    val destination = File(repo.dir, "${track.id}-$hash.$actualExt")
                    repo.db.withTransaction {
                        val current = dao.byRemote(remote, source) ?: error("track missing")
                        if (!destination.exists()) check(part.renameTo(destination))
                        val path = destination.path
                        dao.file(AudioFile(current.id, path, bytes, hash))
                        dao.pref(UserPreference("source:${current.id}", hash))
                    }
                    dao.progress(id, "Готово", bytes)
                    keepLyrics(c,track)
                    part.delete()
                    dir.delete()
                    analyzeLater(c)
                    return true
                } catch (e: Paused) {
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    last = e
                    if (source != Sources.YOUTUBE || e !is IOException ||
                        !File(dir, "track.$ext.etag").isFile) part.delete()
                    return false
                }
            }

            try {
                // Основной путь — готовые ссылки сервиса: качество выбирается по настройке.
                for (tier in downloadTiers(source, cap)) {
                    ensureActive()
                    dao.progress(id, "Запрос · ${tier.label}", 0)
                    val urls =
                        try {
                            api.files(remote, tier.quality, tier.codecs).also {
                                if (it.isNotEmpty()) offered = true
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            last = e
                            emptyList()
                        }
                    for (u in urls.distinct()) {
                        if (attempt(u, tier.ext, tier.label)) return@withContext Result.success()
                        if (last?.message == "wifi") {
                            dao.progress(id, "Ожидание Wi-Fi", 0)
                            return@withContext Result.retry()
                        }
                    }
                }
                // Запасной путь для Яндекса — классический download-info с подписанным XML.
                if (source == "ya") {
                    val variants =
                        try {
                            pickVariants(api.downloadInfo(remote), cap)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            last = e
                            emptyList()
                        }
                    for (v in variants) {
                        ensureActive()
                        if (v.preview) continue
                        offered = true
                        dao.progress(id, "Получение ссылки · ${v.codec} ${v.kbps}", 0)
                        val link =
                            try {
                                Storage.resolve(v)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                last = e
                                continue
                            }
                        val ext = v.codec.take(6).filter { it.isLetterOrDigit() }.ifBlank { "bin" }
                        if (attempt(link, ext, "${v.codec} ${v.kbps}"))
                            return@withContext Result.success()
                    }
                }
            } catch (e: Paused) {
                return@withContext Result.success()
            }
            if (!offered && last == null) {
                val reason =
                    when (source) {
                        "sp" -> "Нет вариантов · нужен Spotify Premium и плеер этой сборки"
                        "yt" -> "Нет доступных аудиоформатов YouTube Music"
                        "sc" -> "Нет доступных аудиоформатов SoundCloud"
                        else -> "Нет вариантов · нужна подписка Плюс"
                    }
                dao.progress(id, "Ошибка · $reason", 0)
                return@withContext Result.failure()
            }
            val e = last ?: IOException()
            if (e is IOException && e.message == "wifi") {
                dao.progress(id, "Ожидание Wi-Fi", 0)
                return@withContext Result.retry()
            }
            val retry = io.exempale.provider.transient(e) && runAttemptCount < 3
            dao.progress(id, if (retry) "Повтор · ${failure(e)}" else "Ошибка · ${failure(e)}", 0)
            if (retry) Result.retry() else Result.failure()
        }
}

/** Уровни качества в порядке попыток. cap = null — лучшее доступное. */
private class Tier(
    val quality: String,
    val codecs: List<String>,
    val label: String,
    val ext: String,
)

internal fun youtubeQuality(cap: Int?) = when (cap) {
    128 -> "low"
    192 -> "nq"
    else -> "hq"
}

private fun downloadTiers(source: String, cap: Int?): List<Tier> =
    when (source) {
        "sc" ->
            if (cap == null || cap > 192)
                listOf(Tier("hq", listOf("mp3"), "MP3", "mp3"), Tier("nq", listOf("aac", "mp3"), "AAC/MP3", "mp3"))
            else listOf(Tier("nq", listOf("aac", "mp3"), "AAC/MP3", "mp3"))
        "yt" -> listOf(Tier(youtubeQuality(cap), listOf("m4a", "opus", "mp3"), "M4A/Opus", "m4a"))
        "sp" -> listOf(Tier("hq", listOf("ogg_vorbis", "mp3"), "OGG", "ogg"))
        else ->
            when (cap) {
                320 ->
                    listOf(
                        Tier("hq", listOf("mp3"), "MP3 320", "mp3"),
                        Tier("nq", listOf("aac", "he-aac", "mp3"), "AAC/MP3", "m4a"),
                    )
                null ->
                    listOf(
                        Tier("lossless", listOf("flac"), "FLAC", "flac"),
                        Tier("hq", listOf("mp3"), "MP3 320", "mp3"),
                        Tier("nq", listOf("aac", "he-aac", "mp3"), "AAC/MP3", "m4a"),
                    )
                else -> listOf(Tier("nq", listOf("aac", "he-aac", "mp3"), "AAC/MP3", "m4a"))
            }
    }

private fun sha256File(f: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { stream ->
        val buf = ByteArray(65536)
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            hash.update(buf, 0, n)
        }
    }
    return java.math.BigInteger(1, hash.digest()).toString(16).padStart(64, '0')
}

private fun isAudio(f: File): Boolean = audioExtension(f) != null

private fun audioExtension(f: File): String? {
    val head = ByteArray(12)
    val n = f.inputStream().use { it.read(head) }
    if (n < 4) return null
    fun at(i: Int, s: String) = head.copyOfRange(i, i + s.length).decodeToString() == s
    return when {
        at(0, "fLaC") -> "flac"
        at(0, "OggS") -> "ogg"
        head.copyOfRange(0, 4).contentEquals(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())) -> "webm"
        at(4, "ftyp") -> "m4a"
        at(0, "RIFF") -> "wav"
        at(0, "ID3") -> "mp3"
        head[0] == 0xFF.toByte() && head[1].toInt() and 0xF6 == 0xF0 -> "aac"
        head[0] == 0xFF.toByte() && head[1].toInt() and 0xE0 == 0xE0 -> "mp3"
        else -> null
    }
}

/**
 * Качает ссылку хранилища с ручным переходом по редиректам. Для Яндекса адрес обязан оставаться
 * внутри *.yandex.*; другим сервисам разрешены их CDN, а локальному мосту Spotify — http на
 * 127.0.0.1.
 */
internal fun strongTag(value: String?): String? =
    value?.takeIf { it.length in 2..512 && it.first() == '"' && it.last() == '"' &&
        it.drop(1).dropLast(1).all { ch -> ch.code in 33..126 && ch != '"' } }

internal fun checkedTail(tag: String?, actual: String?, range: String?, offset: Long, size: Long): Long? {
    if (offset <= 0 || tag == null || strongTag(actual) != tag) return null
    val total = try { resumedLength(range, offset, size) } catch (_: IOException) { return null }
    return total.takeIf { range == "bytes $offset-" + (total - 1) + "/$total" }
}

private suspend fun pull(
    url: String,
    part: File,
    yandexOnly: Boolean,
    marker: File?,
    onChunk: suspend (Long, Long) -> Unit,
): Long {
    var target = url
    var con: java.net.HttpURLConnection? = null
    try {
        var hops = 0
        while (true) {
            val uri = URI(target)
            val c =
                uri.toURL().openConnection() as java.net.HttpURLConnection
            con = c
            c.connectTimeout = 10000
            c.readTimeout = 16000
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept-Encoding", "identity")
            val key = marker?.let {
                MessageDigest.getInstance("SHA-256").digest(target.toByteArray())
                    .joinToString("") { b -> "%02x".format(b) }
            }
            val saved = marker?.takeIf { it.isFile }?.readText()
            val tag = saved?.takeIf { it.startsWith("$key ") }?.substringAfter(' ')?.let(::strongTag)
            val offset = if (tag != null) part.length() else 0L
            if (offset > 0) {
                c.setRequestProperty("Range", "bytes=$offset-")
                c.setRequestProperty("If-Range", tag)
            }
            val status = c.responseCode
            if (status in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException()
                c.disconnect()
                con = null
                require(++hops < 4)
                val next = uri.resolve(loc)
                val loopback =
                    (next.host == "127.0.0.1" || next.host == "localhost") && next.scheme == "http"
                require(next.scheme == "https" || loopback)
                if (yandexOnly && !loopback) {
                    require(
                        next.host?.endsWith(".yandex.net") == true ||
                            next.host?.endsWith(".yandex.ru") == true
                    )
                }
                target = next.toString()
                continue
            }
            if (status >= 500 || status == 429) throw IOException("HTTP $status")
            val actual = strongTag(c.getHeaderField("ETag"))
            val tail = if (status == 206)
                checkedTail(tag, actual, c.getHeaderField("Content-Range"), offset, c.contentLengthLong)
            else null
            if (offset > 0 && (status == 416 || status == 206 && tail == null)) {
                check(marker?.delete() == true)
                c.disconnect()
                continue
            }
            require(status == 200 || tail != null) { "HTTP $status" }
            val total = tail ?: c.contentLengthLong
            val dir = requireNotNull(part.parentFile)
            require(total <= 536870912 && dir.availableBytesNow() > maxOf(total - part.length(), 0L) + 67108864)
            var read = if (tail == null) 0L else offset
            c.inputStream.use { input ->
                FileOutputStream(part, tail != null).use { output ->
                    if (marker != null && tail == null) {
                        if (actual == null) marker.delete() else marker.writeText("$key $actual")
                    }
                    val buf = ByteArray(65536)
                    var last = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        require(read + n <= 536870912 && (total < 0 || read + n <= total))
                        output.write(buf, 0, n)
                        read += n
                        if (android.os.SystemClock.elapsedRealtime() - last > 500) {
                            require(read <= 536870912 && dir.availableBytesNow() > 33554432)
                            onChunk(read, total)
                            last = android.os.SystemClock.elapsedRealtime()
                        }
                    }
                }
            }
            if (total >= 0 && read != total) throw IOException("Incomplete download")
            require(read > 16384)
            return read
        }
    } finally {
        con?.disconnect()
    }
}

