package io.exempale.xmp

import androidx.core.net.toUri
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Keep real punctuation, emoji, combining marks and non-Latin scripts intact.
internal fun String.damagedText(): Boolean =
    '\uFFFD' in this || (count { it == '?' } >= 3 && none { it.isLetterOrDigit() })

internal fun String.recoverText(candidate: String?): String =
    if ((isBlank() || damagedText()) && !candidate.isNullOrBlank() && !candidate.damagedText())
        candidate else this

internal fun Track.repairLabels(titleHint: String?, artistHint: String?, albumHint: String?) =
    copy(title = title.recoverText(titleHint), artist = artist.recoverText(artistHint),
        album = album.recoverText(albumHint))

internal suspend fun Repository.restoreLabels(track: Track, path: String?): Track =
    withContext(Dispatchers.IO) {
        var result = track
        val remote = track.remote
        if (remote != null && track.source in playbackSources(context)) {
            try {
                val row = provider(track.source).details(listOf(remote))
                    .firstOrNull { it.id == remote && it.source == track.source }
                if (row != null) result = result.repairLabels(row.title, row.artist, row.album)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A local file may still have the original tags.
            }
        }
        if (path != null && (result.title.damagedText() || result.artist.damagedText())) {
            val reader = android.media.MediaMetadataRetriever()
            try {
                if (path.startsWith("content://")) reader.setDataSource(context, path.toUri())
                else reader.setDataSource(path)
                result = result.repairLabels(reader.extractMetadata(7), reader.extractMetadata(2),
                    reader.extractMetadata(1))
            } catch (_: Exception) {
                // The user may have moved the file.
            } finally {
                try { reader.release() } catch (_: java.io.IOException) { /* Already closed */ }
            }
        }
        if (result != track) db.withTransaction {
            val saved = dao.find(track.id) ?: return@withTransaction
            val fixed = saved.repairLabels(result.title, result.artist, result.album)
            if (fixed != saved) dao.put(fixed)
        }
        result
    }
