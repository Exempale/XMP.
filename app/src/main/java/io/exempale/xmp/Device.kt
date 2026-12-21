package io.exempale.xmp

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore

/** Read-only device index. Files are copied only on explicit import. */
fun deviceSongs(context: Context): List<Song> {
    val audio = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
    val songs = mutableListOf<Song>()
    val columns = arrayOf("_id", "title", "artist", "album", "duration", "date_added", "_size")
    context.contentResolver
        .query(audio, columns, "is_music != 0", null, "date_added DESC, _id DESC")
        ?.use { rows ->
            while (rows.moveToNext()) {
                val id = rows.getLong(0)
                val uri = ContentUris.withAppendedId(audio, id).toString()
                val t =
                    Track(
                        "device-$id",
                        rows.getString(1) ?: "Без названия",
                        rows.getString(2).orEmpty(),
                        rows.getString(3).orEmpty(),
                        rows.getLong(4),
                        addedAt = rows.getLong(5) * 1000,
                    )
                songs.add(
                    Song(t, uri, rows.getLong(6), null, null, null, null, null, 0, 0, null, 0)
                )
            }
        }
    return songs
}

fun playableCatalog(saved: List<Song>, device: List<Song>): List<Song> {
    if (device.isEmpty()) return saved
    fun key(t: Track) = t.artist.trim().lowercase() to t.title.trim().lowercase()
    val lookup = device.groupBy { key(it.track) }
    val known = saved.groupBy { key(it.track) }
    val covered = hashSetOf<String>()
    val merged =
        saved.map { s ->
            val t = s.track
            val source =
                lookup[key(t)]?.singleOrNull {
                    matches(t, it.track.title, it.track.artist, it.track.ms)
                }
            if (
                source != null &&
                    known[key(t)]?.count { matches(it.track, t.title, t.artist, t.ms) } == 1
            ) {
                covered += source.track.id
                if (s.path == null) s.copy(path = source.path, bytes = source.bytes) else s
            } else s
        }
    return merged + device.filterNot { it.track.id in covered }
}
