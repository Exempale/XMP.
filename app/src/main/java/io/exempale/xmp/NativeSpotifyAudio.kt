package io.exempale.xmp

import androidx.core.content.edit

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.google.protobuf.ByteString
import com.spotify.Authentication
import com.spotify.connectstate.Connect
import io.exempale.provider.ProviderException
import io.exempale.provider.Sources
import io.exempale.provider.Spotify
import io.exempale.provider.SpotifyAudio
import io.exempale.provider.SpotifyBridge
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import xyz.gianlu.librespot.audio.AbsChunkedInputStream
import xyz.gianlu.librespot.audio.decoders.AudioQuality
import xyz.gianlu.librespot.audio.decoders.VorbisOnlyAudioQuality
import xyz.gianlu.librespot.core.Session
import xyz.gianlu.librespot.metadata.TrackId

internal const val SPOTIFY_AUDIO_SCHEME = "xmp-spotify"
internal const val SPOTIFY_CACHED = "Кэшировано Spotify"

internal class NativeSpotifyAudio(private val context: Context, private val repo: Repository) : SpotifyAudio {
    private val mutex = Mutex()
    private var session: Session? = null
    private var sessionAccount: String? = null

    override suspend fun stream(id: String, quality: String): String? {
        require(id.matches(Regex("[A-Za-z0-9]{22}")))
        if (Vault(context, Sources.SPOTIFY).read() == null) return null
        return Uri.Builder().scheme(SPOTIFY_AUDIO_SCHEME).authority("track")
            .appendPath(id).appendQueryParameter("quality", quality).build().toString()
    }

    private suspend fun getSession(): Session = mutex.withLock {
        val account = context.getSharedPreferences("account", 0).getString("uid:sp", null)
        session?.takeIf { it.isValid && sessionAccount == account }?.let { return@withLock it }
        session?.close()
        session = null
        sessionAccount = null
        val spotify = repo.provider(Sources.SPOTIFY) as Spotify
        val (uid, token) = spotify.nativeSessionCredentials()
        if (account != null && account != uid)
            throw ProviderException("Медиатека Spotify связана с другим аккаунтом")
        val dir = File(context.cacheDir, "librespot/${digest(uid.toByteArray()).take(32)}")
        check(dir.mkdirs() || dir.isDirectory)
        val configuration = Session.Configuration.Builder()
            .setStoreCredentials(false)
            .setCacheEnabled(true)
            .setCacheDir(dir)
            .setDoCacheCleanUp(false)
            .setConnectionTimeout(15)
            .build()
        val credentials = Authentication.LoginCredentials.newBuilder()
            .setUsername(uid)
            .setTyp(Authentication.AuthenticationType.AUTHENTICATION_SPOTIFY_TOKEN)
            .setAuthData(ByteString.copyFromUtf8(token))
            .build()
        val opened = Session.Builder(configuration)
            .setDeviceName("XMP")
            .setDeviceType(Connect.DeviceType.SMARTPHONE)
            .credentials(credentials)
            .create()
        session = opened
        sessionAccount = uid
        context.getSharedPreferences("account", 0).edit { putString("uid:sp", uid) }
        opened
    }

    private fun audioQuality(quality: String) = when (quality) {
        "nq" -> AudioQuality.HIGH
        "low" -> AudioQuality.NORMAL
        else -> AudioQuality.VERY_HIGH
    }

    suspend fun open(id: String, quality: String): AbsChunkedInputStream = withContext(Dispatchers.IO) {
        require(id.matches(Regex("[A-Za-z0-9]{22}")))
        val active = getSession()
        active.contentFeeder().load(
            TrackId.fromBase62(id), VorbisOnlyAudioQuality(audioQuality(quality)), false, null
        ).`in`.stream()
    }

    override suspend fun cache(id: String, quality: String, progress: suspend (Long) -> Unit): Long =
        withContext(Dispatchers.IO) {
            require(id.matches(Regex("[A-Za-z0-9]{22}")))
            val active = getSession()
            val loaded = active.contentFeeder().load(
                TrackId.fromBase62(id), VorbisOnlyAudioQuality(audioQuality(quality)), false, null
            )
            val stream = loaded.`in`.stream()
            val expectedSize = stream.size()
            val fileId = loaded.metrics.fileId ?: throw IOException("Spotify не вернул идентификатор аудио")
            var read = 0L
            stream.use {
                val expected = it.available().toLong()
                if (expected <= 0 || expected > 536870912L || context.cacheDir.availableBytesNow() < expected + 33554432L)
                    throw IOException("Недостаточно места для кэша Spotify")
                val buffer = ByteArray(64 * 1024)
                try {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = it.read(buffer)
                        if (size < 0) break
                        read += size
                        progress(read)
                    }
                    if (read != expected) throw IOException("Кэш Spotify загружен не полностью")
                } finally {
                    buffer.fill(0)
                }
            }
            if (!active.cache().hasCompleteFile(fileId, expectedSize))
                throw IOException("Librespot не сохранил весь зашифрованный поток")
            context.getSharedPreferences("spotify_cache", 0).edit { putString(id, fileId) }
            read
        }

    suspend fun removeCached(id: String): Boolean = withContext(Dispatchers.IO) {
        val records = context.getSharedPreferences("spotify_cache", 0)
        val fileId = records.getString(id, null) ?: return@withContext true
        if (!fileId.matches(Regex("[a-fA-F0-9]{40}"))) return@withContext false
        val removed = mutex.withLock {
            val active = session
            if (active != null && active.isValid) active.cache().evictIfUnused(fileId)
            else {
                val uid = context.getSharedPreferences("account", 0).getString("uid:sp", null)
                    ?: return@withLock false
                val dir = File(context.cacheDir, "librespot/${digest(uid.toByteArray()).take(32)}")
                val file = File(File(dir, fileId.take(2)), fileId)
                !file.exists() || file.delete()
            }
        }
        if (removed) records.edit { remove(id) }
        removed
    }

    override suspend fun disconnect() = withContext(Dispatchers.IO) {
        mutex.withLock {
            session?.close()
            session = null
            sessionAccount = null
        }
    }
}

/** Media3 reads authenticated Spotify audio directly from the embedded client in memory. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SpotifyDataSource : BaseDataSource(true) {
    private var stream: AbsChunkedInputStream? = null
    private var uri: Uri? = null
    private var remaining = 0L
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val target = dataSpec.uri
        val id = target.lastPathSegment ?: throw IOException("Некорректный трек Spotify")
        val adapter = SpotifyBridge.audio as? NativeSpotifyAudio ?: throw IOException("Librespot не инициализирован")
        val input = try {
            runBlocking(Dispatchers.IO) { adapter.open(id, target.getQueryParameter("quality") ?: "hq") }
        } catch (e: Exception) {
            val message = if (e is ProviderException) e.message else "Librespot: проверьте подключение Spotify Premium"
            throw IOException(message ?: "Не удалось открыть Spotify Premium", e)
        }
        try {
            val header = input.position()
            val length = (input.size() - header).toLong()
            if (dataSpec.position > length) throw IOException("Позиция вне аудиопотока")
            if (dataSpec.position != 0L && dataSpec.position < length)
                input.seek((header + dataSpec.position).toInt())
            remaining = length - dataSpec.position
            if (dataSpec.length != C.LENGTH_UNSET.toLong()) remaining = minOf(remaining, dataSpec.length)
            stream = input
            uri = target
            transferStarted(dataSpec)
            started = true
            return remaining
        } catch (e: Exception) {
            input.close()
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val read = stream?.read(buffer, offset, minOf(length.toLong(), remaining).toInt()) ?: C.RESULT_END_OF_INPUT
        if (read == C.RESULT_END_OF_INPUT && remaining > 0L) throw java.io.EOFException("Неполный поток Spotify")
        if (read > 0) {
            remaining -= read
            bytesTransferred(read)
        }
        return read
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try {
            stream?.close()
        } finally {
            stream = null
            uri = null
            remaining = 0
            if (started) {
                started = false
                transferEnded()
            }
        }
    }
}
