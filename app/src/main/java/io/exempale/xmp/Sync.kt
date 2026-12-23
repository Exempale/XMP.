package io.exempale.xmp

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.room.withTransaction
import androidx.work.*
import io.exempale.provider.*
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.*

fun confirmed(sent: List<PendingSyncAction>, ids: Set<String>) =
    sent.filter { it.liked == (it.remote in ids) }

/** Ключ ожидающего действия: Яндекс хранит «сырой» id, остальные сервисы — с префиксом. */
fun syncKey(source: String, remote: String): String = if (source == "ya") remote else "$source-$remote"

/** Разбор ключа: "sc-123" → ("sc","123"), числовой id → ("ya", id). */
fun parseSyncKey(key: String): Pair<String, String> =
    if (
        key.length > 3 &&
            key[2] == '-' &&
            key.substring(0, 2) in setOf(Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE)
    )
        key.substring(0, 2) to key.substring(3)
    else "ya" to key

/** mediaId трека в очереди: у Яндекса сохранён исторический префикс yd-, у других — код сервиса. */
fun trackKey(source: String, remote: String?): String? =
    remote?.let { if (source == "ya") "yd-$it" else "$source-$it" }

/** Разбор mediaId обратно в пару (источник, удалённый id), null — не идентификатор трека. */
fun parseTrackKey(key: String): Pair<String, String>? {
    if (key.startsWith("yd-")) return "ya" to key.removePrefix("yd-")
    val source = key.take(2)
    return if (
        source in setOf(Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE) &&
            key.length > 3 &&
            key[2] == '-'
    )
        source to key.substring(3)
    else null
}

private val syncGate = Mutex()

fun schedule(c: Context, periodic: Boolean = false, force: Boolean = false) {
    if (!c.getSharedPreferences("private", 0).contains("auth")) return
    if(c.getSharedPreferences("account",0).getBoolean("playOnly",false)) return
    val wm = WorkManager.getInstance(c)
    val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    if (periodic)
        wm.enqueueUniquePeriodicWork(
            "period",
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<Sync>(6, TimeUnit.HOURS).setConstraints(network).build(),
        )
    wm.enqueueUniqueWork(
        "likes",
        if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,
        OneTimeWorkRequestBuilder<Sync>()
            .setInputData(workDataOf("force" to force))
            .setConstraints(network)
            .build(),
    )
}

// Создание OkHttp и Retrofit на каждый вызов дорого: при очереди загрузок это подвешивало
// приложение. Провайдер кэшируется по токену и переиспользуется.
private var cachedProvider: Pair<String, MusicProvider>? = null
private val cachedServices = mutableMapOf<String, MusicProvider>()

suspend fun Repository.provider(source: String = "ya"): MusicProvider =
    withContext(Dispatchers.IO) {
        when (source) {
            "ya" -> {
                val token = Vault(context).read() ?: throw LoginFailure("Сначала войдите в Яндекс Музыку")
                cachedProvider?.takeIf { it.first == token }?.second
                    ?: Yandex(token).also { cachedProvider = token to it }
            }            "sc" -> {
                cachedServices.getOrPut(source) {
                    val saved = Vault(context, "sc").read() ?: throw LoginFailure("Подключите SoundCloud в профиле")
                    val parts = saved.split('\n', limit = 2)
                    val clientId = parts.getOrNull(0).orEmpty()
                    val token = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
                    Soundcloud(clientId, token)
                }
            }
            "sp" -> cachedServices.getOrPut(source) {
                val cookie = Vault(context, "sp").read() ?: throw LoginFailure("Подключите Spotify в профиле")
                Spotify(cookie)
            }
            "yt" -> cachedServices.getOrPut(source) {
                val cookie = Vault(context, "yt").read() ?: throw LoginFailure("Подключите YouTube Music в профиле")
                YouTubeMusic(cookie)
            }
            else -> throw LoginFailure("Сервис не подключён")
        }
    }

/** Сброс кэша провайдеров после входа, выхода или отключения сервиса. */
fun resetProviders() {
    cachedServices.clear()
}

suspend fun Repository.merge(remote: Remote, liked: Boolean): Track =
    db.withTransaction {
        val source = remote.source
        val old =
            dao.byRemote(remote.id, source)
                ?: dao.candidates(remote.ms).singleOrNull {
                    it.source == source &&
                        matches(it, remote.title, remote.artist, remote.ms)
                }
        val t =
            old?.copy(
                remote = remote.id,
                liked = dao.queued(syncKey(source, remote.id))?.liked ?: liked,
                art = old.art ?: remote.cover,
                genre = old.genre ?: remote.genre,
                year = old.year ?: remote.year,
            )
                ?: Track(
                    (if (source == "ya") "ym-" else "$source-") + remote.id,
                    remote.title,
                    remote.artist,
                    remote.album,
                    remote.ms,
                    remote.cover,
                    remote.id,
                    source,
                    liked,
                    genre = remote.genre,
                    year = remote.year,
                )
        val merged =
            if (old != null && dao.audio(t.id) == null)
                t.copy(
                    title = remote.title,
                    artist = remote.artist,
                    album = remote.album,
                    ms = remote.ms,
                    genre = remote.genre,
                    year = remote.year,
                )
            else t
        dao.put(merged)
        merged
    }

class Sync(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = syncGate.withLock { perform() }

    private suspend fun perform(): Result =
        withContext(Dispatchers.IO) {
            if(applicationContext.getSharedPreferences("account",0).getBoolean("playOnly",false)) return@withContext Result.success()
            val repo = (applicationContext as Xmp).repo
            val dao = repo.dao
            suspend fun state(s: String) = dao.state(SyncState("sync", s))
            try {
                if (Vault(applicationContext).read() == null) {
                    state("Нет аккаунта")
                    return@withContext Result.success()
                }
                state("Синхронизация")
                val api = repo.provider()
                val uid = api.account()
                // Лайки других сервисов отправляются сразу и покидают очередь без подтверждения.
                val sent = dao.pending()
                for ((src, actions) in sent.groupBy { parseSyncKey(it.remote).first }) {
                    if (src == "ya") continue
                    val svc = runCatching { repo.provider(src) }.getOrNull() ?: continue
                    val svcUid = runCatching { svc.account() }.getOrNull() ?: continue
                    for (action in actions) {
                        svc.change(svcUid, parseSyncKey(action.remote).second, action.liked)
                        dao.clearIfUnchanged(action.remote, action.stamp, action.liked)
                    }
                }
                val yaActions = sent.filter { parseSyncKey(it.remote).first == "ya" }
                if (
                    applicationContext.getSharedPreferences("account", 0).getString("uid", null) !=
                        uid
                )
                    throw LoginFailure("Аккаунт изменился. Войдите повторно.")
                val entries = api.entries(uid)
                val ids = entries.keys
                val existing = dao.songs().first().mapNotNull { it.track.remote }.toSet()
                val last =
                    dao.states().first().find { it.key == "full" }?.status?.toLongOrNull() ?: 0L
                val full =
                    inputData.getBoolean("force", false) ||
                        System.currentTimeMillis() - last > 86400000
                val targets =
                    if (full || dao.states().first().none { it.key == "order4" }) ids
                    else ids - existing
                val sequence = ids.withIndex().associate { it.value to it.index }
                val nowOrder = System.currentTimeMillis()
                var count = 0
                for (batch in targets.chunked(50)) {
                    val rows = api.details(batch)
                    repo.db.withTransaction {
                        for (row in rows) if (row.id in ids) {
                            val prior = dao.byRemote(row.id, row.source)
                            val item = repo.merge(row, true)
                            if (
                                (prior == null || prior.addedAt == null || !prior.liked) &&
                                    dao.audio(item.id) == null
                            ) {
                                dao.put(
                                    item.copy(
                                        addedAt =
                                            entries[row.id] ?: nowOrder - (sequence[row.id] ?: 0)
                                    )
                                )
                            }
                        }
                    }
                    count += rows.size
                    state("Получено $count из ${targets.size}")
                }
                if (count == targets.size) dao.state(SyncState("order4", "ok"))
                val cleanup =
                    repo.context.settings.data.first()[booleanPreferencesKey("removeUnliked")] ==
                        true
                val acknowledged = confirmed(yaActions, ids)
                val removals = acknowledged.filterNot { it.liked }.map { it.remote }.toSet()
                val candidates = mutableListOf<String>()
                repo.db.withTransaction {
                    for (action in confirmed(yaActions, ids)) dao.clearIfUnchanged(
                        action.remote,
                        action.stamp,
                        action.liked,
                    )
                    val dirty = dao.pending().map { it.remote }.toSet()
                    for (song in dao.songs().first()) {
                        val t = song.track
                        val remote = t.remote ?: continue
                        // Сверка по статусу «понравилось» относится только к Яндексу.
                        if (t.source != "ya") continue
                        if (remote !in dirty) {
                            if (cleanup && remote !in ids && (t.liked || remote in removals))
                                candidates.add(t.id)
                            if (t.liked != (remote in ids))
                                dao.put(
                                    t.copy(
                                        liked = remote in ids,
                                        addedAt =
                                            if (remote in ids) entries[remote] ?: nowOrder
                                            else t.addedAt,
                                    )
                                )
                        }
                    }
                }
                for (id in candidates) {
                    if (withContext(Dispatchers.Main) { Audio.engine?.queued(id) == true }) continue
                    repo.db.withTransaction {
                        val current = dao.find(id) ?: return@withTransaction
                        val audio = dao.audio(id) ?: return@withTransaction
                        if (current.liked || dao.pref("source:$id")?.value != audio.digest)
                            return@withTransaction
                        val f = File(audio.path)
                        if (f.parentFile == repo.dir && (f.delete() || !f.exists())) {
                            dao.detach(id)
                            dao.clearFeatures(id)
                        }
                    }
                }
                val now = System.currentTimeMillis()
                dao.state(SyncState("last", now.toString()))
                if (full && count == targets.size) dao.state(SyncState("full", now.toString()))
                if (dao.pending().isNotEmpty()) {
                    state("Ожидание подтверждения изменений")
                    return@withContext if (runAttemptCount < 3) Result.retry() else Result.success()
                }
                repo.scheduleArt()
                try {
                    enqueueLiked(repo)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {}
                state(if (count < targets.size) "Часть треков недоступна" else "Готово")
                Result.success()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state(failure(e))
                if (transient(e) && runAttemptCount < 3) Result.retry() else Result.failure()
            }
        }
}
