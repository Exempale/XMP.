package io.exempale.xmp

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.datastore.preferences.preferencesDataStore
import androidx.documentfile.provider.DocumentFile
import androidx.room.*
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.*
import java.security.*
import javax.inject.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

val Context.settings by preferencesDataStore("player")

@Entity(indices = [Index(value = ["remote", "source"], unique = true)])
data class Track(
    @PrimaryKey val id: String,
    val title: String,
    val artist: String,
    val album: String = "",
    val ms: Long = 0,
    val art: String? = null,
    val remote: String? = null,
    // defaultValue обязан совпадать с ALTER TABLE в MIGRATION_6_7, иначе Room отклонит схему.
    @ColumnInfo(defaultValue = "ya") val source: String = "ya",
    val liked: Boolean = false,
    val banned: Boolean = false,
    val genre: String? = null,
    val year: Int? = null,
    val addedAt: Long? = System.currentTimeMillis(),
    val mood: Int? = null,
    val language: String? = null,
    val vocals: String? = null,
    val popularity: Int? = null,
)

internal fun Track.withFavorite(value: Boolean, now: Long = System.currentTimeMillis()) =
    copy(liked = value, addedAt = if (value && !liked) now else addedAt)

@Entity data class Artist(@PrimaryKey val name: String)

@Entity data class Album(@PrimaryKey val name: String, val artist: String)

@Entity data class Playlist(@PrimaryKey val name: String, val cover: String? = null)

@Entity data class FollowedArtist(@PrimaryKey val id: String, val name: String, val photo: String?)

@Entity(primaryKeys = ["list", "id"]) data class PlaylistTrack(val list: String, val id: String, val position: Long? = null)

@Entity
data class AudioFile(
    @PrimaryKey val id: String,
    val path: String,
    val bytes: Long,
    val digest: String,
)

@Entity data class DownloadTask(@PrimaryKey val id: String, val state: String, val done: Long = 0)

@kotlinx.serialization.Serializable
@Entity
data class PlaybackHistory(
    @PrimaryKey(autoGenerate = true) val key: Long = 0,
    val id: String,
    val at: Long,
    val heard: Long,
    val skipped: Boolean,
    val started: Long? = null,
    val title: String? = null,
    val artist: String? = null,
    val genre: String? = null,
    val source: String? = null,
    val mode: String? = null,
    val profile: String? = null,
    val online: Boolean? = null,
    val liked: Boolean? = null,
    val completed: Boolean? = null,
    val repeated: Boolean? = null,
    val remoteId: String? = null,
    val duration: Long? = null,
    val finished: Boolean? = null,
)

@Entity data class UserPreference(@PrimaryKey val key: String, val value: String)

@Entity
data class TrackAudioFeatures(
    @PrimaryKey val id: String,
    val energy: Float,
    val bass: Float,
    val db: Float,
    val bpm: Int?,
    val centroid: Int? = null,
    val spectrum: String? = null,
    val tonal: String? = null,
    val revision: Int? = null,
)

@Entity data class WaveProfile(@PrimaryKey val name: String, val json: String)

@Entity data class SyncState(@PrimaryKey val key: String, val status: String)

@Entity
data class PendingSyncAction(
    @PrimaryKey val remote: String,
    val liked: Boolean,
    val stamp: Long = System.currentTimeMillis(),
)

internal fun Track.matchesMediaSearch(query: String): Boolean =
    query.isBlank() || listOf(title, artist, album, "$artist $title", "$title $artist").any {
        it.contains(query, ignoreCase = true)
    }

data class Song(
    @Embedded val track: Track,
    val path: String?,
    val bytes: Long?,
    val energy: Float?,
    val bass: Float?,
    val db: Float?,
    val bpm: Int?,
    val lastAt: Long?,
    val countPlayed: Int,
    val skips: Int,
    val heardMs: Long?,
    val lists: Int,
    val centroid: Int? = null,
    val spectrum: String? = null,
    val tonal: String? = null,
    val revision: Int? = null,
)

const val catalog =
    """SELECT Track.*, path, bytes, energy,bass,db,bpm,centroid,spectrum,tonal,revision,lastAt,ifnull(plays,0) as countPlayed,ifnull(skips,0) as skips,heardMs,ifnull(n,0) as lists FROM Track
LEFT JOIN AudioFile USING(id) LEFT JOIN TrackAudioFeatures USING(id)
LEFT JOIN (SELECT id,max(at) lastAt,count(*) plays,sum(skipped) skips,sum(heard) heardMs FROM PlaybackHistory GROUP BY id) USING(id)
LEFT JOIN (SELECT id,count(*) n FROM PlaylistTrack GROUP BY id) USING(id)
ORDER BY COALESCE(Track.addedAt,0) DESC,Track.rowid DESC"""

@Dao
interface Library {
    @Query("SELECT * FROM DownloadTask ORDER BY rowid") fun transfers(): Flow<List<DownloadTask>>

    @Query("SELECT * FROM DownloadTask WHERE id=:id")
    suspend fun transfer(id: String): DownloadTask?

    @Upsert suspend fun saveTask(t: DownloadTask)

    @Query("DELETE FROM DownloadTask WHERE id=:id") suspend fun dropTask(id: String)

    @Query("UPDATE DownloadTask SET state=:state,done=:bytes WHERE id=:id AND state!='Пауза'")
    suspend fun progress(id: String, state: String, bytes: Long): Int

    @Query("SELECT * FROM UserPreference WHERE `key`=:key")
    suspend fun pref(key: String): UserPreference?

    @Upsert suspend fun pref(row: UserPreference)

    @Query(catalog) fun songs(): Flow<List<Song>>

    @Query("SELECT * FROM Playlist") fun playlists(): Flow<List<Playlist>>

    @Query("SELECT * FROM FollowedArtist ORDER BY name COLLATE NOCASE")
    fun followed(): Flow<List<FollowedArtist>>
    @Upsert suspend fun follow(artist: FollowedArtist)
    @Query("UPDATE FollowedArtist SET name=:name WHERE id=:id AND name=id")
    suspend fun renameFollowedArtist(id: String, name: String)
    @Query("DELETE FROM FollowedArtist WHERE id=:id") suspend fun unfollow(id:String)

    @Query("SELECT * FROM PlaylistTrack ORDER BY COALESCE(position,rowid),rowid") fun links(): Flow<List<PlaylistTrack>>

    @Query("SELECT * FROM WaveProfile") fun profiles(): Flow<List<WaveProfile>>

    @Query("SELECT * FROM PendingSyncAction WHERE remote=:id")
    suspend fun queued(id: String): PendingSyncAction?

    @Query("SELECT COUNT(*) FROM PendingSyncAction") fun unsent(): Flow<Int>

    @Query("SELECT * FROM PendingSyncAction") suspend fun pending(): List<PendingSyncAction>

    @Query("SELECT * FROM SyncState") fun states(): Flow<List<SyncState>>

    @Query("SELECT * FROM Track WHERE id=:id") suspend fun find(id: String): Track?

    @Query("SELECT * FROM AudioFile WHERE id=:id") suspend fun audio(id: String): AudioFile?

    @Query("SELECT * FROM AudioFile WHERE digest=:hash")
    suspend fun duplicate(hash: String): AudioFile?

    @Query("DELETE FROM AudioFile WHERE id=:id") suspend fun detach(id: String)

    @Query("DELETE FROM TrackAudioFeatures WHERE id=:id") suspend fun clearFeatures(id: String)

    @Query("DELETE FROM Track WHERE id=:id") suspend fun remove(id: String)

    @Query("DELETE FROM PlaylistTrack WHERE id=:id") suspend fun unlink(id: String)

    @Query("DELETE FROM PendingSyncAction WHERE remote=:remote AND stamp=:stamp AND liked=:liked")
    suspend fun clearIfUnchanged(remote: String, stamp: Long, liked: Boolean)

    @Query("SELECT * FROM Track WHERE remote=:id AND source=:source")
    suspend fun byRemote(id: String, source: String): Track?

    @Query("SELECT * FROM Track WHERE remote IS NULL AND ms BETWEEN :ms-2000 AND :ms+2000")
    suspend fun candidates(ms: Long): List<Track>

    @Upsert suspend fun put(t: Track)

    @Upsert suspend fun file(f: AudioFile)

    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun playlist(p: Playlist): Long
    @Query("SELECT * FROM Playlist WHERE name=:name") suspend fun findList(name:String):Playlist?
    @Query("UPDATE Playlist SET name=:name,cover=:cover WHERE name=:old")
    suspend fun editList(old:String,name:String,cover:String?)
    @Query("UPDATE PlaylistTrack SET list=:name WHERE list=:old")
    suspend fun renameLinks(old:String,name:String)
    @Query("UPDATE UserPreference SET value=:name WHERE value=:old AND `key` LIKE 'playlist:%'")
    suspend fun renameImportedList(old: String, name: String)
    @Query("SELECT * FROM PlaylistTrack WHERE list=:name ORDER BY COALESCE(position,rowid),rowid")
    suspend fun ordered(name:String):List<PlaylistTrack>
    @Query("DELETE FROM PlaylistTrack WHERE list=:name AND id=:id")
    suspend fun removeFrom(name:String,id:String)
    @Query("SELECT COALESCE(MAX(COALESCE(position,rowid)),0)+1 FROM PlaylistTrack WHERE list=:name")
    suspend fun nextPosition(name:String):Long
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun append(row:PlaylistTrack)

    @Upsert suspend fun link(p: PlaylistTrack)

    @Upsert suspend fun profile(p: WaveProfile)

    @Upsert suspend fun feature(f: TrackAudioFeatures)

    @Upsert suspend fun state(s: SyncState)

    @Upsert suspend fun queue(q: PendingSyncAction)

    @Upsert suspend fun artist(a: Artist)

    @Upsert suspend fun album(a: Album)

    @Query("""
        SELECT DISTINCT CASE
            WHEN id LIKE 'ym-%' THEN 'yd-' || SUBSTR(id,4)
            WHEN id LIKE 'yd-%' OR id LIKE 'sc-%' OR id LIKE 'sp-%' OR id LIKE 'yt-%' THEN id
            WHEN remoteId IS NOT NULL THEN 'yd-' || remoteId
            ELSE id END
        FROM PlaybackHistory
        WHERE remoteId IS NOT NULL OR id LIKE 'ym-%' OR id LIKE 'yd-%'
            OR id LIKE 'sc-%' OR id LIKE 'sp-%' OR id LIKE 'yt-%'
    """)
    suspend fun playedRemoteIds(): List<String>

    @Query("SELECT * FROM PlaybackHistory WHERE heard>0 AND finished=1 ORDER BY at DESC LIMIT 100")
    suspend fun recentListening(): List<PlaybackHistory>

    @Upsert suspend fun log(h: PlaybackHistory)
    @Query("SELECT * FROM PlaybackHistory WHERE heard>0 ORDER BY at") fun history(): Flow<List<PlaybackHistory>>
    @Query("DELETE FROM PlaybackHistory") suspend fun resetHistory()
    @Query("SELECT * FROM TrackAudioFeatures WHERE id=:id") suspend fun features(id:String): TrackAudioFeatures?
    @Insert(onConflict=OnConflictStrategy.IGNORE) suspend fun restoreHistory(rows:List<PlaybackHistory>)
}

@Database(
    entities =
        [
            Track::class,
            Artist::class,
            Album::class,
            Playlist::class,
            FollowedArtist::class,
            PlaylistTrack::class,
            AudioFile::class,
            DownloadTask::class,
            PlaybackHistory::class,
            UserPreference::class,
            TrackAudioFeatures::class,
            WaveProfile::class,
            SyncState::class,
            PendingSyncAction::class,
        ],
    version = 8,
    autoMigrations =
        [
            AutoMigration(from = 5, to = 6),
            AutoMigration(from = 4, to = 5),
            AutoMigration(from = 3, to = 4),
            AutoMigration(from = 1, to = 2),
            AutoMigration(from = 2, to = 3),
        ],
)
abstract class MusicDb : RoomDatabase() {
    abstract fun library(): Library
}

/** 6→7: у треков появляется источник (source) и уникальность remote меняется на пару полей. */
private val MIGRATION_6_7 =
    object : androidx.room.migration.Migration(6, 7) {
        override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE Track ADD COLUMN source TEXT NOT NULL DEFAULT 'ya'")
            db.execSQL("DROP INDEX IF EXISTS index_Track_remote")
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS `index_Track_remote_source` " +
                    "ON `Track` (`remote`, `source`)"
            )
        }
    }

/**
 * 7→8 обновляет хеш Room. При чистой установке 0.50 таблица Track также могла
 * создаться без DEFAULT у source; в таком случае приводим её к актуальной схеме.
 */
private val MIGRATION_7_8 =
    object : androidx.room.migration.Migration(7, 8) {
        override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
            val hasSourceDefault = db.query("PRAGMA table_info(`Track`)").use { columns ->
                val name = columns.getColumnIndexOrThrow("name")
                val defaultValue = columns.getColumnIndexOrThrow("dflt_value")
                var found = false
                while (columns.moveToNext()) {
                    if (columns.getString(name) == "source") {
                        found = !columns.isNull(defaultValue)
                        break
                    }
                }
                found
            }
            if (hasSourceDefault) return

            db.execSQL("""CREATE TABLE `Track_new` (
                `id` TEXT NOT NULL, `title` TEXT NOT NULL, `artist` TEXT NOT NULL,
                `album` TEXT NOT NULL, `ms` INTEGER NOT NULL, `art` TEXT, `remote` TEXT,
                `source` TEXT NOT NULL DEFAULT 'ya', `liked` INTEGER NOT NULL,
                `banned` INTEGER NOT NULL, `genre` TEXT, `year` INTEGER, `addedAt` INTEGER,
                `mood` INTEGER, `language` TEXT, `vocals` TEXT, `popularity` INTEGER,
                PRIMARY KEY(`id`))""")
            val fields = "rowid, id, title, artist, album, ms, art, remote, source, " +
                "liked, banned, genre, year, addedAt, mood, language, vocals, popularity"
            db.execSQL("INSERT INTO Track_new ($fields) SELECT $fields FROM Track")
            db.execSQL("DROP TABLE `Track`")
            db.execSQL("ALTER TABLE `Track_new` RENAME TO `Track`")
            db.execSQL("CREATE UNIQUE INDEX `index_Track_remote_source` ON `Track` (`remote`, `source`)")
            // Триггер first_added заново создаётся в onOpen после миграции.
        }
    }

@Singleton
class Repository @Inject constructor(@ApplicationContext val context: Context) {
    val db = Room.databaseBuilder(context, MusicDb::class.java, "xmp.db")
        .addMigrations(MIGRATION_6_7, MIGRATION_7_8)
        .addCallback(object : RoomDatabase.Callback() {
            override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""INSERT OR IGNORE INTO UserPreference(`key`,value)
                    SELECT 'firstAdded',title FROM Track WHERE addedAt IS NOT NULL
                    ORDER BY addedAt,rowid LIMIT 1""")
                db.execSQL("""CREATE TRIGGER IF NOT EXISTS first_added AFTER INSERT ON Track
                    WHEN NEW.addedAt IS NOT NULL AND NOT EXISTS
                    (SELECT 1 FROM UserPreference WHERE `key`='firstAdded')
                    BEGIN INSERT INTO UserPreference(`key`,value) VALUES('firstAdded',NEW.title); END""")
            }
        }).build()
    val dao = db.library()
    val device = MutableStateFlow(emptyList<Song>())
    val playable = combine(dao.songs(), device, ::playableCatalog).flowOn(Dispatchers.Default)
    val dir = File(context.filesDir, "audio").apply { mkdirs() }

    suspend fun like(t: Track) {
        val changed = db.withTransaction {
            val current = dao.find(t.id) ?: return@withTransaction null
            val next = current.withFavorite(!current.liked).copy(banned = false)
            dao.put(next)
            current.remote?.let { dao.queue(PendingSyncAction(syncKey(current.source, it), next.liked)) }
            next
        }
        if (changed?.liked == true) {
            withContext(Dispatchers.Main) { Audio.engine?.markLike(changed) }
            enqueuePriority(this, changed)
        }
    }

    suspend fun add(list: String, id: String) {
        if (list == "♥") {
            dao.find(id)?.takeIf { !it.liked }?.let { like(it) }
            return
        }
        if (list.isNotBlank()) {
            db.withTransaction {
                dao.playlist(Playlist(list))
                dao.append(PlaylistTrack(list, id, dao.nextPosition(list)))
            }
        }
    }

    private val transfersLock = kotlinx.coroutines.sync.Mutex()

    suspend fun import(
        uris: List<Uri>,
        tree: Boolean,
        list: String,
        report: (String) -> Unit,
    ): Int {
        transfersLock.lock()
        try {
            return ingest(uris, tree, list, report)
        } finally {
            transfersLock.unlock()
        }
    }

    private suspend fun ingest(
        uris: List<Uri>,
        tree: Boolean,
        list: String,
        report: (String) -> Unit,
    ) =
        withContext(Dispatchers.IO) {
            var ok = 0
            var bad = 0
            var dup = 0
            suspend fun visit(doc: DocumentFile) {
                ensureActive()
                if (doc.isDirectory) {
                    doc.listFiles().forEach { visit(it) }
                    return
                }
                val name = doc.name ?: "audio"
                val ext = name.substringAfterLast('.', "").lowercase()
                if (tree && ext !in "mp3 flac wav aac m4a ogg opus".split(" ")) return
                report("Импорт · $name")
                val temp = File.createTempFile("xmp", ".part", dir)
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    require(dir.availableBytesNow() > doc.length() + 16777216)
                    DigestInputStream(
                            requireNotNull(context.contentResolver.openInputStream(doc.uri)),
                            digest,
                        )
                        .use { input -> temp.outputStream().use { input.copyTo(it) } }
                    val hash =
                        java.math.BigInteger(1, digest.digest()).toString(16).padStart(64, '0')
                    val old = dao.duplicate(hash)
                    if (old != null) {
                        if (doc.uri.scheme != "file")
                            dao.pref(UserPreference("source:${old.id}", "SAF"))
                        add(list, old.id)
                        dup++
                        return
                    }
                    val r = MediaMetadataRetriever()
                    try {
                        r.setDataSource(temp.path)
                        fun tag(k: Int) = r.extractMetadata(k)?.trim()
                        require(tag(16) == "yes")
                        val title = tag(7).orEmpty().recoverText(name)
                        val artist = tag(2) ?: "Неизвестный исполнитель"
                        val ms = tag(9)?.toLongOrNull() ?: 0
                        val match =
                            dao.songs().first().singleOrNull {
                                it.path == null && matches(it.track, title, artist, ms)
                            }
                        val id = match?.track?.id ?: java.util.UUID.randomUUID().toString()
                        val art =
                            r.embeddedPicture?.let { data ->
                                File(dir, "$hash.jpg").apply { writeBytes(data) }.path
                            } ?: match?.track?.art
                        val t =
                            match
                                ?.track
                                ?.copy(art = art, ms = ms, addedAt = System.currentTimeMillis())
                                ?: Track(
                                    id,
                                    title,
                                    artist,
                                    tag(1).orEmpty(),
                                    ms,
                                    art,
                                    genre = tag(6),
                                    year = tag(8)?.toIntOrNull(),
                                )
                        val dest = File(dir, "$hash.${ext.take(6).filter{it.isLetterOrDigit()}}")
                        check(temp.renameTo(dest))
                        db.withTransaction {
                            dao.put(t)
                            dao.artist(Artist(artist))
                            dao.album(Album(t.album, artist))
                            dao.file(AudioFile(id, dest.path, dest.length(), hash))
                            dao.pref(
                                UserPreference(
                                    "source:$id",
                                    if (doc.uri.scheme == "file") hash else "SAF",
                                )
                            )
                            add(list, id)
                        }
                        ok++
                    } finally {
                        r.release()
                    }
                } catch (e: Exception) {
                    ensureActive()
                    bad++
                } finally {
                    temp.delete()
                }
            }
            for (uri in uris) visit(
                requireNotNull(
                    if (uri.scheme == "file") DocumentFile.fromFile(File(requireNotNull(uri.path)))
                    else if (tree) DocumentFile.fromTreeUri(context, uri)
                    else DocumentFile.fromSingleUri(context, uri)
                )
            )
            report("Добавлено $ok · дубликатов $dup · ошибок $bad")
            ok + dup
        }
}

fun matches(t: Track, title: String, artist: String, ms: Long) =
    t.title.equals(title, true) &&
        t.artist.equals(artist, true) &&
        ms > 0 &&
        t.ms > 0 &&
        kotlin.math.abs(t.ms - ms) <= 2000
