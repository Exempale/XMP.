package io.exempale.xmp

import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory

// Never reuse cached bytes for a live URI. For long CBR podcasts use HTTP ranges
// instead of building a frame index by reading from the start on each forward seek.
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class RadioSource(private val standard: MediaSource.Factory) :
    MediaSource.Factory by standard {
    private val http = DefaultHttpDataSource.Factory()
    private val live = ProgressiveMediaSource.Factory(http)
    private val spotify = ProgressiveMediaSource.Factory(DataSource.Factory { SpotifyDataSource() })
    private val episodes =
        ProgressiveMediaSource.Factory(
            http,
            DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true),
        )

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        when {
            mediaItem.localConfiguration?.uri?.scheme == SPOTIFY_AUDIO_SCHEME -> spotify
            mediaItem.mediaId.isLiveRadio() -> live
            mediaItem.mediaId.startsWith("stream-medved-track-") -> episodes
            mediaItem.mediaId.startsWith("stream-podcast-") && mediaItem.localConfiguration?.uri?.scheme in listOf("http", "https") -> episodes
            else -> standard
        }.createMediaSource(mediaItem)
}
