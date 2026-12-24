package io.exempale.xmp

import android.content.Context
import android.graphics.BitmapFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.room.withTransaction
import androidx.work.*
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

suspend fun Repository.scheduleArt() {
    val prefs = context.settings.data.first()
    val wm = WorkManager.getInstance(context)
    if (prefs[booleanPreferencesKey("paused")] == true) {
        wm.cancelUniqueWork("covers")
        return
    }
    val wifi = prefs[booleanPreferencesKey("wifi")] == true
    val type = NetworkType.CONNECTED
    wm.enqueueUniqueWork(
        "covers",
        ExistingWorkPolicy.REPLACE,
        OneTimeWorkRequestBuilder<Covers>()
            .setInputData(workDataOf("wifi" to wifi))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(type)
                    .setRequiresStorageNotLow(true)
                    .build()
            )
            .build(),
    )
}

internal fun Track.needsYoutubeCoverUpdate(dir: File): Boolean {
    if (source != "yt" || art == null) return false
    val key = java.util.UUID.nameUUIDFromBytes(id.toByteArray()).toString()
    return art.startsWith("https://") || File(art) == File(dir, "$key.jpg") ||
        File(art) == File(dir, "$key-hd.jpg")
}

internal fun coverFileName(track: Track): String {
    val key = java.util.UUID.nameUUIDFromBytes(track.id.toByteArray()).toString()
    return if (track.source == io.exempale.provider.Sources.YOUTUBE) "$key-1080.jpg" else "$key.jpg"
}

class Covers(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result =
        withContext(Dispatchers.IO) {
            val repo = (applicationContext as Xmp).repo
            val dao = repo.dao
            val queue =
                dao.songs()
                    .first()
                    .map { it.track }
                    .filter { it.art?.startsWith("https://") == true }
            var bad = 0
            // Аватарные CDN сервисов, обложки которых XMP кэширует локально.
            val hosts =
                listOf(
                    "yandex.net",      // Яндекс Музыка (любой аватарный поддомен)
                    "sndcdn.com",      // SoundCloud
                    "scdn.co",         // Spotify
                    "spotifycdn.com",  // Spotify
                    "googleusercontent.com", // YouTube Music
                    "ytimg.com",       // YouTube Music
                )
            for ((i, t) in queue.withIndex()) {
                ensureActive()
                val url = URL(io.exempale.provider.youtubeCoverUrl(requireNotNull(t.art)))
                if (hosts.none { url.host.endsWith(it) }) continue
                if (inputData.getBoolean("wifi", false)) {
                    val cm =
                        applicationContext.getSystemService(
                            android.net.ConnectivityManager::class.java
                        )
                    if (
                        cm.getNetworkCapabilities(cm.activeNetwork)
                            ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) != true
                    )
                        return@withContext Result.retry()
                }
                val temp = File.createTempFile("cover", ".tmp", repo.dir)
                val con = url.openConnection() as HttpsURLConnection
                try {
                    check(repo.dir.availableBytesNow() > 16777216)
                    con.connectTimeout = 8000
                    con.readTimeout = 8000
                    // Аватары Яндекса отвечают редиректом на CDN — без перехода 200 не бывает.
                    con.instanceFollowRedirects = true
                    check(con.responseCode == 200)
                    con.inputStream.use { input ->
                        temp.outputStream().use { output ->
                            val buf = ByteArray(16384)
                            var total = 0
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                require(total < 5242880)
                                output.write(buf, 0, n)
                            }
                            if (con.contentLength > 0) check(total == con.contentLength)
                        }
                    }
                    val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(temp.path, opt)
                    require(opt.outWidth in 1..1600 && opt.outHeight in 1..1600)
                    val dest =
                        File(
                            repo.dir,
                            coverFileName(t),
                        )
                    check(temp.renameTo(dest))
                    repo.db.withTransaction {
                        val current = dao.find(t.id)
                        if (current != null && current.art == t.art)
                            dao.put(current.copy(art = dest.path))
                    }
                } catch (e: Exception) {
                    ensureActive()
                    bad++
                } finally {
                    con.disconnect()
                    temp.delete()
                }
                dao.state(SyncState("art", "${i+1} / ${queue.size} · ошибок $bad"))
            }
            if (bad > 0 && runAttemptCount < 3) Result.retry() else Result.success()
        }
}
