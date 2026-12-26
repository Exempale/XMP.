package io.exempale.xmp

import androidx.core.content.edit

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

// A provider may return HTTP 200 with a truncated collection and no total.
internal fun guardSnapshot(previous: Collection<String>, incoming: Set<String>) {
    if (previous.isEmpty()) return
    val missing = previous.count { it !in incoming }
    if (incoming.isEmpty() || missing >= 10 || (missing >= 2 && missing * 4 >= previous.size))
        throw ProviderException("Сервис вернул слишком мало прежних треков. Удаление приостановлено.")
}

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

internal fun confirmedForSource(source: String, sent: List<PendingSyncAction>, ids: Set<String>) =
    sent.filter {
        val (actionSource, remote) = parseSyncKey(it.remote)
        actionSource == source && it.liked == (remote in ids)
    }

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

internal fun connectedSyncSources(c: Context): List<String> {
    val p = c.getSharedPreferences("private", 0)
    return listOf(Sources.YANDEX, Sources.SOUNDCLOUD, Sources.SPOTIFY, Sources.YOUTUBE).filter { source ->
        if (source == Sources.YANDEX)
            p.contains("auth") && !c.getSharedPreferences("account", 0).getBoolean("playOnly", false)
        else p.getBoolean("svc-$source", false)
    }
}

fun schedule(c: Context, periodic: Boolean = false, force: Boolean = false) {
    if (connectedSyncSources(c).isEmpty()) return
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
@Volatile private var cachedProvider: Pair<String, MusicProvider>? = null
private val cachedServices = java.util.concurrent.ConcurrentHashMap<String, MusicProvider>()

suspend fun Repository.provider(source: String = "ya"): MusicProvider =
    withContext(Dispatchers.IO) {
        when (source) {
            "ya" -> {
                val token = Vault(context).read() ?: throw LoginFailure("Сначала войдите в Яндекс Музыку")
                cachedProvider?.takeIf { it.first == token }?.second
                    ?: Yandex(token).also { cachedProvider = token to it }
            }
            "sc", "sp" -> cachedServices.computeIfAbsent(source) {
                val saved = Vault(context, source).read() ?: throw LoginFailure("Подключите сервис в профиле")
                browserProvider(context, source, saved)
            }
            "yt" -> cachedServices.computeIfAbsent(source) {
                val cookie = Vault(context, "yt").read() ?: throw LoginFailure("Подключите YouTube Music в профиле")
                YouTubeMusic(cookie)
            }
            else -> throw LoginFailure("Сервис не подключён")
        }
    }

private val publicYoutube by lazy { YouTubeMusic("") }

suspend fun Repository.searchProvider(source: String): MusicProvider =
    if (source == Sources.YOUTUBE && Vault(context, source).read() == null) publicYoutube else provider(source)

/** Сброс кэша провайдеров после входа, выхода или отключения сервиса. */
fun resetProvider(source: String) {
    if (source == Sources.YANDEX) cachedProvider = null
    else cachedServices.remove(source)
}

suspend fun Repository.merge(remote: Remote, liked: Boolean): Track =
    db.withTransaction {
        val source = remote.source
        val old =
            dao.byRemote(remote.id, source)
                ?: dao.candidates(remote.ms).singleOrNull {
                    it.source == source && it.remote == null &&
                        matches(it, remote.title, remote.artist, remote.ms)
                }
        val pending = dao.queued(syncKey(source, remote.id))
        val favorite = pending?.liked ?: liked
        val t =
            old?.withFavorite(favorite, pending?.stamp ?: System.currentTimeMillis())?.copy(
                remote = remote.id,
                title = old.title.recoverText(remote.title),
                artist = old.artist.recoverText(remote.artist),
                album = old.album.recoverText(remote.album),
                art = if (source == Sources.YOUTUBE && remote.cover != null &&
                    old.needsYoutubeCoverUpdate(dir)
                ) remote.cover else old.art ?: remote.cover,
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
                    favorite,
                    genre = remote.genre,
                    year = remote.year,
                )
        val merged =
            if (old != null && dao.audio(t.id) == null)
                t.copy(
                    title = remote.title.recoverText(old.title),
                    artist = remote.artist.recoverText(old.artist),
                    album = remote.album.recoverText(old.album),
                    ms = remote.ms,
                    genre = remote.genre,
                    year = remote.year,
                )
            else t
        dao.put(merged)
        merged
    }

/** Synchronizes an imported playlist from its stable remote identity. */
suspend fun Repository.syncPlaylist(api: MusicProvider, uid: String, source: String, ref: CollectionRef): Int {
    val rows = api.playlist(uid, ref.kind).filter { it.source == source }.distinctBy { it.id }
    return db.withTransaction {
        val key = "playlist:$source:${ref.kind}"
        val stored = dao.pref(key)?.value
        val title = stored ?: run {
            val base = Sources.title(source) + " · " + ref.title
            var candidate = base
            var suffix = 1
            while (dao.findList(candidate) != null) {
                candidate = "$base · ${ref.kind}" + if (suffix == 1) "" else " ($suffix)"
                suffix++
            }
            candidate
        }
        dao.playlist(Playlist(title))
        dao.pref(UserPreference(key, title))
        val tracks = rows.map { row ->
            merge(row, dao.byRemote(row.id, source)?.liked ?: false)
        }
        val ids = tracks.map { it.id }.toSet()
        val previous = dao.ordered(title)
        guardSnapshot(previous.map { it.id }, ids)
        for (old in previous) if (old.id !in ids) dao.removeFrom(title, old.id)
        tracks.forEachIndexed { index, track ->
            dao.link(PlaylistTrack(title, track.id, index.toLong()))
        }
        tracks.size
    }
}

class Sync(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result = syncGate.withLock {
        withContext(Dispatchers.IO) {
            val repo = (applicationContext as Xmp).repo
            val dao = repo.dao
            val sources = connectedSyncSources(applicationContext)
            if (sources.isEmpty()) {
                dao.state(SyncState("sync", "Нет аккаунтов"))
                return@withContext Result.success()
            }
            val failures = mutableListOf<String>()
            var retry = false
            for (source in sources) {
                try {
                    dao.state(SyncState("sync", "Синхронизация · " + Sources.title(source)))
                    synchronize(repo, source)
                    if (source in connectedSyncSources(applicationContext))
                        dao.state(SyncState("sync:$source", "Готово"))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (source !in connectedSyncSources(applicationContext)) continue
                    val message = Sources.title(source) + " · " + failure(e)
                    failures += message
                    dao.state(SyncState("sync:$source", message))
                    retry = retry || transient(e) || dao.pending().any { parseSyncKey(it.remote).first == source }
                }
            }
            dao.state(SyncState("last", System.currentTimeMillis().toString()))
            repo.scheduleArt()
            try { enqueueLiked(repo) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            dao.state(SyncState("sync", failures.joinToString(" · ").ifEmpty { "Готово" }))
            if (retry && runAttemptCount < 3) Result.retry() else Result.success()
        }
    }

    private suspend fun synchronize(repo: Repository, source: String) {
        val dao = repo.dao
        val api = repo.provider(source)
        val uid = api.account()
        val account = applicationContext.getSharedPreferences("account", 0)
        val accountKey = if (source == Sources.YANDEX) "uid" else "uid:$source"
        val previous = account.getString(accountKey, null)
        if (previous != null && previous != uid)
            throw LoginFailure("Аккаунт изменился. Подключите прежний аккаунт.")
        if (previous == null) account.edit { putString(accountKey, uid) }

        val sent = dao.pending().filter { parseSyncKey(it.remote).first == source }
        // Confirm only against the fresh remote snapshot, keeping any newer local changes.
        var writeError: Exception? = null
        for (action in sent) {
            if (source !in connectedSyncSources(applicationContext)) return
            try { api.change(uid, parseSyncKey(action.remote).second, action.liked) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { writeError = e }
        }
        val entries = api.entries(uid)
        if (source !in connectedSyncSources(applicationContext)) return
        val ids = entries.keys
        val states = dao.states().first()
        val fullKey = if (source == Sources.YANDEX) "full" else "full:$source"
        val last = states.find { it.key == fullKey }?.status?.toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        val full = inputData.getBoolean("force", false) || now - last > 86400000
        val existing = dao.songs().first().filter { it.track.source == source &&
            !(source == Sources.YOUTUBE && it.track.needsYoutubeCoverUpdate(repo.dir)) }
            .mapNotNull { it.track.remote }.toSet()
        val targets = if (full) ids else ids - existing
        val sequence = ids.withIndex().associate { it.value to it.index }
        var count = 0
        for (batch in targets.chunked(50)) {
            if (source !in connectedSyncSources(applicationContext)) return
            val rows = api.details(batch).filter { it.id in batch && it.source == source }.distinctBy { it.id }
            if (source !in connectedSyncSources(applicationContext)) return
            repo.db.withTransaction {
                for (row in rows) {
                    val prior = dao.byRemote(row.id, source)
                    val item = repo.merge(row, true)
                    if ((prior == null || prior.addedAt == null || !prior.liked) && item.liked &&
                        dao.queued(syncKey(source, row.id)) == null)
                        dao.put(item.copy(addedAt = entries[row.id] ?: now - (sequence[row.id] ?: 0)))
                }
            }
            count += rows.size
            dao.state(SyncState("sync", Sources.title(source) + " · $count из ${targets.size}"))
        }
        if (source !in connectedSyncSources(applicationContext)) return
        if (count < targets.size) throw ProviderException("Часть треков недоступна")
        val cleanup = repo.context.settings.data.first()[booleanPreferencesKey("removeUnliked")] == true
        val acknowledged = confirmedForSource(source, sent, ids)
        val removals = acknowledged.filterNot { it.liked }.map { parseSyncKey(it.remote).second }.toSet()
        val candidates = mutableListOf<String>()
        repo.db.withTransaction {
            for (action in acknowledged) dao.clearIfUnchanged(action.remote, action.stamp, action.liked)
            val dirty = dao.pending().map { it.remote }.toSet()
            val songs = dao.songs().first()
            val previousLikes = songs.mapNotNull { song ->
                val t = song.track
                t.remote?.takeIf { t.source == source && t.liked && syncKey(source, it) !in dirty }
            }
            guardSnapshot(previousLikes, ids)
            for (song in songs) {
                val t = song.track
                val remote = t.remote ?: continue
                if (t.source != source || syncKey(source, remote) in dirty) continue
                if (cleanup && remote !in ids && (t.liked || remote in removals)) candidates += t.id
                if (t.liked != (remote in ids))
                    dao.put(t.copy(liked = remote in ids,
                        addedAt = if (remote in ids) entries[remote] ?: now else t.addedAt))
            }
        }
        for (id in candidates) {
            if (withContext(Dispatchers.Main) { Audio.engine?.queued(id) == true }) continue
            repo.db.withTransaction {
                val current = dao.find(id) ?: return@withTransaction
                val audio = dao.audio(id) ?: return@withTransaction
                if (current.liked || dao.pref("source:$id")?.value != audio.digest) return@withTransaction
                val f = File(audio.path)
                if (f.parentFile == repo.dir && (f.delete() || !f.exists())) {
                    dao.detach(id)
                    dao.clearFeatures(id)
                }
            }
        }
        if (full && count == targets.size) dao.state(SyncState(fullKey, now.toString()))
        val playlistKey = "playlists:$source"
        val playlistLast = states.find { it.key == playlistKey }?.status?.toLongOrNull() ?: 0L
        if (inputData.getBoolean("force", false) || now - playlistLast > 86400000) {
            val refs = api.playlists(uid)
            for (ref in refs) {
                if (source !in connectedSyncSources(applicationContext)) return
                // The user explicitly imports individual playlists; keep those copies up to date.
                if (dao.pref("playlist:$source:${ref.kind}") != null) repo.syncPlaylist(api, uid, source, ref)
            }
            dao.state(SyncState(playlistKey, now.toString()))
        }
        if (dao.pending().any { parseSyncKey(it.remote).first == source })
            throw writeError ?: ProviderException("Ожидание подтверждения изменений")
    }
}
