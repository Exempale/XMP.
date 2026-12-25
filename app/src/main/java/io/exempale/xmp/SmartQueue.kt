package io.exempale.xmp

import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import io.exempale.provider.Remote

private const val SMART = "xmp.smart"

internal fun shouldContinue(
    enabled: Boolean, wave: Boolean, loading: Boolean, shuffle: Boolean,
    repeat: Int, id: String?, hasNext: Boolean,
) = enabled && !wave && !loading && !shuffle && repeat == Player.REPEAT_MODE_OFF &&
    !id.isNullOrBlank() && !id.startsWith("stream-") && !hasNext

internal fun MediaItem.recording() = Recording(
    mediaMetadata.title?.toString().orEmpty(), mediaMetadata.artist?.toString().orEmpty(),
    mediaMetadata.extras?.getLong(DURATION_KEY) ?: 0L,
)

internal fun MediaItem.asSeed(): Song? {
    val (source, id) = parseTrackKey(mediaId) ?: return null
    val r = recording()
    return Remote(id, r.title, r.artist, "", null, r.ms, mediaMetadata.genre?.toString(),
        null, source = source).asSong()
}

internal fun MediaItem.isAutomatic() = mediaMetadata.extras?.getBoolean(SMART) == true

internal fun MediaItem.automatic(): MediaItem {
    val extras = Bundle(mediaMetadata.extras ?: Bundle.EMPTY).apply { putBoolean(SMART, true) }
    return buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setExtras(extras).build()).build()
}

internal fun Player.enqueueManual(item: MediaItem) {
    // Rebuild the automatic tail from the user's latest choice.
    for (i in mediaItemCount - 1 downTo currentMediaItemIndex + 1)
        if (getMediaItemAt(i).isAutomatic()) removeMediaItem(i)
    addMediaItem(item)
}
