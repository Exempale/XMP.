package io.exempale.xmp

import android.os.Bundle
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.media3.common.MediaItem
import io.exempale.provider.Remote
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal val replacementKey = booleanPreferencesKey("autoSource")
private const val REPLACED = "xmp.replacement"

internal fun MediaItem.replacementId() = mediaMetadata.extras?.getString(REPLACED)

internal fun MediaItem.canRecover(): Boolean {
    val replacement = replacementId() ?: return true
    // A refreshed URL can also fail. Permit one more try on a different service.
    return replacement == mediaId && mediaMetadata.extras?.getInt(ATTEMPTS) == 1
}

private const val ATTEMPTS = "xmp.attempts"

// The queue, likes, cover and listening history keep the original logical track.
// Only the transport (including its MIME type) comes from the alternative.
internal fun MediaItem.transportFor(original: MediaItem): MediaItem {
    val metadata = original.mediaMetadata
    val extras = Bundle(metadata.extras ?: Bundle.EMPTY).apply {
        putString(REPLACED, mediaId)
        putInt(ATTEMPTS, getInt(ATTEMPTS) + 1)
    }
    return buildUpon().setMediaId(original.mediaId)
        .setMediaMetadata(metadata.buildUpon().setExtras(extras).build()).build()
}

internal fun Recording.closest(rows: List<Remote>) =
    rows.filter { matches(Recording(it.title, it.artist, it.ms)) }
        .minByOrNull { kotlin.math.abs(ms - it.ms) }

internal suspend fun Repository.alternative(
    target: Recording,
    original: Remote?,
    library: List<Song>,
    failedUri: String? = null,
    allowLocal: Boolean = true,
    allowNetwork: Boolean = true,
    refresh: Boolean = true,
): MediaItem? {
    if (context.settings.data.first()[replacementKey] == false) return null
    if (allowLocal) {
        val copy = withContext(Dispatchers.Default) {
            library.firstOrNull {
                !it.path.isNullOrBlank() && !it.track.banned &&
                    target.matches(it.track.recording()) &&
                    (it.path.startsWith("content://") || java.io.File(it.path).isFile) &&
                    it.item().localConfiguration?.uri.toString() != failedUri
            }
        }
        if (copy != null) return copy.item()
    }
    // Never submit a private file's metadata to a remote search.
    if (!allowNetwork || original == null) return null
    val sources = playbackSources(context)
    return withTimeoutOrNull(9000) {
        if (refresh && failedUri != null && original.source in sources) {
            val renewed = withTimeoutOrNull(3000) { streamItem(this@alternative, original) }
            if (renewed != null && renewed.localConfiguration?.uri.toString() != failedUri)
                return@withTimeoutOrNull renewed
        }
        if (target.ms <= 0 || target.title.isBlank() || target.artist.isBlank())
            return@withTimeoutOrNull null
        for (src in sources - original.source) {
            try {
                val item = withTimeoutOrNull(4000) {
                    val results = provider(src).search(target.artist + " " + target.title)
                    target.closest(results.songs)?.let { streamItem(this@alternative, it) }
                }
                if (item != null && item.localConfiguration?.uri.toString() != failedUri)
                    return@withTimeoutOrNull item
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Other connected services can still have this recording.
            }
        }
        null
    }
}

internal suspend fun Repository.resolveRecording(
    remote: Remote,
    library: List<Song>,
    allowLocal: Boolean = true,
): MediaItem? {
    streamItem(this, remote)?.let { return it }
    val replacement = alternative(Recording(remote.title, remote.artist, remote.ms),
        remote, library, allowLocal = allowLocal) ?: return null
    return replacement.transportFor(remote.streamMetadata())
}
