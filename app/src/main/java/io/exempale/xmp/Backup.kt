package io.exempale.xmp

import android.net.Uri
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.*
import kotlinx.serialization.json.Json

@Serializable
private data class Saved(
    val sha: String,
    val title: String,
    val artist: String,
    val album: String,
    val liked: Boolean,
    val excluded: Boolean,
    val lists: List<String>,
    val mood: Int? = null,
    val popularity: Int? = null,
    val vocals: String? = null,
    val language: String? = null,
    val genre: String? = null,
)

@Serializable
private data class Archive(
    val version: Int,
    val tracks: List<Saved>,
    val profiles: Map<String, Profile>,
)

fun Model.backup(uri: Uri, restore: Boolean) = task {
    withContext(Dispatchers.IO) {
        if (!restore) {
            val links = dao.links().first().groupBy { it.id }
            val rows =
                dao.songs().first().mapNotNull { song ->
                    val t = song.track
                    val hash = dao.audio(t.id)?.digest ?: return@mapNotNull null
                    Saved(
                        hash,
                        t.title,
                        t.artist,
                        t.album,
                        t.liked,
                        t.banned,
                        links[t.id].orEmpty().map { it.list },
                        t.mood,
                        t.popularity,
                        t.vocals,
                        t.language,
                        t.genre,
                    )
                }
            val data = Archive(1, rows, profiles.value)
            requireNotNull(c.contentResolver.openOutputStream(uri, "wt")).bufferedWriter().use {
                it.write(Json.encodeToString(data))
            }
            notice.value = "Сохранено записей · ${rows.size}"
        } else {
            val text =
                requireNotNull(c.contentResolver.openInputStream(uri)).bufferedReader().use { reader
                    ->
                    buildString {
                        val buf = CharArray(8192)
                        while (true) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            require(length + n < 8388608)
                            append(buf, 0, n)
                        }
                    }
                }
            val data = Json.decodeFromString<Archive>(text)
            require(data.version == 1)
            var count = 0
            repo.db.withTransaction {
                for ((name, p) in data.profiles) {
                    require(
                        p.values.size == 9 && p.values.all { it in 0..100 } && p.filters.size == 7
                    )
                    dao.profile(WaveProfile(name, Json.encodeToString(p)))
                }
                for (row in data.tracks) {
                    val id = dao.duplicate(row.sha)?.id ?: continue
                    val t = dao.find(id) ?: continue
                    dao.put(
                        t.copy(
                            title = row.title,
                            artist = row.artist,
                            album = row.album,
                            liked = if (t.remote == null) row.liked else t.liked,
                            banned = row.excluded,
                            mood = row.mood ?: t.mood,
                            popularity = row.popularity ?: t.popularity,
                            vocals = row.vocals ?: t.vocals,
                            language = row.language ?: t.language,
                            genre = row.genre ?: t.genre,
                        )
                    )
                    row.lists.forEach { repo.add(it, id) }
                    count++
                }
            }
            notice.value = "Восстановлено $count из ${data.tracks.size}"
        }
    }
}
